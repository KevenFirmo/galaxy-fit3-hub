package com.fit3.livemap

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Fit3 Hub: Unified Android Companion for Samsung Galaxy Fit3
 * Hosts the Apple/iOS-style WebView UI (assets/ui/index.html) bridged directly
 * to all native services without changing any underlying sync/BLE/rendering logic.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val DEFAULT_MAC = "AA:BB:CC:DD:EE:FF"
    }

    private lateinit var webView: WebView
    private var webReady = false
    private var activeTab = 0

    private val todoItems = mutableListOf<TodoSync.Task>()
    private var wfCfg = WatchfaceSync.Config()
    private var nativeWfCfg = NativeWatchfaceBuilder.NativeConfig()

    private var selectedZoom = 17
    private var selectedInterval = 0
    private var selectedTheme = OsmTileRenderer.MapTheme.DARK
    private var selectedSpeedLimit = 0
    private var currentMac = DEFAULT_MAC
    private var autoStartMaps = true
    private var routeBadgeText = ""
    private var customNavBanner = ""
    private var lastPushedPreview: Bitmap? = null

    private val ioScope = CoroutineScope(Dispatchers.IO)
    private lateinit var previewRenderer: OsmTileRenderer

    private val f3xPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) installPickedF3x(uri)
    }
    private val wfPhotoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) loadPickedWfPhoto(uri)
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val uiPoller = object : Runnable {
        override fun run() {
            pushStateToWeb()
            uiHandler.postDelayed(this, 800L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_NO)
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#F2F2F7")
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = true

        previewRenderer = OsmTileRenderer(File(cacheDir, "osm_tiles"))
        val prefs = getSharedPreferences("fit3_map", MODE_PRIVATE)
        currentMac = prefs.getString("mac", DEFAULT_MAC).orEmpty().ifBlank { DEFAULT_MAC }
        selectedZoom = prefs.getInt("zoom", 17).coerceIn(14, 19)
        selectedInterval = prefs.getInt("interval", 0).coerceIn(0, 5)
        selectedTheme = OsmTileRenderer.MapTheme.fromId(prefs.getString("theme", "dark"))
        selectedSpeedLimit = prefs.getInt("speed_limit", 0)
        autoStartMaps = prefs.getBoolean("auto_start_maps", true)

        MapSyncService.currentZoom = selectedZoom
        MapSyncService.currentTheme = selectedTheme
        MapSyncService.autoZoomEnabled = prefs.getBoolean("auto_zoom", true)
        MapSyncService.view25DEnabled = prefs.getBoolean("view_25d", true)
        MapSyncService.mapboxToken = prefs.getString("mapbox_token", "").orEmpty().trim()
        MapSyncService.smartSkipEnabled = prefs.getBoolean("smart_skip", true)
        MapSyncService.turnsOnlyEco = prefs.getBoolean("turns_only_eco", false)
        MapSyncService.autoKeepOn = prefs.getBoolean("auto_keep_on", true)
        MapSyncService.speedLimitKmh = selectedSpeedLimit

        // Load saved To-Do items ("HH:MM|Title")
        val savedTodo = prefs.getString("todo_items_v2", null)
        if (savedTodo != null) {
            savedTodo.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.take(16).forEach { line ->
                val parts = line.split("|", limit = 2)
                if (parts.size == 2) todoItems.add(TodoSync.Task(parts[0], parts[1]))
                else todoItems.add(TodoSync.Task("", parts[0]))
            }
        } else {
            todoItems.addAll(
                listOf(
                    TodoSync.Task("08:00", "Beber água"),
                    TodoSync.Task("12:00", "Treino do dia"),
                    TodoSync.Task("17:30", "Passar mercado"),
                    TodoSync.Task("19:00", "Estudar 30 min")
                )
            )
        }

        // Load saved Watchface config
        wfCfg = WatchfaceSync.Config(
            layout = prefs.getInt("wf_layout", 0),
            bgRgb = prefs.getInt("wf_bg", Color.BLACK),
            cardRgb = prefs.getInt("wf_card", Color.rgb(33, 36, 40)),
            accentRgb = prefs.getInt("wf_accent", Color.rgb(45, 130, 255)),
            showDate = prefs.getBoolean("wf_date", true),
            showWeather = prefs.getBoolean("wf_weather", true),
            showBatt = prefs.getBoolean("wf_batt", true),
            showTag = prefs.getBoolean("wf_tag_on", true),
            showSeconds = prefs.getBoolean("wf_sec", true),
            tagText = prefs.getString("wf_tag", "Fit3 Hub").orEmpty()
        )

        webView = WebView(this).apply {
            layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#F2F2F7"))
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            isNestedScrollingEnabled = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                allowFileAccess = true
                allowContentAccess = true
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            addJavascriptInterface(Fit3Bridge(), "Fit3Bridge")
            loadUrl("file:///android_asset/ui/index.html")
        }
        setContentView(webView)

        requestRuntimePermissions()
        handleShareIntent(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeTab != 0 && webReady) {
            evalJs("switchTab(0)")
        } else {
            super.onBackPressed()
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleShareIntent(intent) }
    override fun onResume() { super.onResume(); pushStateToWeb(); uiHandler.post(uiPoller) }
    override fun onPause() { super.onPause(); uiHandler.removeCallbacks(uiPoller) }

    // ==================== JS BRIDGE ====================
    inner class Fit3Bridge {
        @JavascriptInterface
        fun onWebReady() = runOnUiThread {
            webReady = true
            pushStateToWeb()
            pushTodosToWeb()
            refreshLocalPreview()
            refreshWfPreview()
        }

        @JavascriptInterface
        fun onTabChanged(idx: Int) = runOnUiThread {
            activeTab = idx
            if (idx == 1) refreshLocalPreview()
            if (idx == 2) pushTodosToWeb()
            if (idx == 3) refreshWfPreview()
        }

        @JavascriptInterface
        fun toggleSync() = runOnUiThread { this@MainActivity.toggleSync() }

        @JavascriptInterface
        fun sendTestFrame() = runOnUiThread { sendTestFrameToWatch() }

        @JavascriptInterface
        fun routeTo(query: String) = runOnUiThread { routeToQuery(query) }

        @JavascriptInterface
        fun clearRoute() = runOnUiThread {
            NavNotificationListener.clearNav()
            MapSyncService.clearRouteState()
            routeBadgeText = ""
            refreshLocalPreview()
            if (MapSyncService.isRunning) MapSyncService.triggerImmediateUpdate()
            pushStateToWeb()
            showWebToast("Rota limpa")
        }

        @JavascriptInterface
        fun useFavorite(key: String, label: String) = runOnUiThread {
            val saved = getSharedPreferences("fit3_map", MODE_PRIVATE).getString(key, "").orEmpty()
            if (saved.isNotBlank()) routeToQuery(saved)
            else showWebToast("Digite um endereço e segure '$label' para salvar")
        }

        @JavascriptInterface
        fun saveFavorite(key: String, query: String, label: String) = runOnUiThread {
            if (query.isNotBlank()) {
                getSharedPreferences("fit3_map", MODE_PRIVATE).edit().putString(key, query).apply()
                showWebToast("Favorito '$label' salvo")
            } else {
                showWebToast("Digite um endereço antes de segurar '$label'")
            }
        }

        @JavascriptInterface
        fun setIntervalSec(sec: Int) = runOnUiThread {
            selectedInterval = sec.coerceIn(0, 5)
            saveSettings()
            pushStateToWeb()
        }

        @JavascriptInterface
        fun setZoom(z: Int) = runOnUiThread {
            selectedZoom = z.coerceIn(14, 19)
            saveSettings()
            refreshLocalPreview()
            if (MapSyncService.isRunning) MapSyncService.triggerImmediateUpdate()
        }

        @JavascriptInterface
        fun setMapTheme(id: String) = runOnUiThread {
            selectedTheme = OsmTileRenderer.MapTheme.fromId(id)
            saveSettings()
            refreshLocalPreview()
            if (MapSyncService.isRunning) MapSyncService.triggerImmediateUpdate()
        }

        @JavascriptInterface
        fun setMapboxToken(token: String) = runOnUiThread {
            MapSyncService.mapboxToken = token.trim()
            saveSettings()
            refreshLocalPreview()
            if (MapSyncService.isRunning) MapSyncService.triggerImmediateUpdate()
            val msg = if (MapSyncService.mapboxToken.startsWith("pk.")) "Mapbox ativo" else "Usando mapa Esri"
            customNavBanner = msg
            pushStateToWeb()
            showWebToast(msg)
        }

        @JavascriptInterface
        fun setSpeedLimit(lim: Int) = runOnUiThread {
            selectedSpeedLimit = lim
            MapSyncService.speedLimitKmh = lim
            saveSettings()
            pushStateToWeb()
        }

        @JavascriptInterface
        fun setBoolSetting(key: String, value: Boolean) = runOnUiThread {
            when (key) {
                "smart_skip" -> MapSyncService.smartSkipEnabled = value
                "turns_only_eco" -> MapSyncService.turnsOnlyEco = value
                "auto_keep_on" -> MapSyncService.autoKeepOn = value
                "view_25d" -> { MapSyncService.view25DEnabled = value; refreshLocalPreview() }
                "auto_zoom" -> MapSyncService.autoZoomEnabled = value
                "auto_start_maps" -> autoStartMaps = value
            }
            saveSettings()
        }

        @JavascriptInterface
        fun openNotifPerm() = runOnUiThread {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        @JavascriptInterface
        fun openBatteryPerm() = runOnUiThread {
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply { data = Uri.parse("package:$packageName") }) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }

        @JavascriptInterface
        fun openBgLocPerm() = runOnUiThread { requestBackgroundLocationPermission() }

        @JavascriptInterface
        fun addTodo(time: String, title: String) = runOnUiThread {
            if (title.isNotBlank() && todoItems.size < 16) {
                todoItems.add(TodoSync.Task(time.trim().take(5), title.trim()))
                saveTodoItems()
                pushTodosToWeb()
            }
        }

        @JavascriptInterface
        fun deleteTodo(index: Int) = runOnUiThread {
            if (index in todoItems.indices) {
                todoItems.removeAt(index)
                saveTodoItems()
                pushTodosToWeb()
            }
        }

        @JavascriptInterface
        fun sendTodo() = runOnUiThread { sendTodoToWatch() }

        @JavascriptInterface
        fun installBundledF3x(assetPath: String, slot: Int, label: String) = runOnUiThread {
            this@MainActivity.installBundledF3x(assetPath, slot, label)
        }

        @JavascriptInterface
        fun installBundledFile(assetPath: String, remotePath: String, label: String) = runOnUiThread {
            this@MainActivity.installBundledFile(assetPath, remotePath, label)
        }

        @JavascriptInterface
        fun pickF3x() = runOnUiThread { f3xPicker.launch(arrayOf("*/*")) }

        @JavascriptInterface
        fun pickWfPhoto() = runOnUiThread { wfPhotoPicker.launch("image/*") }

        @JavascriptInterface
        fun clearWfPhoto() = runOnUiThread {
            nativeWfCfg = nativeWfCfg.copy(bgPhoto = null)
            refreshWfPreview()
            showWebToast("Foto removida")
        }

        @JavascriptInterface
        fun setWfOption(key: String, value: Int) = runOnUiThread {
            val colors = listOf(
                Color.rgb(10, 132, 255),
                Color.rgb(48, 209, 88),
                Color.rgb(245, 185, 50),
                Color.rgb(255, 85, 85),
                Color.WHITE
            )
            when (key) {
                "layout" -> { wfCfg = wfCfg.copy(layout = value); nativeWfCfg = nativeWfCfg.copy(layout = value) }
                "font" -> nativeWfCfg = nativeWfCfg.copy(fontStyle = value)
                "pos" -> nativeWfCfg = nativeWfCfg.copy(clockPos = value)
                "slot" -> nativeWfCfg = nativeWfCfg.copy(slotIndex = value.coerceIn(1, 3))
                "metrics" -> nativeWfCfg = nativeWfCfg.copy(showMetrics = value != 0)
                "color" -> {
                    val rgb = colors.getOrElse(value) { colors[0] }
                    wfCfg = wfCfg.copy(accentRgb = rgb)
                    nativeWfCfg = nativeWfCfg.copy(minColor = rgb, metricColor = rgb)
                }
            }
            saveAndRefreshWf()
        }

        @JavascriptInterface
        fun sendWatchface() = runOnUiThread { sendWatchfaceToWatch() }

        @JavascriptInterface
        fun sendHubWatchface() = runOnUiThread { sendHubWatchfaceToWatch() }

        @JavascriptInterface
        fun restoreWfManager() = runOnUiThread { restoreWatchfaceManagerOnWatch() }

        @JavascriptInterface
        fun setMac(mac: String) = runOnUiThread {
            currentMac = mac.trim().ifBlank { DEFAULT_MAC }
            saveSettings()
            showWebToast("MAC salvo")
        }
    }

    // ==================== NATIVE -> WEB PUSH ====================
    private fun evalJs(script: String) {
        if (!webReady) return
        runOnUiThread { webView.evaluateJavascript(script, null) }
    }

    private fun showWebToast(msg: String) {
        evalJs("window.onToast(${JSONObject.quote(msg)})")
    }

    private fun pushStateToWeb() {
        if (!webReady) return
        val running = MapSyncService.isRunning
        val status = MapSyncService.lastStatus
        val isErr = running && status.startsWith("Erro")
        val nav = NavNotificationListener.current
        val banner = when {
            nav.active -> {
                val dist = if (nav.distTurnM >= 1000) String.format("%.1f km", nav.distTurnM / 1000f) else "${nav.distTurnM} m"
                val eta = if (nav.etaMin > 0) " · ${nav.etaMin} min" else ""
                "$dist · ${nav.street}$eta"
            }
            running -> status
            customNavBanner.isNotBlank() -> customNavBanner
            else -> "Aguardando rota do Google Maps ou Waze"
        }

        if (MapSyncService.destination == null && MapSyncService.futureRoute.isEmpty() && routeBadgeText.startsWith("Rota ativa:")) {
            routeBadgeText = ""
        }

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val obj = JSONObject().apply {
            put("running", running)
            put("isErr", isErr)
            put("navBanner", banner)
            put("routeBadge", routeBadgeText)
            put("speedKmh", if (running) 0 else 42)
            put("interval", selectedInterval)
            put("zoom", selectedZoom)
            put("theme", selectedTheme.id)
            put("speedLimit", selectedSpeedLimit)
            put("smartSkip", MapSyncService.smartSkipEnabled)
            put("turnsOnly", MapSyncService.turnsOnlyEco)
            put("autoKeepOn", MapSyncService.autoKeepOn)
            put("view25D", MapSyncService.view25DEnabled)
            put("autoZoom", MapSyncService.autoZoomEnabled)
            put("autoMaps", autoStartMaps)
            put("mapboxToken", MapSyncService.mapboxToken)
            put("mac", currentMac)
            put("notifOk", isNotificationListenerEnabled())
            put("batOk", pm.isIgnoringBatteryOptimizations(packageName))
            put("bgLocOk", isBackgroundLocationGranted())
        }
        evalJs("window.applyState($obj)")

        val liveBmp = MapSyncService.lastPreview
        if (liveBmp != null && liveBmp !== lastPushedPreview) {
            lastPushedPreview = liveBmp
            pushBitmapAsync(liveBmp, "window.setMapPreview")
        }
    }

    private fun pushTodosToWeb() {
        val arr = JSONArray()
        todoItems.forEach { t ->
            arr.put(JSONObject().apply {
                put("time", t.time)
                put("title", t.title)
            })
        }
        evalJs("window.renderTodos($arr)")
    }

    private fun pushBitmapAsync(bmp: Bitmap, jsFn: String) {
        ioScope.launch {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 86, out)
            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            withContext(Dispatchers.Main) {
                evalJs("$jsFn('data:image/jpeg;base64,$b64')")
            }
        }
    }

    // ==================== NATIVE ACTIONS (UNMODIFIED LOGIC) ====================
    private fun installBundledF3x(assetPath: String, slot: Int, label: String) {
        ioScope.launch {
            var ok = false
            val msg = try {
                val bytes = assets.open(assetPath).use { it.readBytes() }
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (MapSyncService.isRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                ok = true
                F3xInstaller.install(bt, currentMac, bytes, slot) + " (reabra o Hub na pulseira)"
            } catch (e: Throwable) {
                "Erro ao instalar $label: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                evalJs("window.onStoreResult(${JSONObject.quote(msg)}, $ok)")
            }
        }
    }

    private fun installBundledFile(assetPath: String, remotePath: String, label: String) {
        ioScope.launch {
            var ok = false
            val msg = try {
                val bytes = assets.open(assetPath).use { it.readBytes() }
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (MapSyncService.isRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                val client = Fit3RfcommClient(bt)
                try { client.sendFile(currentMac, bytes, remotePath) } finally { client.close() }
                ok = true
                "$label enviado (${bytes.size / 1024} KB)"
            } catch (e: Throwable) {
                "Erro ao enviar $label: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                evalJs("window.onStoreResult(${JSONObject.quote(msg)}, $ok)")
            }
        }
    }

    private fun saveTodoItems() {
        getSharedPreferences("fit3_map", MODE_PRIVATE).edit()
            .putString("todo_items_v2", todoItems.joinToString("\n") { "${it.time}|${it.title}" })
            .apply()
    }

    private fun sendTodoToWatch() {
        evalJs("window.onTodoStatus(${JSONObject.quote("Enviando ${todoItems.size} tarefas via Bluetooth...")}, null)")
        ioScope.launch {
            var toast = "Lista enviada para a pulseira"
            val msg = try {
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (MapSyncService.isRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                TodoSync.send(bt, currentMac, todoItems.toList())
                "Enviado! ${todoItems.size} tarefas salvas na pulseira (abra o To-Do ou toque em Sync)."
            } catch (e: Throwable) {
                toast = "Erro Bluetooth ao enviar To-Do"
                "Erro BT ao enviar To-Do: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                evalJs("window.onTodoStatus(${JSONObject.quote(msg)}, ${JSONObject.quote(toast)})")
            }
        }
    }

    private fun saveAndRefreshWf() {
        getSharedPreferences("fit3_map", MODE_PRIVATE).edit()
            .putInt("wf_layout", wfCfg.layout)
            .putInt("wf_bg", wfCfg.bgRgb)
            .putInt("wf_card", wfCfg.cardRgb)
            .putInt("wf_accent", wfCfg.accentRgb)
            .apply()
        refreshWfPreview()
    }

    private fun loadPickedWfPhoto(uri: Uri) {
        ioScope.launch {
            val bmp = try {
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            } catch (_: Throwable) { null }
            withContext(Dispatchers.Main) {
                if (bmp != null) {
                    nativeWfCfg = nativeWfCfg.copy(bgPhoto = bmp)
                    refreshWfPreview()
                    evalJs("window.onWfStatus(${JSONObject.quote("Foto carregada! Ajuste posição/cor e toque em Instalar no seletor nativo.")}, ${JSONObject.quote("Foto carregada")})")
                } else {
                    evalJs("window.onWfStatus(${JSONObject.quote("Não foi possível carregar a imagem escolhida.")}, null)")
                }
            }
        }
    }

    private fun refreshWfPreview() {
        val bmp = NativeWatchfaceBuilder.renderPreview(nativeWfCfg)
        pushBitmapAsync(bmp, "window.setWfPreview")
    }

    private fun sendWatchfaceToWatch() {
        saveAndRefreshWf()
        evalJs("window.onWfStatus(${JSONObject.quote("Preparando Watchface nativa (Slot ${nativeWfCfg.slotIndex})...")}, null)")
        ioScope.launch {
            var toast = "Watchface instalada"
            val msg = try {
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (MapSyncService.isRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                NativeWatchfaceBuilder.installNative(bt, currentMac, nativeWfCfg) { step ->
                    uiHandler.post { evalJs("window.onWfStatus(${JSONObject.quote(step)}, null)") }
                }
                "Instalada no Slot ${nativeWfCfg.slotIndex}! Reinicie a pulseira e segure a tela inicial para selecionar (use 'Restaurar Galaxy Wearable' se o app da Samsung travar)."
            } catch (e: Throwable) {
                toast = "Erro ao instalar watchface"
                "Erro BT ao instalar Watchface nativa: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                evalJs("window.onWfStatus(${JSONObject.quote(msg)}, ${JSONObject.quote(toast)})")
            }
        }
    }

    private fun sendHubWatchfaceToWatch() {
        saveAndRefreshWf()
        evalJs("window.onWfStatus(${JSONObject.quote("Enviando Watchface para o app do Hub...")}, null)")
        ioScope.launch {
            var toast = "Watchface enviada ao Hub"
            val msg = try {
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (MapSyncService.isRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                WatchfaceSync.send(this@MainActivity, bt, currentMac, wfCfg, MapSyncService.lastLat, MapSyncService.lastLon)
                "Enviada! Abra o app Watchface no Hub da pulseira (não altera o Galaxy Wearable)."
            } catch (e: Throwable) {
                toast = "Erro ao enviar Watchface"
                "Erro BT ao enviar Watchface para o Hub: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                evalJs("window.onWfStatus(${JSONObject.quote(msg)}, ${JSONObject.quote(toast)})")
            }
        }
    }

    private fun restoreWatchfaceManagerOnWatch() {
        evalJs("window.onWfStatus(${JSONObject.quote("Restaurando seletor original (wf_manager.cfg)...")}, null)")
        ioScope.launch {
            var toast = "Seletor restaurado"
            val msg = try {
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (MapSyncService.isRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                val stock = try { assets.open("f3x/wf_manager_stock.cfg").use { it.readBytes() } } catch (_: Throwable) { null }
                NativeWatchfaceBuilder.restoreManagerCfg(bt, currentMac, stock) { step ->
                    uiHandler.post { evalJs("window.onWfStatus(${JSONObject.quote(step)}, null)") }
                }
            } catch (e: Throwable) {
                toast = "Erro ao restaurar"
                "Erro BT ao restaurar wf_manager.cfg: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                evalJs("window.onWfStatus(${JSONObject.quote(msg)}, ${JSONObject.quote(toast)})")
            }
        }
    }

    private fun routeToQuery(query: String) {
        evalJs("switchTab(1)")
        routeBadgeText = "Calculando rota para '$query'..."
        pushStateToWeb()
        ioScope.launch {
            val res = OsrmRouter.resolveAndRoute(MapSyncService.lastLat, MapSyncService.lastLon, query)
            withContext(Dispatchers.Main) {
                if (res != null) {
                    MapSyncService.futureRoute = res.points
                    MapSyncService.destination = OsmTileRenderer.GeoPoint(res.destLat, res.destLon)
                    MapSyncService.destinationLabel = res.destName
                    routeBadgeText = "Rota ativa: ${res.destName}"
                    refreshLocalPreview()
                    if (!MapSyncService.isRunning) toggleSync() else MapSyncService.triggerImmediateUpdate()
                    showWebToast("Rota calculada")
                } else {
                    routeBadgeText = "Não foi possível encontrar '$query'"
                    showWebToast("Destino não encontrado")
                }
                pushStateToWeb()
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: return
        routeToQuery(shared)
    }

    private fun installPickedF3x(uri: Uri) {
        evalJs("window.onF3xStatus(${JSONObject.quote("Validando e enviando .f3x via Bluetooth...")}, null)")
        ioScope.launch {
            var toast = "App .f3x instalado"
            val result = try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Não foi possível ler o arquivo")
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                if (MapSyncService.isRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                val info = F3xInstaller.validate(bytes)
                val slot = when {
                    info.name.equals("Live Map", true) -> 0
                    info.name.equals("To-Do", true) -> 1
                    info.name.equals("Watchface", true) -> 2
                    else -> 3
                }
                F3xInstaller.install(bt, currentMac, bytes, slot)
            } catch (e: Throwable) {
                toast = "Erro ao instalar .f3x"
                "Erro ao instalar .f3x: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                evalJs("window.onF3xStatus(${JSONObject.quote(result)}, ${JSONObject.quote(toast)})")
            }
        }
    }

    private fun refreshLocalPreview() {
        ioScope.launch {
            val nav = NavNotificationListener.current
            val navFresh = nav.active && (System.currentTimeMillis() - nav.updatedAtMs < 120_000L)
            val hasManualRoute = MapSyncService.futureRoute.size >= 2 || MapSyncService.destination != null
            val bmp = previewRenderer.render(
                lat = MapSyncService.lastLat,
                lon = MapSyncService.lastLon,
                zoom = selectedZoom,
                headingDeg = 0f,
                trackUp = false,
                theme = selectedTheme,
                speedKmh = 0,
                futureRoute = MapSyncService.futureRoute,
                destination = MapSyncService.destination,
                navActive = navFresh,
                turnCode = if (navFresh) nav.turnCode else 0,
                distTurnM = if (navFresh) nav.distTurnM else 0,
                streetName = if (navFresh) nav.street else if (hasManualRoute) MapSyncService.destinationLabel else "",
                overSpeed = false,
                view25D = MapSyncService.view25DEnabled
            )
            if (!MapSyncService.isRunning) {
                pushBitmapAsync(bmp, "window.setMapPreview")
            }
        }
    }

    private fun sendTestFrameToWatch() {
        saveSettings()
        showWebToast("Enviando teste...")
        ioScope.launch {
            val msg = try {
                val bmp = previewRenderer.render(
                    lat = MapSyncService.lastLat, lon = MapSyncService.lastLon, zoom = selectedZoom,
                    headingDeg = 25f, trackUp = true, theme = selectedTheme, speedKmh = 42,
                    futureRoute = MapSyncService.futureRoute, destination = MapSyncService.destination,
                    navActive = true, turnCode = 3, distTurnM = 320, streetName = MapSyncService.destinationLabel.ifBlank { "Av. Rio Branco" }, overSpeed = selectedSpeedLimit in 1..41,
                    view25D = MapSyncService.view25DEnabled
                )
                val meta = F3mEncoder.NavMeta(
                    seq = (System.currentTimeMillis() / 1000L).toInt(), navActive = true, gpsFix = true, buzz = true,
                    turnCode = 3, zoom = selectedZoom, heading = 25, speedKmh = 42, etaMin = 8, distTurnM = 70, distTotalM = 2400,
                    turnText = "Teste: Vire à direita", sunTheme = selectedTheme == OsmTileRenderer.MapTheme.SUN, keepOn = MapSyncService.autoKeepOn
                )
                val bytes = F3mEncoder.encode(bmp, meta)
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                val client = Fit3RfcommClient(bt)
                try { client.sendFile(currentMac, bytes) } finally { client.close() }
                pushBitmapAsync(bmp, "window.setMapPreview")
                "Teste enviado para o Fit3!"
            } catch (e: Throwable) {
                "Erro teste BT: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                customNavBanner = msg
                pushStateToWeb()
                showWebToast(msg)
            }
        }
    }

    private fun toggleSync() {
        if (MapSyncService.isRunning) {
            stopService(Intent(this, MapSyncService::class.java))
            showWebToast("Mapa parado")
        } else {
            saveSettings()
            startForegroundService(Intent(this, MapSyncService::class.java).apply {
                putExtra(MapSyncService.EXTRA_MAC, currentMac)
                putExtra(MapSyncService.EXTRA_ZOOM, selectedZoom)
                putExtra(MapSyncService.EXTRA_INTERVAL_SEC, selectedInterval)
                putExtra(MapSyncService.EXTRA_AUTO_STARTED, false)
            })
            showWebToast("Mapa iniciado")
        }
        pushStateToWeb()
    }

    private fun saveSettings() {
        MapSyncService.currentZoom = selectedZoom
        MapSyncService.currentTheme = selectedTheme
        MapSyncService.speedLimitKmh = selectedSpeedLimit
        getSharedPreferences("fit3_map", MODE_PRIVATE).edit()
            .putString("mac", currentMac)
            .putInt("zoom", selectedZoom)
            .putInt("interval", selectedInterval)
            .putString("theme", selectedTheme.id)
            .putBoolean("auto_zoom", MapSyncService.autoZoomEnabled)
            .putBoolean("view_25d", MapSyncService.view25DEnabled)
            .putString("mapbox_token", MapSyncService.mapboxToken)
            .putBoolean("smart_skip", MapSyncService.smartSkipEnabled)
            .putBoolean("turns_only_eco", MapSyncService.turnsOnlyEco)
            .putBoolean("auto_keep_on", MapSyncService.autoKeepOn)
            .putInt("speed_limit", selectedSpeedLimit)
            .putBoolean("auto_start_maps", autoStartMaps)
            .apply()
    }

    private fun isBackgroundLocationGranted(): Boolean {
        val fineOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineOk) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else true
    }

    private fun requestBackgroundLocationPermission() {
        val fineOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineOk) { requestRuntimePermissions(); return }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = Uri.parse("package:$packageName") }) }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val expected = ComponentName(this, NavNotificationListener::class.java).flattenToString()
        return flat.contains(expected) || flat.contains(packageName)
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { perms += Manifest.permission.BLUETOOTH_CONNECT; perms += Manifest.permission.BLUETOOTH_SCAN }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { perms += Manifest.permission.POST_NOTIFICATIONS }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 1)
    }
}
