package com.fit3.livemap

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.BatteryManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Encodes, previews, and pushes custom Watchface configs (/user/wf/custom.f3w, 108 bytes)
 * to the Galaxy Fit3 watchface.c app, with live clock sync, phone battery, and free Open-Meteo weather.
 */
object WatchfaceSync {
    private const val MAGIC = 0x31465746   // "FWF1"
    private const val VERSION: Short = 1
    const val REMOTE_PATH = "/user/wf/custom.f3w"

    const val FLAG_DATE = 1 shl 0
    const val FLAG_WEATHER = 1 shl 1
    const val FLAG_BATT = 1 shl 2
    const val FLAG_TAG = 1 shl 3
    const val FLAG_SECONDS = 1 shl 4

    data class Config(
        val layout: Int = 0,          // 0=Empilhado, 1=Horizontal, 2=Minimalista
        val bgRgb: Int = Color.BLACK,
        val cardRgb: Int = Color.rgb(33, 36, 40),
        val accentRgb: Int = Color.rgb(45, 130, 255),
        val textRgb: Int = Color.WHITE,
        val showDate: Boolean = true,
        val showWeather: Boolean = true,
        val showBatt: Boolean = true,
        val showTag: Boolean = true,
        val showSeconds: Boolean = true,
        val tagText: String = "Fit3 Hub"
    )

    fun toRgb565(color: Int): Short {
        val r = (Color.red(color) shr 3) and 0x1F
        val g = (Color.green(color) shr 2) and 0x3F
        val b = (Color.blue(color) shr 3) and 0x1F
        return ((r shl 11) or (g shl 5) or b).toShort()
    }

    fun getPhoneBatteryPct(context: Context): Int {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        return if (level >= 0 && scale > 0) (level * 100) / scale else 0
    }

    fun fetchWeatherSummary(lat: Double, lon: Double): String {
        return try {
            val url = URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current_weather=true")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("User-Agent", "Fit3Hub/1.0")
            }
            if (conn.responseCode != 200) return "24C"
            val root = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val temp = root.getJSONObject("current_weather").getDouble("temperature").toInt()
            "${temp}C"
        } catch (_: Exception) {
            "24C"
        }
    }

    fun buildDateString(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM", Locale("pt", "BR"))
        return fmt.format(Calendar.getInstance().time).uppercase(Locale.ROOT).replace(".", "")
    }

    fun encode(cfg: Config, weatherTxt: String, battPct: Int, seq: Int): ByteArray {
        val cal = Calendar.getInstance()
        var flags = 0
        if (cfg.showDate) flags = flags or FLAG_DATE
        if (cfg.showWeather) flags = flags or FLAG_WEATHER
        if (cfg.showBatt) flags = flags or FLAG_BATT
        if (cfg.showTag) flags = flags or FLAG_TAG
        if (cfg.showSeconds) flags = flags or FLAG_SECONDS

        val bb = ByteBuffer.allocate(108).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(MAGIC)
        bb.putShort(VERSION)
        bb.putShort(flags.toShort())
        bb.putInt(seq)
        bb.put(cfg.layout.coerceIn(0, 2).toByte())
        bb.put(cal.get(Calendar.HOUR_OF_DAY).toByte())
        bb.put(cal.get(Calendar.MINUTE).toByte())
        bb.put(cal.get(Calendar.SECOND).toByte())
        bb.putShort(toRgb565(cfg.bgRgb))
        bb.putShort(toRgb565(cfg.cardRgb))
        bb.putShort(toRgb565(cfg.accentRgb))
        bb.putShort(toRgb565(cfg.textRgb))
        bb.put(toAsciiFixed(buildDateString(), 20))
        bb.put(toAsciiFixed(weatherTxt, 20))
        bb.put(toAsciiFixed("Cel $battPct%", 16))
        bb.put(toAsciiFixed(cfg.tagText, 28))
        return bb.array()
    }

    fun send(context: Context, adapter: BluetoothAdapter, mac: String, cfg: Config, lat: Double, lon: Double) {
        val weather = if (cfg.showWeather) fetchWeatherSummary(lat, lon) else ""
        val batt = getPhoneBatteryPct(context)
        val seq = (System.currentTimeMillis() / 1000L).toInt()
        val data = encode(cfg, weather, batt, seq)
        val client = Fit3RfcommClient(adapter)
        try {
            client.sendFile(mac, data, REMOTE_PATH)
        } finally {
            client.close()
        }
    }

    /** Render an accurate 256x402 live preview of the Watchface for the Android editor. */
    fun renderPreview(cfg: Config, battPct: Int = 88, weatherTxt: String = "24C"): Bitmap {
        val bmp = Bitmap.createBitmap(256, 402, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(cfg.bgRgb)

        val cal = Calendar.getInstance()
        val hh = String.format("%02d", cal.get(Calendar.HOUR_OF_DAY))
        val mm = String.format("%02d", cal.get(Calendar.MINUTE))
        val ss = String.format("%02d", cal.get(Calendar.SECOND))

        val pDate = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cfg.accentRgb
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val pHuge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cfg.textRgb
            textSize = 78f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val pSub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(170, 182, 198)
            textSize = 20f
            textAlign = Paint.Align.CENTER
        }
        val pAccent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cfg.accentRgb }

        when (cfg.layout) {
            0 -> {
                if (cfg.showDate) c.drawText(buildDateString(), 128f, 38f, pDate)
                c.drawText(hh, 128f, 126f, pHuge)
                pHuge.color = cfg.accentRgb
                c.drawText(mm, 128f, 206f, pHuge)
                if (cfg.showSeconds) c.drawText(ss, 212f, 206f, pSub)
                c.drawRoundRect(RectF(78f, 228f, 178f, 233f), 2f, 2f, pAccent)
            }
            1 -> {
                if (cfg.showDate) c.drawText(buildDateString(), 128f, 68f, pDate)
                pHuge.textSize = 64f
                c.drawText("$hh:$mm", 128f, 168f, pHuge)
                if (cfg.showSeconds) c.drawText(ss, 128f, 208f, pSub)
                c.drawRoundRect(RectF(78f, 232f, 178f, 237f), 2f, 2f, pAccent)
            }
            else -> {
                if (cfg.showDate) c.drawText(buildDateString(), 128f, 94f, pDate)
                pHuge.textSize = 60f
                c.drawText("$hh:$mm", 128f, 178f, pHuge)
                c.drawRoundRect(RectF(96f, 216f, 160f, 221f), 2f, 2f, pAccent)
            }
        }

        val pCard = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cfg.cardRgb }
        val pCardTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = cfg.textRgb
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        if (cfg.showWeather) {
            c.drawRoundRect(RectF(10f, 254f, 124f, 322f), 18f, 18f, pCard)
            c.drawText(weatherTxt, 67f, 296f, pCardTxt)
        }
        if (cfg.showBatt) {
            c.drawRoundRect(RectF(132f, 254f, 246f, 322f), 18f, 18f, pCard)
            c.drawText("Cel $battPct%", 189f, 296f, pCardTxt)
        }
        if (cfg.showTag) {
            c.drawText(cfg.tagText.take(24), 128f, 366f, pSub)
        }
        return bmp
    }

    private fun toAsciiFixed(text: String, len: Int): ByteArray {
        val norm = Normalizer.normalize(text, Normalizer.Form.NFD)
        val clean = buildString {
            for (ch in norm) if (ch.code in 32..126) append(ch)
        }
        val bytes = ByteArray(len)
        val src = clean.toByteArray(Charsets.US_ASCII)
        System.arraycopy(src, 0, bytes, 0, minOf(src.size, len - 1))
        return bytes
    }
}
