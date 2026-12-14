package com.fit3.livemap

import android.app.Notification
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Always-on listener for Google Maps / Waze navigation notifications.
 * Whenever a route is active and Bluetooth is ON, automatically starts MapSyncService
 * and streams the route directly to the Galaxy Fit3 without asking.
 */
class NavNotificationListener : NotificationListenerService() {

    data class LiveNavState(
        val active: Boolean = false,
        val turnCode: Int = 0,
        val distTurnM: Int = 0,
        val distTotalM: Int = 0,
        val etaMin: Int = 0,
        val street: String = "",
        val updatedAtMs: Long = 0L
    )

    companion object {
        @Volatile
        var current: LiveNavState = LiveNavState()
            private set

        @Volatile
        var onNavChanged: (() -> Unit)? = null

        fun clearNav() {
            current = LiveNavState(active = false)
        }

        private val NAV_PACKAGES = setOf(
            "com.google.android.apps.maps",
            "com.waze"
        )
    }

    private var btReceiverRegistered = false
    private var lastAutoStartAttemptMs = 0L
    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_ON && current.active) {
                    maybeAutoStartSync()
                }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        if (!btReceiverRegistered) {
            try {
                registerReceiver(btReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
                btReceiverRegistered = true
            } catch (_: Exception) {
            }
        }
        // Check if a Google Maps / Waze route is already running right now
        try {
            activeNotifications?.forEach { processNotification(it) }
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        if (btReceiverRegistered) {
            try {
                unregisterReceiver(btReceiver)
            } catch (_: Exception) {
            }
            btReceiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) {
            try {
                processNotification(sbn)
            } catch (_: Throwable) {
            }
        }
    }

    private fun processNotification(sbn: StatusBarNotification) {
        if (sbn.packageName !in NAV_PACKAGES) return
        val notif = sbn.notification ?: return
        val extras = notif.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty().trim()
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty().trim()
        val info = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString().orEmpty().trim()

        if (title.isBlank() && text.isBlank() && bigText.isBlank()) return

        val primary = listOf(title, text, bigText).joinToString(" ")
        val metaLine = listOf(sub, info, text).joinToString(" ")
        val distTurn = parseDistanceMeters(title).takeIf { it > 0 }
            ?: parseDistanceMeters(text).takeIf { it > 0 }
            ?: parseDistanceMeters(bigText)
        val etaMin = parseEtaMinutes(metaLine)
        val distTotal = parseDistanceMeters(sub).takeIf { it > 0 } ?: parseDistanceMeters(info)
        val turnCode = inferTurnCode(primary)

        val isNavNotif = sbn.isOngoing ||
            notif.category == Notification.CATEGORY_NAVIGATION ||
            distTurn > 0 || etaMin > 0 || turnCode > 0

        if (!isNavNotif) return

        val streetRaw = pickStreetLine(title, text, bigText)
        val next = LiveNavState(
            active = true,
            turnCode = if (turnCode == 0) 1 else turnCode,
            distTurnM = distTurn,
            distTotalM = distTotal,
            etaMin = etaMin,
            street = streetRaw.take(43),
            updatedAtMs = System.currentTimeMillis()
        )

        val changed = !current.active ||
            next.street != current.street ||
            next.turnCode != current.turnCode ||
            kotlin.math.abs(next.distTurnM - current.distTurnM) >= 15
        current = next
        MapSyncService.cancelPendingStop()

        maybeAutoStartSync()

        if (changed) {
            onNavChanged?.invoke()
        }
    }

    private fun isNavigationNotification(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName !in NAV_PACKAGES) return false
        val notif = sbn.notification ?: return false
        val extras = notif.extras ?: return false

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty().trim()
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty().trim()
        val info = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString().orEmpty().trim()

        if (title.isBlank() && text.isBlank() && bigText.isBlank()) return false

        val primary = listOf(title, text, bigText).joinToString(" ")
        val metaLine = listOf(sub, info, text).joinToString(" ")
        val distTurn = parseDistanceMeters(title).takeIf { it > 0 }
            ?: parseDistanceMeters(text).takeIf { it > 0 }
            ?: parseDistanceMeters(bigText)
        val etaMin = parseEtaMinutes(metaLine)
        val turnCode = inferTurnCode(primary)

        return sbn.isOngoing ||
            notif.category == Notification.CATEGORY_NAVIGATION ||
            distTurn > 0 || etaMin > 0 || turnCode > 0
    }

    private fun maybeAutoStartSync() {
        val prefs = getSharedPreferences("fit3_map", Context.MODE_PRIVATE)
        val autoStart = prefs.getBoolean("auto_start_maps", true)
        if (!autoStart || MapSyncService.isRunning) return

        // Guard against rapid restart loops
        val now = System.currentTimeMillis()
        if (now - lastAutoStartAttemptMs < 10_000L) return
        lastAutoStartAttemptMs = now

        val btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (btAdapter == null || !btAdapter.isEnabled) return

        val mac = prefs.getString("mac", MainActivity.DEFAULT_MAC).orEmpty().trim()
            .ifBlank { MainActivity.DEFAULT_MAC }

        val intent = Intent(this, MapSyncService::class.java).apply {
            putExtra(MapSyncService.EXTRA_MAC, mac)
            putExtra(MapSyncService.EXTRA_ZOOM, prefs.getInt("zoom", 17))
            putExtra(MapSyncService.EXTRA_INTERVAL_SEC, prefs.getInt("interval", 1))
            putExtra(MapSyncService.EXTRA_AUTO_STARTED, true)
        }
        try {
            startForegroundService(intent)
        } catch (_: Throwable) {
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null && sbn.packageName in NAV_PACKAGES) {
            val stillNavigating = try {
                activeNotifications?.any { other ->
                    other.key != sbn.key && isNavigationNotification(other)
                } == true
            } catch (_: Exception) {
                false
            }
            if (stillNavigating) return

            val wasActive = current.active
            current = LiveNavState(active = false)
            if (wasActive) {
                MapSyncService.clearRouteState()
                if (MapSyncService.isRunning) {
                    if (MapSyncService.wasAutoStarted) {
                        MapSyncService.finishRouteAndStop()
                    } else {
                        MapSyncService.triggerImmediateUpdate()
                    }
                }
                onNavChanged?.invoke()
            } else if (MapSyncService.isRunning && MapSyncService.wasAutoStarted) {
                MapSyncService.clearRouteState()
                MapSyncService.finishRouteAndStop()
            }
        }
    }

    private fun pickStreetLine(title: String, text: String, bigText: String): String {
        val candidate = when {
            bigText.isNotBlank() && !isOnlyDistance(bigText) -> bigText
            text.isNotBlank() && !isOnlyDistance(text) -> text
            else -> title
        }
        return candidate
            .replace(Regex("""^\d+(?:[.,]\d+)?\s*(?:km|m)\s*[·\-–]?\s*""", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { candidate }
    }

    private fun isOnlyDistance(s: String): Boolean {
        return Regex("""^\d+(?:[.,]\d+)?\s*(?:km|m)$""", RegexOption.IGNORE_CASE).matches(s.trim())
    }

    private fun inferTurnCode(s: String): Int {
        val l = s.lowercase()
        return when {
            "u-turn" in l || "retorno" in l || "faça o retorno" in l || "faca o retorno" in l -> 6
            "roundabout" in l || "rotatoria" in l || "rotatória" in l -> 8
            "arrive" in l || "chegada" in l || "chegou" in l || "destino" in l -> 7
            "slight left" in l || "levemente a esquerda" in l || "levemente à esquerda" in l || "mantenha-se a esquerda" in l || "mantenha-se à esquerda" in l -> 4
            "slight right" in l || "levemente a direita" in l || "levemente à direita" in l || "mantenha-se a direita" in l || "mantenha-se à direita" in l -> 5
            "left" in l || "esquerda" in l -> 2
            "right" in l || "direita" in l -> 3
            "straight" in l || "siga" in l || "continue" in l || "em frente" in l || "head" in l -> 1
            else -> 0
        }
    }

    private fun parseDistanceMeters(s: String): Int {
        val km = Regex("""(\d+(?:[.,]\d+)?)\s*km""", RegexOption.IGNORE_CASE).find(s)
        if (km != null) {
            val v = km.groupValues[1].replace(',', '.').toDoubleOrNull() ?: 0.0
            return (v * 1000.0).toInt()
        }
        val m = Regex("""(\d+)\s*m\b""", RegexOption.IGNORE_CASE).find(s)
        if (m != null) {
            return m.groupValues[1].toIntOrNull() ?: 0
        }
        return 0
    }

    private fun parseEtaMinutes(s: String): Int {
        val hm = Regex("""(\d+)\s*h\s*(\d+)\s*min""", RegexOption.IGNORE_CASE).find(s)
        if (hm != null) {
            return (hm.groupValues[1].toIntOrNull() ?: 0) * 60 + (hm.groupValues[2].toIntOrNull() ?: 0)
        }
        val hOnly = Regex("""(\d+)\s*h\b""", RegexOption.IGNORE_CASE).find(s)
        val min = Regex("""(\d+)\s*min""", RegexOption.IGNORE_CASE).find(s)
        if (min != null) return min.groupValues[1].toIntOrNull() ?: 0
        if (hOnly != null) return (hOnly.groupValues[1].toIntOrNull() ?: 0) * 60
        return 0
    }
}
