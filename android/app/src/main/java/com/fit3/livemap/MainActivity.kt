package com.fit3.livemap

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Fit3 Hub: Unified Android Companion for Samsung Galaxy Fit3
 *  - Tab 0: Mapa (Live Map + OSRM Blue Route + Battery Saver + Google Maps/Waze Auto-Sync)
 *  - Tab 1: To-Do (Checklist editor + instant Bluetooth sync to /user/todo.dat)
 *  - Tab 2: Watchface & Apps (Visual Watchface Editor + live AMOLED preview + .f3x Installer)
 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val DEFAULT_MAC = "AA:BB:CC:DD:EE:FF"
    }

    private val bgDark = Color.parseColor("#0D1117")
    private val cardBg = Color.parseColor("#161D27")
    private val cardStroke = Color.parseColor("#263244")
    private val textPrimary = Color.parseColor("#F3F6FA")
    private val textMuted = Color.parseColor("#8FA1B8")
    private val accentBlue = Color.parseColor("#2D82FF")

    // Tabs
    private lateinit var btnTabMap: MaterialButton
    private lateinit var btnTabTodo: MaterialButton
    private lateinit var btnTabWf: MaterialButton
    private lateinit var paneMap: LinearLayout
    private lateinit var paneTodo: LinearLayout
    private lateinit var paneWf: LinearLayout
    private var activeTab = 0

    // Header & Map Tab
    private lateinit var tvStatusBadge: TextView
    private lateinit var tvNavBanner: TextView
    private lateinit var tvRouteBadge: TextView
    private lateinit var ivPreview: ImageView
    private lateinit var btnToggle: MaterialButton
    private lateinit var btnTestWatch: MaterialButton
    private lateinit var etSearch: EditText
    private lateinit var tvZoomValue: TextView
    private lateinit var sbZoom: SeekBar
    private lateinit var swAutoZoom: SwitchMaterial
    private lateinit var btnThemeDark: MaterialButton
    private lateinit var btnThemeSun: MaterialButton
    private lateinit var btnThemeMin: MaterialButton
    private lateinit var btnSpeed1: MaterialButton
    private lateinit var btnSpeed2: MaterialButton
    private lateinit var btnSpeed5: MaterialButton
    private lateinit var swSmartSkip: SwitchMaterial
    private lateinit var swTurnsOnly: SwitchMaterial
    private lateinit var swAutoKeepOn: SwitchMaterial
    private lateinit var btnLim0: MaterialButton
    private lateinit var btnLim60: MaterialButton
    private lateinit var btnLim80: MaterialButton
    private lateinit var btnLim100: MaterialButton
    private lateinit var swAutoMaps: SwitchMaterial
    private lateinit var btnNotifPerm: MaterialButton
    private lateinit var btnBatteryPerm: MaterialButton
    private lateinit var btnBgLocPerm: MaterialButton

    // To-Do Tab
    private val todoItems = mutableListOf<TodoSync.Task>()
    private lateinit var etNewTodoTime: EditText
    private lateinit var etNewTodo: EditText
    private lateinit var todoListBox: LinearLayout
    private lateinit var tvTodoStatus: TextView
    private lateinit var btnSendTodo: MaterialButton

    // Watchface & Apps Tab
    private var wfCfg = WatchfaceSync.Config()
    private lateinit var ivWfPreview: ImageView
    private lateinit var btnWfLay0: MaterialButton
    private lateinit var btnWfLay1: MaterialButton
    private lateinit var btnWfLay2: MaterialButton
    private lateinit var etWfTag: EditText
    private lateinit var tvWfStatus: TextView
    private lateinit var btnSendWf: MaterialButton
    private lateinit var btnInstallF3x: MaterialButton
    private lateinit var tvF3xStatus: TextView
    private lateinit var etMac: EditText

    private var selectedZoom = 17
    private var selectedInterval = 2
    private var selectedTheme = OsmTileRenderer.MapTheme.DARK
    private var selectedSpeedLimit = 0
    private val ioScope = CoroutineScope(Dispatchers.IO)
    private lateinit var previewRenderer: OsmTileRenderer

    private val f3xPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) installPickedF3x(uri)
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val uiPoller = object : Runnable {
        override fun run() {
            refreshUiState()
            uiHandler.postDelayed(this, 800L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        previewRenderer = OsmTileRenderer(File(cacheDir, "osm_tiles"))
        val prefs = getSharedPreferences("fit3_map", MODE_PRIVATE)
        selectedZoom = prefs.getInt("zoom", 17).coerceIn(14, 19)
        selectedInterval = prefs.getInt("interval", 2).coerceIn(1, 5)
        selectedTheme = OsmTileRenderer.MapTheme.fromId(prefs.getString("theme", "dark"))
        selectedSpeedLimit = prefs.getInt("speed_limit", 0)

        MapSyncService.currentZoom = selectedZoom
        MapSyncService.currentTheme = selectedTheme
        MapSyncService.autoZoomEnabled = prefs.getBoolean("auto_zoom", true)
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
                    TodoSync.Task("08:00", "Beber agua"),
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

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgDark)
        }

        // ---- Top Header + 3-Tab Switcher ----
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111720"))
            setPadding(dp(18), dp(18), dp(18), dp(12))
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Fit3 Hub"
            textSize = 23f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
        })
        titleCol.addView(TextView(this).apply {
            text = "Mapa · To-Do · Watchface · Apps"
            textSize = 12f
            setTextColor(textMuted)
        })
        tvStatusBadge = TextView(this).apply {
            text = "Pronto"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pillBg(Color.parseColor("#2A3546"), dp(20).toFloat())
        }
        headerRow.addView(titleCol)
        headerRow.addView(tvStatusBadge)
        topBar.addView(headerRow)

        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnTabMap = chipBtn("Mapa") { switchTab(0) }
        btnTabTodo = chipBtn("To-Do") { switchTab(1) }
        btnTabWf = chipBtn("Watchface") { switchTab(2) }
        tabRow.addView(btnTabMap); tabRow.addView(spaceX(dp(8)))
        tabRow.addView(btnTabTodo); tabRow.addView(spaceX(dp(8)))
        tabRow.addView(btnTabWf)
        topBar.addView(tabRow)
        outer.addView(topBar)

        // ---- Scrollable Body ----
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = true
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(28))
        }

        paneMap = buildMapPane(prefs)
        paneTodo = buildTodoPane()
        paneWf = buildWatchfacePane(prefs)

        body.addView(paneMap)
        body.addView(paneTodo)
        body.addView(paneWf)
        scroll.addView(body)
        outer.addView(scroll)
        setContentView(outer)

        switchTab(0)
        updateControlsUi()
        refreshTodoRows()
        refreshWfPreview()
        refreshUiState()
        refreshLocalPreview()
        requestRuntimePermissions()
        handleShareIntent(intent)
    }

    private fun switchTab(idx: Int) {
        activeTab = idx
        paneMap.visibility = if (idx == 0) View.VISIBLE else View.GONE
        paneTodo.visibility = if (idx == 1) View.VISIBLE else View.GONE
        paneWf.visibility = if (idx == 2) View.VISIBLE else View.GONE
        val on = accentBlue
        val off = Color.parseColor("#202A38")
        btnTabMap.setBackgroundColor(if (idx == 0) on else off)
        btnTabTodo.setBackgroundColor(if (idx == 1) on else off)
        btnTabWf.setBackgroundColor(if (idx == 2) on else off)
        if (idx == 2) refreshWfPreview()
    }

    // ==================== TAB 0: MAPA ====================
    private fun buildMapPane(prefs: android.content.SharedPreferences): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Live Watch Preview Card
        val previewCard = makeCard()
        val previewCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        tvNavBanner = TextView(this).apply {
            text = "Aguardando rota do Google Maps / Waze"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = pillBg(Color.parseColor("#1E2A3A"), dp(12).toFloat())
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
        }
        tvRouteBadge = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#7CC0FF"))
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        val watchFrame = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.BLACK)
                cornerRadius = dp(24).toFloat()
                setStroke(dp(2), Color.parseColor("#33445C"))
            }
        }
        ivPreview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(196), dp(227))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.parseColor("#12161C"))
        }
        watchFrame.addView(ivPreview)
        previewCol.addView(tvNavBanner)
        previewCol.addView(tvRouteBadge)
        previewCol.addView(watchFrame)
        previewCard.addView(previewCol)
        col.addView(previewCard)

        // Primary Start/Stop + Test Row
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
        }
        btnToggle = MaterialButton(this).apply {
            text = "Iniciar Mapa"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            cornerRadius = dp(16)
            setBackgroundColor(accentBlue)
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1.4f)
            setOnClickListener { toggleSync() }
        }
        btnTestWatch = MaterialButton(this).apply {
            text = "Testar"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            cornerRadius = dp(16)
            setBackgroundColor(Color.parseColor("#243041"))
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 0.7f)
            setOnClickListener { sendTestFrameToWatch() }
        }
        actionRow.addView(btnToggle); actionRow.addView(spaceX(dp(10))); actionRow.addView(btnTestWatch)
        col.addView(actionRow)

        // Destination Search + Casa / Trabalho
        val destCard = makeCard()
        val destCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)) }
        destCol.addView(sectionLabel("DESTINO RAPIDO (ROTA AZUL)"))
        val searchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(8)) }
        etSearch = inputField("Digite endereco ou local...").apply { layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f) }
        val btnGo = MaterialButton(this).apply {
            text = "Ir"; textSize = 14f; setTextColor(Color.WHITE); setBackgroundColor(accentBlue)
            cornerRadius = dp(12); insetTop = 0; insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(dp(58), dp(44))
            setOnClickListener { val q = etSearch.text.toString().trim(); if (q.isNotEmpty()) routeToQuery(q) }
        }
        searchRow.addView(etSearch); searchRow.addView(spaceX(dp(8))); searchRow.addView(btnGo)
        destCol.addView(searchRow)

        val favRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCasa = chipBtn("Casa") {
            val saved = prefs.getString("fav_casa", "").orEmpty()
            if (saved.isNotBlank()) routeToQuery(saved) else showRouteMsg("Digite acima e segure 'Casa' para salvar")
        }.apply {
            setOnLongClickListener {
                val q = etSearch.text.toString().trim()
                if (q.isNotBlank()) { prefs.edit().putString("fav_casa", q).apply(); showRouteMsg("Favorito 'Casa' salvo!") }
                true
            }
        }
        val btnTrab = chipBtn("Trabalho") {
            val saved = prefs.getString("fav_trab", "").orEmpty()
            if (saved.isNotBlank()) routeToQuery(saved) else showRouteMsg("Digite acima e segure 'Trabalho' para salvar")
        }.apply {
            setOnLongClickListener {
                val q = etSearch.text.toString().trim()
                if (q.isNotBlank()) { prefs.edit().putString("fav_trab", q).apply(); showRouteMsg("Favorito 'Trabalho' salvo!") }
                true
            }
        }
        val btnClear = chipBtn("Limpar") {
            MapSyncService.futureRoute = emptyList(); MapSyncService.destination = null; MapSyncService.destinationLabel = ""
            tvRouteBadge.visibility = View.GONE; refreshLocalPreview()
            if (MapSyncService.isRunning) MapSyncService.triggerImmediateUpdate()
        }
        favRow.addView(btnCasa); favRow.addView(spaceX(dp(8))); favRow.addView(btnTrab); favRow.addView(spaceX(dp(8))); favRow.addView(btnClear)
        destCol.addView(favRow)
        destCard.addView(destCol)
        col.addView(destCard)

        // Battery Saver Card
        val ecoCard = makeCard()
        val ecoCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)) }
        ecoCol.addView(sectionLabel("ECONOMIA DE BATERIA"))
        val speedRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(6)) }
        btnSpeed1 = chipBtn("Fluido (1s)") { selectedInterval = 1; saveSettings(); updateControlsUi() }
        btnSpeed2 = chipBtn("Equil. (2s)") { selectedInterval = 2; saveSettings(); updateControlsUi() }
        btnSpeed5 = chipBtn("Eco (5s)") { selectedInterval = 5; saveSettings(); updateControlsUi() }
        speedRow.addView(btnSpeed1); speedRow.addView(spaceX(dp(8))); speedRow.addView(btnSpeed2); speedRow.addView(spaceX(dp(8))); speedRow.addView(btnSpeed5)
        ecoCol.addView(speedRow)

        swSmartSkip = makeSwitch("Pular envio parado (semaforo)", MapSyncService.smartSkipEnabled) { MapSyncService.smartSkipEnabled = it; saveSettings() }
        swTurnsOnly = makeSwitch("Modo Estrada (so perto de curvas <=300m)", MapSyncService.turnsOnlyEco) { MapSyncService.turnsOnlyEco = it; saveSettings() }
        swAutoKeepOn = makeSwitch("Tela acesa automatica so durante rota", MapSyncService.autoKeepOn) { MapSyncService.autoKeepOn = it; saveSettings() }
        ecoCol.addView(swSmartSkip); ecoCol.addView(swTurnsOnly); ecoCol.addView(swAutoKeepOn)
        ecoCard.addView(ecoCol)
        col.addView(ecoCard)

        // Visual, Zoom & Speed Limit Card
        val ctrlCard = makeCard()
        val ctrlCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)) }
        ctrlCol.addView(sectionLabel("VISUAL, ZOOM E ALERTA DE VELOCIDADE"))
        swAutoZoom = makeSwitch("Auto-Zoom pela velocidade", MapSyncService.autoZoomEnabled) { MapSyncService.autoZoomEnabled = it; saveSettings() }
        ctrlCol.addView(swAutoZoom)
        tvZoomValue = TextView(this).apply { textSize = 14f; setTypeface(null, Typeface.BOLD); setTextColor(textPrimary); setPadding(0, dp(4), 0, dp(4)) }
        ctrlCol.addView(tvZoomValue)
        sbZoom = SeekBar(this).apply {
            max = 5; progress = selectedZoom - 14
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { selectedZoom = 14 + p; updateControlsUi() }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) { saveSettings(); refreshLocalPreview(); if (MapSyncService.isRunning) MapSyncService.triggerImmediateUpdate() }
            })
        }
        ctrlCol.addView(sbZoom)

        val themeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, dp(10)) }
        btnThemeDark = chipBtn("AMOLED") { setTheme(OsmTileRenderer.MapTheme.DARK) }
        btnThemeSun = chipBtn("Sol Forte") { setTheme(OsmTileRenderer.MapTheme.SUN) }
        btnThemeMin = chipBtn("Minimal") { setTheme(OsmTileRenderer.MapTheme.MINIMAL) }
        themeRow.addView(btnThemeDark); themeRow.addView(spaceX(dp(8))); themeRow.addView(btnThemeSun); themeRow.addView(spaceX(dp(8))); themeRow.addView(btnThemeMin)
        ctrlCol.addView(themeRow)

        ctrlCol.addView(TextView(this).apply { text = "Alerta limite de velocidade (km/h)"; textSize = 12f; setTextColor(textMuted); setPadding(0, 0, 0, dp(6)) })
        val limRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnLim0 = chipBtn("Off") { setSpeedLimit(0) }
        btnLim60 = chipBtn("60") { setSpeedLimit(60) }
        btnLim80 = chipBtn("80") { setSpeedLimit(80) }
        btnLim100 = chipBtn("100") { setSpeedLimit(100) }
        limRow.addView(btnLim0); limRow.addView(spaceX(dp(6))); limRow.addView(btnLim60); limRow.addView(spaceX(dp(6))); limRow.addView(btnLim80); limRow.addView(spaceX(dp(6))); limRow.addView(btnLim100)
        ctrlCol.addView(limRow)
        ctrlCard.addView(ctrlCol)
        col.addView(ctrlCard)

        // Google Maps Automation Card
        val mapsCard = makeCard()
        val mapsCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)) }
        mapsCol.addView(sectionLabel("AUTOMACAO GOOGLE MAPS & WAZE"))
        swAutoMaps = makeSwitch("Enviar automaticamente ao abrir rota", prefs.getBoolean("auto_start_maps", true)) {
            prefs.edit().putBoolean("auto_start_maps", it).apply()
        }
        mapsCol.addView(swAutoMaps)
        btnNotifPerm = MaterialButton(this).apply {
            textSize = 13f; cornerRadius = dp(12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(4) }
            setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
        btnBatteryPerm = MaterialButton(this).apply {
            textSize = 13f; cornerRadius = dp(12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8) }
            setOnClickListener {
                try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply { data = Uri.parse("package:$packageName") }) }
                catch (_: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
        }
        btnBgLocPerm = MaterialButton(this).apply {
            textSize = 13f; cornerRadius = dp(12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8) }
            setOnClickListener { requestBackgroundLocationPermission() }
        }
        mapsCol.addView(btnNotifPerm); mapsCol.addView(btnBatteryPerm); mapsCol.addView(btnBgLocPerm)
        mapsCard.addView(mapsCol)
        col.addView(mapsCard)

        return col
    }

    // ==================== TAB 1: TO-DO LIST ====================
    private fun buildTodoPane(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val card = makeCard()
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)) }
        inner.addView(sectionLabel("MINHA LISTA TO-DO (ATE 16 TAREFAS)"))

        val addRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, dp(10)) }
        etNewTodoTime = inputField("14:30").apply { layoutParams = LinearLayout.LayoutParams(dp(74), dp(44)) }
        etNewTodo = inputField("Nova tarefa...").apply { layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f) }
        val btnAdd = MaterialButton(this).apply {
            text = "+"; textSize = 18f; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#1D8F52"))
            cornerRadius = dp(12); insetTop = 0; insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(44))
            setOnClickListener {
                val tm = etNewTodoTime.text.toString().trim().take(5)
                val txt = etNewTodo.text.toString().trim()
                if (txt.isNotEmpty() && todoItems.size < 16) {
                    todoItems.add(TodoSync.Task(tm, txt))
                    etNewTodoTime.setText("")
                    etNewTodo.setText("")
                    saveTodoItems()
                    refreshTodoRows()
                }
            }
        }
        addRow.addView(etNewTodoTime); addRow.addView(spaceX(dp(6))); addRow.addView(etNewTodo); addRow.addView(spaceX(dp(6))); addRow.addView(btnAdd)
        inner.addView(addRow)

        todoListBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        inner.addView(todoListBox)

        btnSendTodo = MaterialButton(this).apply {
            text = "Enviar Lista para a Pulseira"
            textSize = 15f; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1D8F52")); cornerRadius = dp(14)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(12) }
            setOnClickListener { sendTodoToWatch() }
        }
        inner.addView(btnSendTodo)

        tvTodoStatus = TextView(this).apply {
            text = "Toque no 'X' para remover. Depois de enviar, abra o app To-Do na pulseira (ou toque em Sync)."
            textSize = 12f; setTextColor(textMuted); setPadding(0, dp(8), 0, 0)
        }
        inner.addView(tvTodoStatus)
        card.addView(inner)
        col.addView(card)
        return col
    }

    private fun refreshTodoRows() {
        todoListBox.removeAllViews()
        if (todoItems.isEmpty()) {
            todoListBox.addView(TextView(this).apply {
                text = "Nenhuma tarefa adicionada."
                textSize = 13f; setTextColor(textMuted); setPadding(0, dp(8), 0, dp(8))
            })
            return
        }
        todoItems.forEachIndexed { idx, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(8), dp(8))
                background = pillBg(Color.parseColor("#0D1117"), dp(12).toFloat())
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
            }
            val labelTxt = if (item.time.isNotBlank()) "[${item.time}]  ${item.title}" else "${idx + 1}. ${item.title}"
            row.addView(TextView(this).apply {
                text = labelTxt
                textSize = 14f; setTextColor(textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            val btnDel = MaterialButton(this).apply {
                text = "X"; textSize = 12f; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#8A2E2E"))
                cornerRadius = dp(10); insetTop = 0; insetBottom = 0
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(34))
                setOnClickListener {
                    todoItems.removeAt(idx)
                    saveTodoItems()
                    refreshTodoRows()
                }
            }
            row.addView(btnDel)
            todoListBox.addView(row)
        }
    }

    private fun saveTodoItems() {
        getSharedPreferences("fit3_map", MODE_PRIVATE).edit()
            .putString("todo_items_v2", todoItems.joinToString("\n") { "${it.time}|${it.title}" })
            .apply()
    }

    private fun sendTodoToWatch() {
        val mac = etMac.text.toString().trim().ifBlank { DEFAULT_MAC }
        btnSendTodo.isEnabled = false
        tvTodoStatus.text = "Enviando ${todoItems.size} tarefas via Bluetooth..."
        ioScope.launch {
            val msg = try {
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                val wasRunning = MapSyncService.isRunning
                if (wasRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                TodoSync.send(bt, mac, todoItems.toList())
                "Enviado! ${todoItems.size} tarefas salvas na pulseira (toque em Sync no To-Do)."
            } catch (e: Throwable) {
                "Erro BT ao enviar To-Do: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                btnSendTodo.isEnabled = true
                tvTodoStatus.text = msg
            }
        }
    }

    // ==================== TAB 2: WATCHFACE EDITOR & .F3X INSTALLER ====================
    private fun buildWatchfacePane(prefs: android.content.SharedPreferences): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Live Watchface Preview
        val prevCard = makeCard()
        val prevCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        prevCol.addView(sectionLabel("EDITOR DE WATCHFACE (PREVIA AO VIVO)"))
        val bezel = LinearLayout(this).apply {
            gravity = Gravity.CENTER; setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.BLACK); cornerRadius = dp(26).toFloat(); setStroke(dp(2), Color.parseColor("#33445C"))
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) }
        }
        ivWfPreview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(168), dp(264))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        bezel.addView(ivWfPreview)
        prevCol.addView(bezel)
        prevCard.addView(prevCol)
        col.addView(prevCard)

        // Style & Complications Card
        val edCard = makeCard()
        val edCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)) }
        edCol.addView(sectionLabel("ESTILO DO RELOGIO"))
        val layRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(10)) }
        btnWfLay0 = chipBtn("Empilhado") { wfCfg = wfCfg.copy(layout = 0); saveAndRefreshWf() }
        btnWfLay1 = chipBtn("Horizontal") { wfCfg = wfCfg.copy(layout = 1); saveAndRefreshWf() }
        btnWfLay2 = chipBtn("Minimal") { wfCfg = wfCfg.copy(layout = 2); saveAndRefreshWf() }
        layRow.addView(btnWfLay0); layRow.addView(spaceX(dp(8))); layRow.addView(btnWfLay1); layRow.addView(spaceX(dp(8))); layRow.addView(btnWfLay2)
        edCol.addView(layRow)

        edCol.addView(TextView(this).apply { text = "Cor de destaque"; textSize = 12f; setTextColor(textMuted); setPadding(0, 0, 0, dp(6)) })
        val accRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(10)) }
        val accents = listOf(
            "Azul" to Color.rgb(45, 130, 255),
            "Verde" to Color.rgb(0, 224, 130),
            "Ouro" to Color.rgb(245, 185, 50),
            "Coral" to Color.rgb(255, 85, 85),
            "Branco" to Color.WHITE
        )
        accents.forEachIndexed { i, (nm, rgb) ->
            accRow.addView(chipBtn(nm) { wfCfg = wfCfg.copy(accentRgb = rgb); saveAndRefreshWf() }.apply {
                setBackgroundColor(if (rgb == Color.WHITE) Color.parseColor("#5A6577") else rgb)
            })
            if (i < accents.lastIndex) accRow.addView(spaceX(dp(5)))
        }
        edCol.addView(accRow)

        edCol.addView(TextView(this).apply { text = "Cor de fundo"; textSize = 12f; setTextColor(textMuted); setPadding(0, 0, 0, dp(6)) })
        val bgRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(10)) }
        val bgs = listOf(
            "AMOLED" to Color.BLACK,
            "Marinho" to Color.rgb(10, 24, 48),
            "Verde" to Color.rgb(10, 34, 24),
            "Grafite" to Color.rgb(24, 28, 36)
        )
        bgs.forEachIndexed { i, (nm, rgb) ->
            bgRow.addView(chipBtn(nm) { wfCfg = wfCfg.copy(bgRgb = rgb); saveAndRefreshWf() }.apply { setBackgroundColor(Color.parseColor("#243041")) })
            if (i < bgs.lastIndex) bgRow.addView(spaceX(dp(6)))
        }
        edCol.addView(bgRow)

        edCol.addView(sectionLabel("ITENS / WIDGETS"))
        edCol.addView(makeSwitch("Mostrar Data (dia/mes)", wfCfg.showDate) { wfCfg = wfCfg.copy(showDate = it); saveAndRefreshWf() })
        edCol.addView(makeSwitch("Mostrar Segundos", wfCfg.showSeconds) { wfCfg = wfCfg.copy(showSeconds = it); saveAndRefreshWf() })
        edCol.addView(makeSwitch("Widget Clima (temperatura real)", wfCfg.showWeather) { wfCfg = wfCfg.copy(showWeather = it); saveAndRefreshWf() })
        edCol.addView(makeSwitch("Widget Bateria do Celular (%)", wfCfg.showBatt) { wfCfg = wfCfg.copy(showBatt = it); saveAndRefreshWf() })
        edCol.addView(makeSwitch("Texto personalizado no rodape", wfCfg.showTag) { wfCfg = wfCfg.copy(showTag = it); saveAndRefreshWf() })

        etWfTag = inputField("Texto no rodape (ex: Seu Nome)").apply {
            setText(wfCfg.tagText)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8) }
        }
        edCol.addView(etWfTag)

        btnSendWf = MaterialButton(this).apply {
            text = "Aplicar Watchface na Pulseira"
            textSize = 15f; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE)
            setBackgroundColor(accentBlue); cornerRadius = dp(14)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(12) }
            setOnClickListener { sendWatchfaceToWatch() }
        }
        edCol.addView(btnSendWf)

        tvWfStatus = TextView(this).apply {
            text = "A watchface sincroniza hora exata, data, clima e bateria do celular via Bluetooth."
            textSize = 12f; setTextColor(textMuted); setPadding(0, dp(8), 0, 0)
        }
        edCol.addView(tvWfStatus)
        edCard.addView(edCol)
        col.addView(edCard)

        // Device MAC & .f3x Installer Card
        val devCard = makeCard()
        val devCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)) }
        devCol.addView(sectionLabel("GALAXY FIT3 & INSTALADOR DE APPS (.F3X)"))
        etMac = inputField(DEFAULT_MAC).apply {
            setText(prefs.getString("mac", DEFAULT_MAC))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8); bottomMargin = dp(10) }
        }
        devCol.addView(etMac)
        btnInstallF3x = MaterialButton(this).apply {
            text = "Instalar app .f3x na Pulseira (sem PC)"
            textSize = 13f; setTextColor(Color.WHITE); setBackgroundColor(Color.parseColor("#2A3B52")); cornerRadius = dp(12)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(46))
            setOnClickListener { f3xPicker.launch(arrayOf("*/*")) }
        }
        devCol.addView(btnInstallF3x)
        tvF3xStatus = TextView(this).apply {
            text = "Escolha qualquer arquivo .f3x no celular (Live Map, To-Do, Watchface) para instalar direto no Hub."
            textSize = 12f; setTextColor(textMuted); setPadding(0, dp(6), 0, 0)
        }
        devCol.addView(tvF3xStatus)
        devCard.addView(devCol)
        col.addView(devCard)

        return col
    }

    private fun saveAndRefreshWf() {
        wfCfg = wfCfg.copy(tagText = etWfTag.text.toString().trim().ifBlank { "Fit3 Hub" })
        getSharedPreferences("fit3_map", MODE_PRIVATE).edit()
            .putInt("wf_layout", wfCfg.layout)
            .putInt("wf_bg", wfCfg.bgRgb)
            .putInt("wf_card", wfCfg.cardRgb)
            .putInt("wf_accent", wfCfg.accentRgb)
            .putBoolean("wf_date", wfCfg.showDate)
            .putBoolean("wf_weather", wfCfg.showWeather)
            .putBoolean("wf_batt", wfCfg.showBatt)
            .putBoolean("wf_tag_on", wfCfg.showTag)
            .putBoolean("wf_sec", wfCfg.showSeconds)
            .putString("wf_tag", wfCfg.tagText)
            .apply()
        refreshWfPreview()
    }

    private fun refreshWfPreview() {
        val on = accentBlue
        val off = Color.parseColor("#243041")
        btnWfLay0.setBackgroundColor(if (wfCfg.layout == 0) on else off)
        btnWfLay1.setBackgroundColor(if (wfCfg.layout == 1) on else off)
        btnWfLay2.setBackgroundColor(if (wfCfg.layout == 2) on else off)
        val batt = WatchfaceSync.getPhoneBatteryPct(this)
        ivWfPreview.setImageBitmap(WatchfaceSync.renderPreview(wfCfg, battPct = batt))
    }

    private fun sendWatchfaceToWatch() {
        saveAndRefreshWf()
        val mac = etMac.text.toString().trim().ifBlank { DEFAULT_MAC }
        btnSendWf.isEnabled = false
        tvWfStatus.text = "Buscando clima e enviando Watchface via Bluetooth..."
        ioScope.launch {
            val msg = try {
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                val wasRunning = MapSyncService.isRunning
                if (wasRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                WatchfaceSync.send(this@MainActivity, bt, mac, wfCfg, MapSyncService.lastLat, MapSyncService.lastLon)
                "Watchface aplicada com sucesso! Abra o app Watchface na pulseira."
            } catch (e: Throwable) {
                "Erro BT ao enviar Watchface: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                btnSendWf.isEnabled = true
                tvWfStatus.text = msg
            }
        }
    }

    // ==================== SHARED LOGIC ====================
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleShareIntent(intent) }
    override fun onResume() { super.onResume(); refreshUiState(); uiHandler.post(uiPoller) }
    override fun onPause() { super.onPause(); uiHandler.removeCallbacks(uiPoller) }

    private fun showRouteMsg(msg: String) {
        tvRouteBadge.visibility = View.VISIBLE
        tvRouteBadge.text = msg
    }

    private fun routeToQuery(query: String) {
        switchTab(0)
        showRouteMsg("Calculando rota azul para '$query'...")
        ioScope.launch {
            val res = OsrmRouter.resolveAndRoute(MapSyncService.lastLat, MapSyncService.lastLon, query)
            withContext(Dispatchers.Main) {
                if (res != null) {
                    MapSyncService.futureRoute = res.points
                    MapSyncService.destination = OsmTileRenderer.GeoPoint(res.destLat, res.destLon)
                    MapSyncService.destinationLabel = res.destName
                    showRouteMsg("Rota azul ativa: ${res.destName} (${res.points.size} pts)")
                    refreshLocalPreview()
                    if (!MapSyncService.isRunning) toggleSync() else MapSyncService.triggerImmediateUpdate()
                } else {
                    showRouteMsg("Nao foi possivel encontrar '$query'")
                }
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim() ?: return
        routeToQuery(shared)
    }

    private fun installPickedF3x(uri: Uri) {
        val mac = etMac.text.toString().trim().ifBlank { DEFAULT_MAC }
        btnInstallF3x.isEnabled = false
        tvF3xStatus.text = "Validando e enviando .f3x via Bluetooth..."
        ioScope.launch {
            val result = try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Nao foi possivel ler o arquivo")
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                val wasRunning = MapSyncService.isRunning
                if (wasRunning) stopService(Intent(this@MainActivity, MapSyncService::class.java))
                val info = F3xInstaller.validate(bytes)
                val slot = when {
                    info.name.equals("Live Map", true) -> 0
                    info.name.equals("To-Do", true) -> 1
                    info.name.equals("Watchface", true) -> 2
                    else -> 3
                }
                F3xInstaller.install(bt, mac, bytes, slot)
            } catch (e: Throwable) {
                "Erro ao instalar .f3x: ${e.message}"
            }
            withContext(Dispatchers.Main) {
                btnInstallF3x.isEnabled = true
                tvF3xStatus.text = result
            }
        }
    }

    private fun setTheme(theme: OsmTileRenderer.MapTheme) {
        selectedTheme = theme; saveSettings(); updateControlsUi(); refreshLocalPreview()
        if (MapSyncService.isRunning) MapSyncService.triggerImmediateUpdate()
    }

    private fun setSpeedLimit(limit: Int) {
        selectedSpeedLimit = limit; MapSyncService.speedLimitKmh = limit; saveSettings(); updateControlsUi()
    }

    private fun refreshLocalPreview() {
        ioScope.launch {
            val bmp = previewRenderer.render(
                lat = MapSyncService.lastLat, lon = MapSyncService.lastLon, zoom = selectedZoom,
                headingDeg = 0f, trackUp = false, theme = selectedTheme, speedKmh = 42,
                futureRoute = MapSyncService.futureRoute, destination = MapSyncService.destination,
                navActive = true, turnCode = 3, distTurnM = 70, overSpeed = selectedSpeedLimit in 1..41
            )
            withContext(Dispatchers.Main) { if (!MapSyncService.isRunning) ivPreview.setImageBitmap(bmp) }
        }
    }

    private fun sendTestFrameToWatch() {
        saveSettings()
        val mac = etMac.text.toString().trim().ifBlank { DEFAULT_MAC }
        btnTestWatch.isEnabled = false; btnTestWatch.text = "..."
        ioScope.launch {
            val msg = try {
                val bmp = previewRenderer.render(
                    lat = MapSyncService.lastLat, lon = MapSyncService.lastLon, zoom = selectedZoom,
                    headingDeg = 25f, trackUp = true, theme = selectedTheme, speedKmh = 42,
                    futureRoute = MapSyncService.futureRoute, destination = MapSyncService.destination,
                    navActive = true, turnCode = 3, distTurnM = 70, overSpeed = selectedSpeedLimit in 1..41
                )
                val meta = F3mEncoder.NavMeta(
                    seq = (System.currentTimeMillis() / 1000L).toInt(), navActive = true, gpsFix = true, buzz = true,
                    turnCode = 3, zoom = selectedZoom, heading = 25, speedKmh = 42, etaMin = 8, distTurnM = 70, distTotalM = 2400,
                    turnText = "Teste: Vire a direita", sunTheme = selectedTheme == OsmTileRenderer.MapTheme.SUN, keepOn = MapSyncService.autoKeepOn
                )
                val bytes = F3mEncoder.encode(bmp, meta)
                val bt = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
                val client = Fit3RfcommClient(bt)
                try { client.sendFile(mac, bytes) } finally { client.close() }
                withContext(Dispatchers.Main) { ivPreview.setImageBitmap(bmp) }
                "Teste enviado para o Fit3!"
            } catch (e: Throwable) { "Erro teste BT: ${e.message}" }
            withContext(Dispatchers.Main) { btnTestWatch.isEnabled = true; btnTestWatch.text = "Testar"; tvNavBanner.text = msg }
        }
    }

    private fun toggleSync() {
        if (MapSyncService.isRunning) {
            stopService(Intent(this, MapSyncService::class.java))
        } else {
            saveSettings()
            val mac = etMac.text.toString().trim().ifBlank { DEFAULT_MAC }
            startForegroundService(Intent(this, MapSyncService::class.java).apply {
                putExtra(MapSyncService.EXTRA_MAC, mac)
                putExtra(MapSyncService.EXTRA_ZOOM, selectedZoom)
                putExtra(MapSyncService.EXTRA_INTERVAL_SEC, selectedInterval)
                putExtra(MapSyncService.EXTRA_AUTO_STARTED, false)
            })
        }
        refreshUiState()
    }

    private fun saveSettings() {
        MapSyncService.currentZoom = selectedZoom
        MapSyncService.currentTheme = selectedTheme
        MapSyncService.speedLimitKmh = selectedSpeedLimit
        getSharedPreferences("fit3_map", MODE_PRIVATE).edit()
            .putString("mac", etMac.text.toString().trim().ifBlank { DEFAULT_MAC })
            .putInt("zoom", selectedZoom)
            .putInt("interval", selectedInterval)
            .putString("theme", selectedTheme.id)
            .putBoolean("auto_zoom", swAutoZoom.isChecked)
            .putBoolean("smart_skip", swSmartSkip.isChecked)
            .putBoolean("turns_only_eco", swTurnsOnly.isChecked)
            .putBoolean("auto_keep_on", swAutoKeepOn.isChecked)
            .putInt("speed_limit", selectedSpeedLimit)
            .putBoolean("auto_start_maps", swAutoMaps.isChecked)
            .apply()
    }

    private fun updateControlsUi() {
        val label = when (selectedZoom) { 14 -> "Cidade"; 15 -> "Bairro"; 16 -> "Avenidas"; 17 -> "Ruas"; 18 -> "Perto"; else -> "Ultra perto" }
        tvZoomValue.text = "Zoom manual: $selectedZoom · $label"
        val on = accentBlue; val off = Color.parseColor("#243041")
        btnThemeDark.setBackgroundColor(if (selectedTheme == OsmTileRenderer.MapTheme.DARK) on else off)
        btnThemeSun.setBackgroundColor(if (selectedTheme == OsmTileRenderer.MapTheme.SUN) on else off)
        btnThemeMin.setBackgroundColor(if (selectedTheme == OsmTileRenderer.MapTheme.MINIMAL) on else off)
        btnSpeed1.setBackgroundColor(if (selectedInterval == 1) on else off)
        btnSpeed2.setBackgroundColor(if (selectedInterval == 2) on else off)
        btnSpeed5.setBackgroundColor(if (selectedInterval == 5) on else off)
        btnLim0.setBackgroundColor(if (selectedSpeedLimit == 0) on else off)
        btnLim60.setBackgroundColor(if (selectedSpeedLimit == 60) on else off)
        btnLim80.setBackgroundColor(if (selectedSpeedLimit == 80) on else off)
        btnLim100.setBackgroundColor(if (selectedSpeedLimit == 100) on else off)
    }

    private fun refreshUiState() {
        val running = MapSyncService.isRunning
        val status = MapSyncService.lastStatus
        if (running) {
            val isErr = status.startsWith("Erro")
            tvStatusBadge.text = if (isErr) "Reconectando..." else "Ao vivo"
            tvStatusBadge.background = pillBg(if (isErr) Color.parseColor("#C94A38") else Color.parseColor("#1D8F52"), dp(20).toFloat())
            btnToggle.text = "Parar Mapa"; btnToggle.setBackgroundColor(Color.parseColor("#D94545"))
        } else {
            tvStatusBadge.text = "Parado"; tvStatusBadge.background = pillBg(Color.parseColor("#2A3546"), dp(20).toFloat())
            btnToggle.text = "Iniciar Mapa"; btnToggle.setBackgroundColor(accentBlue)
        }
        val nav = NavNotificationListener.current
        if (nav.active) {
            val dist = if (nav.distTurnM >= 1000) String.format("%.1f km", nav.distTurnM / 1000f) else "${nav.distTurnM} m"
            val eta = if (nav.etaMin > 0) " · ${nav.etaMin} min" else ""
            tvNavBanner.text = "$dist · ${nav.street}$eta"
        } else if (running) {
            tvNavBanner.text = status
        }
        MapSyncService.lastPreview?.let { if (running) ivPreview.setImageBitmap(it) }

        val notifOk = isNotificationListenerEnabled()
        btnNotifPerm.text = if (notifOk) "Leitura Google Maps / Waze: ATIVA" else "Ativar Leitura Google Maps / Waze"
        btnNotifPerm.setBackgroundColor(if (notifOk) Color.parseColor("#1B5E3C") else Color.parseColor("#B56A14"))
        btnNotifPerm.setTextColor(if (notifOk) Color.parseColor("#D9FFE8") else Color.WHITE)

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batOk = pm.isIgnoringBatteryOptimizations(packageName)
        btnBatteryPerm.text = if (batOk) "Modo Automatico em 2o Plano: ATIVO" else "Liberar 2o Plano Automatico"
        btnBatteryPerm.setBackgroundColor(if (batOk) Color.parseColor("#1B5E3C") else Color.parseColor("#B56A14"))
        btnBatteryPerm.setTextColor(if (batOk) Color.parseColor("#D9FFE8") else Color.WHITE)

        val bgLocOk = isBackgroundLocationGranted()
        btnBgLocPerm.text = if (bgLocOk) "GPS com Tela Bloqueada: ATIVO" else "Ativar GPS com Tela Bloqueada (O tempo todo)"
        btnBgLocPerm.setBackgroundColor(if (bgLocOk) Color.parseColor("#1B5E3C") else Color.parseColor("#B56A14"))
        btnBgLocPerm.setTextColor(if (bgLocOk) Color.parseColor("#D9FFE8") else Color.WHITE)
    }

    private fun isBackgroundLocationGranted(): Boolean {
        val fineOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineOk) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestBackgroundLocationPermission() {
        val fineOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fineOk) {
            requestRuntimePermissions()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+ requires granting "Allow all the time" from App Info > Permissions > Location
            try {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = Uri.parse("package:$packageName") })
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 2)
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val expected = ComponentName(this, NavNotificationListener::class.java).flattenToString()
        return flat.contains(expected) || flat.contains(packageName)
    }

    private fun makeCard(): MaterialCardView = MaterialCardView(this).apply {
        setCardBackgroundColor(cardBg); strokeColor = cardStroke; strokeWidth = dp(1); radius = dp(18).toFloat(); cardElevation = 0f
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) }
    }

    private fun sectionLabel(title: String): TextView = TextView(this).apply {
        text = title; textSize = 11f; letterSpacing = 0.08f; setTypeface(null, Typeface.BOLD); setTextColor(textMuted)
    }

    private fun makeSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit): SwitchMaterial = SwitchMaterial(this).apply {
        text = label; textSize = 13f; setTextColor(textPrimary); isChecked = checked; setPadding(0, dp(4), 0, dp(4))
        setOnCheckedChangeListener { _, c -> onChange(c) }
    }

    private fun inputField(hintTxt: String): EditText = EditText(this).apply {
        hint = hintTxt; setTextColor(textPrimary); setHintTextColor(textMuted); textSize = 14f
        setPadding(dp(12), dp(10), dp(12), dp(10)); background = pillBg(Color.parseColor("#0D1117"), dp(10).toFloat())
    }

    private fun chipBtn(label: String, onClick: () -> Unit): MaterialButton = MaterialButton(this).apply {
        text = label; textSize = 12f; setTextColor(Color.WHITE); cornerRadius = dp(12); insetTop = 0; insetBottom = 0
        setPadding(dp(4), 0, dp(4), 0); layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
        setOnClickListener { onClick() }
    }

    private fun pillBg(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply { setColor(color); cornerRadius = radiusPx }
    private fun spaceX(widthPx: Int): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(widthPx, 1) }
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { perms += Manifest.permission.BLUETOOTH_CONNECT; perms += Manifest.permission.BLUETOOTH_SCAN }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { perms += Manifest.permission.POST_NOTIFICATIONS }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 1)
    }
}
