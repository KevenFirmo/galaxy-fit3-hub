package com.fit3.livemap

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.abs

/**
 * Foreground service with full Battery-Saving Suite:
 *  - Auto-Zoom by speed
 *  - Smart Standstill Skip (skips identical BT frames when stopped at traffic lights)
 *  - Highway Eco Mode (only transmits near turns <= 300m or on maneuver change)
 *  - Auto Keep-Screen-On flag for the watch during active navigation
 *  - Speed Limit Alert (red badge + watch buzz)
 */
class MapSyncService : Service() {

    companion object {
        const val EXTRA_MAC = "mac"
        const val EXTRA_ZOOM = "zoom"
        const val EXTRA_INTERVAL_SEC = "interval_sec"
        const val EXTRA_AUTO_STARTED = "auto_started"
        const val CHANNEL_ID = "fit3_live_map"

        @Volatile var isRunning: Boolean = false; private set
        @Volatile var wasAutoStarted: Boolean = false; private set
        @Volatile var currentZoom: Int = 17
        @Volatile var currentTheme: OsmTileRenderer.MapTheme = OsmTileRenderer.MapTheme.DARK
        @Volatile var autoZoomEnabled: Boolean = true
        @Volatile var view25DEnabled: Boolean = true
        @Volatile var mapboxToken: String = ""
        @Volatile var smartSkipEnabled: Boolean = true
        @Volatile var turnsOnlyEco: Boolean = false
        @Volatile var autoKeepOn: Boolean = true
        @Volatile var speedLimitKmh: Int = 0
        @Volatile var futureRoute: List<OsmTileRenderer.GeoPoint> = emptyList()
        @Volatile var destination: OsmTileRenderer.GeoPoint? = null
        @Volatile var destinationLabel: String = ""
        @Volatile var lastStatus: String = "Parado"; private set
        @Volatile var lastPreview: Bitmap? = null; private set
        @Volatile var lastLat: Double = -23.561414; private set
        @Volatile var lastLon: Double = -46.655881; private set

        @Volatile private var pendingForceSend: Boolean = false
        @Volatile private var pendingStopAfterNormalFrame: Boolean = false

        private val manualWake = Channel<Unit>(Channel.CONFLATED)

        fun triggerImmediateUpdate() {
            pendingForceSend = true
            manualWake.trySend(Unit)
        }

        fun clearRouteState() {
            futureRoute = emptyList()
            destination = null
            destinationLabel = ""
            pendingForceSend = true
        }

        fun finishRouteAndStop() {
            pendingStopAfterNormalFrame = true
            pendingForceSend = true
            manualWake.trySend(Unit)
        }

        fun cancelPendingStop() {
            pendingStopAfterNormalFrame = false
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncJob: Job? = null
    private lateinit var renderer: OsmTileRenderer
    private val trail = ArrayDeque<OsmTileRenderer.GeoPoint>()
    private var locationManager: LocationManager? = null
    private var rfcommClient: Fit3RfcommClient? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var lastLocation: Location? = null
    private var smoothHeading = 0f
    private var hasHeading = false
    private var seqCounter = 1
    private var lastTurnText = ""
    private var lastAutoRoutedStreet = ""
    private var hadActiveNav = false
    private var buzzed200 = false
    private var buzzed80 = false
    private var lastSpeedBuzzMs = 0L
    private var lastSendMs = 0L

    // Standstill skip tracking
    private var lastSentLat = 0.0
    private var lastSentLon = 0.0
    private var lastSentHeading = -999f
    private var lastSentDist = -1
    private var lastSentStreet = ""
    private var lastSentZoom = -1
    private var lastSentTheme: OsmTileRenderer.MapTheme? = null
    private var lastSentNavActive = false
    private var lastSentRouteSig = 0
    private var lastSentView25D = false
    private var forceNextSend = true

    private val locListener = LocationListener { loc ->
        if (!isBetterLocation(loc, lastLocation)) return@LocationListener
        lastLocation = loc
        lastLat = loc.latitude
        lastLon = loc.longitude
        if (loc.hasBearing() && loc.speed >= 0.6f) {
            smoothHeading = if (!hasHeading) {
                hasHeading = true
                loc.bearing
            } else {
                lerpAngle(smoothHeading, loc.bearing, 0.35f)
            }
        }
        // Record breadcrumb trail only on accurate, real movement (avoids stationary GPS jitter blobs)
        if (!loc.hasAccuracy() || loc.accuracy <= 25f) {
            synchronized(trail) {
                val pt = OsmTileRenderer.GeoPoint(loc.latitude, loc.longitude)
                val prev = trail.lastOrNull()
                val distDeg = if (prev == null) 999.0 else abs(prev.lat - pt.lat) + abs(prev.lon - pt.lon)
                val isMoving = !loc.hasSpeed() || loc.speed >= 0.6f
                if (prev == null || (isMoving && distDeg >= 0.00008) || distDeg >= 0.00018) {
                    trail.addLast(pt)
                    if (trail.size > 60) trail.removeFirst()
                }
            }
        }
        val movedFromSent = abs(loc.latitude - lastSentLat) + abs(loc.longitude - lastSentLon)
        if (movedFromSent >= 0.00001) {
            manualWake.trySend(Unit)
        }
    }

    private fun isBetterLocation(candidate: Location, current: Location?): Boolean {
        if (current == null) return true
        val timeDelta = candidate.time - current.time
        val isMuchNewer = timeDelta > 15_000L
        val isMuchOlder = timeDelta < -15_000L
        if (isMuchNewer) return true
        if (isMuchOlder) return false

        val accDelta = candidate.accuracy - current.accuracy
        val isMoreAccurate = accDelta < 0f
        val isSignificantlyLessAccurate = accDelta > 40f
        val isSameProvider = candidate.provider == current.provider

        return when {
            isMoreAccurate -> true
            timeDelta > 0L && !isSignificantlyLessAccurate -> true
            timeDelta > 0L && isSameProvider -> true
            else -> false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        renderer = OsmTileRenderer(File(cacheDir, "osm_tiles")) {
            forceNextSend = true
            manualWake.trySend(Unit)
        }
        val prefs = getSharedPreferences("fit3_map", Context.MODE_PRIVATE)
        val mac = intent?.getStringExtra(EXTRA_MAC)?.trim()
            ?.ifBlank { MainActivity.DEFAULT_MAC }
            ?: prefs.getString("mac", MainActivity.DEFAULT_MAC).orEmpty()

        currentZoom = (intent?.getIntExtra(EXTRA_ZOOM, prefs.getInt("zoom", 17)) ?: 17).coerceIn(14, 19)
        currentTheme = OsmTileRenderer.MapTheme.fromId(prefs.getString("theme", "dark"))
        autoZoomEnabled = prefs.getBoolean("auto_zoom", true)
        view25DEnabled = prefs.getBoolean("view_25d", true)
        mapboxToken = prefs.getString("mapbox_token", "").orEmpty().trim()
        smartSkipEnabled = prefs.getBoolean("smart_skip", true)
        turnsOnlyEco = prefs.getBoolean("turns_only_eco", false)
        autoKeepOn = prefs.getBoolean("auto_keep_on", true)
        speedLimitKmh = prefs.getInt("speed_limit", 0)

        val rawInterval = intent?.getIntExtra(EXTRA_INTERVAL_SEC, prefs.getInt("interval", 0)) ?: 0
        val intervalMs = if (rawInterval <= 0) 300L else (rawInterval.coerceIn(1, 30) * 1000L)
        wasAutoStarted = intent?.getBooleanExtra(EXTRA_AUTO_STARTED, false) ?: false
        pendingStopAfterNormalFrame = false
        pendingForceSend = false
        hadActiveNav = false
        forceNextSend = true

        createNotificationChannel()
        try {
            val notif = buildNotification("Sincronizando mapa com Fit3 ($mac)")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val hasLocPerm =
                    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                val fullTypes = if (hasLocPerm) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                try {
                    startForeground(101, notif, fullTypes)
                } catch (_: SecurityException) {
                    startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                }
            } else {
                startForeground(101, notif)
            }
        } catch (e: Throwable) {
            lastStatus = "Permissao pendente: ${e.message}"
            stopSelf()
            return START_NOT_STICKY
        }

        // Keep CPU awake while screen is locked so GPS + BT map frames keep updating
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Fit3LiveMap::SyncWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L) // up to 4h, released in onDestroy
            }
        } catch (_: Throwable) {
        }

        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager = lm
        try {
            lm.removeUpdates(locListener)
            val providers = lm.allProviders.toSet()
            val candidates = listOfNotNull(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in providers)
                    lm.getLastKnownLocation(LocationManager.FUSED_PROVIDER) else null,
                if (LocationManager.GPS_PROVIDER in providers)
                    lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null,
                if (LocationManager.NETWORK_PROVIDER in providers)
                    lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) else null
            )
            for (c in candidates) {
                if (isBetterLocation(c, lastLocation)) lastLocation = c
            }
            lastLocation?.let { lastLat = it.latitude; lastLon = it.longitude }

            val gpsMinMs = if (intervalMs <= 500L) 250L else if (intervalMs >= 3000L) 1500L else 400L
            val looper = Looper.getMainLooper()
            if (LocationManager.GPS_PROVIDER in providers) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, gpsMinMs, 0.5f, locListener, looper)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in providers) {
                lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, gpsMinMs, 0.5f, locListener, looper)
            }
            if (LocationManager.PASSIVE_PROVIDER in providers) {
                lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, gpsMinMs, 0.5f, locListener, looper)
            }
            if (LocationManager.NETWORK_PROVIDER in providers) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 4000L, 5f, locListener, looper)
            }
        } catch (_: Exception) {
        }

        NavNotificationListener.onNavChanged = {
            forceNextSend = true
            manualWake.trySend(Unit)
        }

        val btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (btAdapter == null) {
            lastStatus = "Bluetooth indisponivel"
            stopSelf()
            return START_NOT_STICKY
        }
        val rfcomm = Fit3RfcommClient(btAdapter)
        rfcommClient = rfcomm

        isRunning = true
        lastStatus = "Conectando ao Fit3..."

        syncJob?.cancel()
        syncJob = scope.launch {
            while (isActive) {
                if (!btAdapter.isEnabled) {
                    if (pendingStopAfterNormalFrame) {
                        pendingStopAfterNormalFrame = false
                        stopSelf()
                        break
                    }
                    lastStatus = "Aguardando Bluetooth ligado..."
                    kotlinx.coroutines.delay(2000L)
                    continue
                }

                val minFrameGapMs = if (intervalMs <= 500L) 40L else if (intervalMs <= 1000L) 200L else 350L
                val sinceLast = System.currentTimeMillis() - lastSendMs
                if (sinceLast < minFrameGapMs) {
                    kotlinx.coroutines.delay(minFrameGapMs - sinceLast)
                }

                try {
                    val loc = lastLocation
                    val lat = loc?.latitude ?: lastLat
                    val lon = loc?.longitude ?: lastLon
                    val heading = if (hasHeading) smoothHeading else (if (loc != null && loc.hasBearing()) loc.bearing else 0f)
                    val speedKmh = if (loc != null && loc.hasSpeed()) (loc.speed * 3.6f).toInt() else 0
                    val gpsFix = loc != null
                    val trackUp = speedKmh >= 2 || hasHeading
                    val theme = currentTheme

                    // Auto-Zoom by speed when enabled
                    val z = if (autoZoomEnabled && gpsFix) {
                        when {
                            speedKmh < 20 -> 18
                            speedKmh <= 55 -> 17
                            else -> 15
                        }
                    } else {
                        currentZoom
                    }

                    val nav = NavNotificationListener.current
                    val navFresh = nav.active && (System.currentTimeMillis() - nav.updatedAtMs < 120_000L)
                    val overSpeed = speedLimitKmh > 0 && speedKmh > speedLimitKmh

                    if (pendingForceSend) {
                        pendingForceSend = false
                        forceNextSend = true
                    }

                    if (navFresh) {
                        hadActiveNav = true
                    } else if (hadActiveNav) {
                        hadActiveNav = false
                        lastTurnText = ""
                        lastAutoRoutedStreet = ""
                        buzzed200 = false
                        buzzed80 = false
                        if (destination == null) {
                            futureRoute = emptyList()
                        }
                        forceNextSend = true
                    }

                    val routePoints = futureRoute
                    val destPoint = destination
                    val destLbl = destinationLabel
                    val routeSig = routePoints.size * 31 + (destPoint?.hashCode() ?: 0) * 17 + destLbl.hashCode()

                    // Eco Mode (Turns-Only): skip highway straightaways until <= 300m from turn
                    if (turnsOnlyEco && navFresh && !forceNextSend && nav.distTurnM > 300 && !overSpeed &&
                        nav.street == lastSentStreet && (System.currentTimeMillis() - lastSendMs) < 15_000L
                    ) {
                        lastStatus = "Eco Estrada (${nav.distTurnM}m p/ curva)"
                        withTimeoutOrNull(intervalMs) { manualWake.receive() }
                        continue
                    }

                    // Smart Standstill Skip: skip sending identical frames when stopped at traffic lights
                    if (smartSkipEnabled && !forceNextSend && !overSpeed) {
                        val movedDeg = abs(lat - lastSentLat) + abs(lon - lastSentLon)
                        val headDiff = abs(heading - lastSentHeading)
                        val navSame = (navFresh == lastSentNavActive) &&
                            (!navFresh || (nav.street == lastSentStreet && abs(nav.distTurnM - lastSentDist) < 15))
                        val visualSame = (z == lastSentZoom && theme == lastSentTheme &&
                            routeSig == lastSentRouteSig && view25DEnabled == lastSentView25D)
                        if (movedDeg < 0.000012 && headDiff < 4f && navSame && visualSame &&
                            (System.currentTimeMillis() - lastSendMs) < 20_000L
                        ) {
                            lastStatus = "Eco Parado (poupando bateria)"
                            withTimeoutOrNull(intervalMs) { manualWake.receive() }
                            continue
                        }
                    }

                    var shouldBuzz = false
                    if (navFresh) {
                        if (nav.street.isNotBlank() && nav.street != lastTurnText) {
                            lastTurnText = nav.street
                            buzzed200 = false
                            buzzed80 = false
                            shouldBuzz = true
                            if (destination == null && nav.street != lastAutoRoutedStreet) {
                                lastAutoRoutedStreet = nav.street
                                val st = nav.street
                                scope.launch {
                                    val r = OsrmRouter.routeToNearbyStreet(lat, lon, st)
                                    if (r != null && destination == null && NavNotificationListener.current.active) {
                                        futureRoute = r.points
                                        triggerImmediateUpdate()
                                    }
                                }
                            }
                        } else if (nav.distTurnM in 1..80 && !buzzed80) {
                            buzzed80 = true
                            shouldBuzz = true
                        } else if (nav.distTurnM in 81..200 && !buzzed200) {
                            buzzed200 = true
                            shouldBuzz = true
                        }
                    }

                    // Overspeed vibration alert (max once every 10s)
                    if (overSpeed && (System.currentTimeMillis() - lastSpeedBuzzMs > 10_000L)) {
                        lastSpeedBuzzMs = System.currentTimeMillis()
                        shouldBuzz = true
                    }

                    val trailCopy = synchronized(trail) { trail.toList() }
                    val bmp = renderer.render(
                        lat = lat,
                        lon = lon,
                        zoom = z,
                        headingDeg = heading,
                        trackUp = trackUp,
                        theme = theme,
                        speedKmh = speedKmh,
                        trail = trailCopy,
                        futureRoute = routePoints,
                        destination = destPoint,
                        navActive = navFresh,
                        turnCode = if (navFresh) nav.turnCode else 0,
                        distTurnM = if (navFresh) nav.distTurnM else 0,
                        streetName = if (navFresh) nav.street else destLbl,
                        overSpeed = overSpeed,
                        nonBlocking = true,
                        view25D = view25DEnabled
                    )
                    lastPreview = bmp

                    val meta = F3mEncoder.NavMeta(
                        seq = seqCounter++,
                        navActive = navFresh,
                        gpsFix = gpsFix,
                        buzz = shouldBuzz,
                        turnCode = if (navFresh) nav.turnCode else 0,
                        zoom = z,
                        heading = heading.toInt(),
                        speedKmh = speedKmh,
                        etaMin = if (navFresh) nav.etaMin else 0,
                        distTurnM = if (navFresh) nav.distTurnM else 0,
                        distTotalM = if (navFresh) nav.distTotalM else 0,
                        turnText = if (navFresh) nav.street else destLbl.ifBlank { String.format("%.4f, %.4f", lat, lon) },
                        infoText = if (gpsFix) "GPS OK" else "Sem GPS",
                        sunTheme = theme == OsmTileRenderer.MapTheme.SUN,
                        keepOn = autoKeepOn && navFresh
                    )

                    val frameBytes = F3mEncoder.encode(bmp, meta)
                    if (mac.isNotBlank()) {
                        rfcomm.sendFile(mac, frameBytes)
                        lastSendMs = System.currentTimeMillis()
                        lastSentLat = lat
                        lastSentLon = lon
                        lastSentHeading = heading
                        lastSentDist = if (navFresh) nav.distTurnM else -1
                        lastSentStreet = if (navFresh) nav.street else ""
                        lastSentZoom = z
                        lastSentTheme = theme
                        lastSentNavActive = navFresh
                        lastSentRouteSig = routeSig
                        lastSentView25D = view25DEnabled
                        forceNextSend = false

                        val navTag = if (navFresh) " | ${nav.distTurnM}m ${nav.street}" else ""
                        lastStatus = "Frame #${meta.seq} (Z$z · ${theme.label})$navTag"
                    } else {
                        lastStatus = "Frame #${meta.seq} gerado"
                    }

                    if (pendingStopAfterNormalFrame && !navFresh) {
                        pendingStopAfterNormalFrame = false
                        stopSelf()
                        break
                    }
                } catch (e: Exception) {
                    lastSendMs = System.currentTimeMillis()
                    lastStatus = "Erro BT: ${e.message}"
                    if (pendingStopAfterNormalFrame) {
                        pendingStopAfterNormalFrame = false
                        stopSelf()
                        break
                    }
                    kotlinx.coroutines.delay(1500L)
                }

                withTimeoutOrNull(intervalMs) {
                    manualWake.receive()
                }
            }
        }

        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        wasAutoStarted = false
        pendingStopAfterNormalFrame = false
        pendingForceSend = false
        lastStatus = "Parado"
        NavNotificationListener.onNavChanged = null
        locationManager?.removeUpdates(locListener)
        rfcommClient?.close()
        rfcommClient = null
        syncJob?.cancel()
        syncJob = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    private fun lerpAngle(from: Float, to: Float, alpha: Float): Float {
        var diff = ((to - from + 540f) % 360f) - 180f
        if (diff < -180f) diff += 360f
        return (from + diff * alpha + 360f) % 360f
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "Fit3 Live Map Sync", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Fit3 Live Map")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setOngoing(true)
            .build()
    }
}
