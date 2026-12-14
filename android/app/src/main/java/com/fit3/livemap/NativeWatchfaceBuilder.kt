package com.fit3.livemap

import android.bluetooth.BluetoothAdapter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Generates and installs 100% NATIVE Samsung Galaxy Fit3 watchfaces (LQ_WF format)
 * directly into /user/wf/custom1/ and registers them in /user/wf/wf_manager.cfg
 * so they appear in the watch's official built-in Watchface Selector!
 */
object NativeWatchfaceBuilder {

    const val W = 256
    const val H = 402
    const val PREVIEW_W = 178
    const val PREVIEW_H = 280

    data class NativeConfig(
        val slotIndex: Int = 1,          // 1..3 -> /user/wf/custom1..3
        val layout: Int = 0,             // 0=Empilhado (Apple Big), 1=Horizontal, 2=Foto Minimal
        val fontStyle: Int = 0,          // 0=Moderno Bold, 1=Digital Mono, 2=Elegante Serif, 3=Fino Clean
        val clockPos: Int = 1,           // 0=Topo, 1=Centro, 2=Base
        val bgColor: Int = Color.BLACK,
        val bgGradColor: Int = Color.rgb(12, 24, 48),
        val hourColor: Int = Color.WHITE,
        val minColor: Int = Color.rgb(45, 130, 255),
        val metricColor: Int = Color.rgb(180, 210, 255),
        val showMetrics: Boolean = true,
        val bgPhoto: Bitmap? = null      // Optional gallery photo cropped to 256x402
    )

    private fun typefaceFor(style: Int): Typeface = when (style) {
        1 -> Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        2 -> Typeface.create(Typeface.SERIF, Typeface.BOLD)
        3 -> Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        else -> Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    /** Renders the 256x402 background bitmap (photo with readability scrim, or sleek AMOLED gradient). */
    fun buildBackground(cfg: NativeConfig): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        if (cfg.bgPhoto != null) {
            val src = cfg.bgPhoto
            val scale = maxOf(W.toFloat() / src.width, H.toFloat() / src.height)
            val sw = (src.width * scale).toInt()
            val sh = (src.height * scale).toInt()
            val scaled = Bitmap.createScaledBitmap(src, sw, sh, true)
            c.drawBitmap(scaled, (W - sw) / 2f, (H - sh) / 2f, Paint(Paint.FILTER_BITMAP_FLAG))
            if (scaled !== src) scaled.recycle()
            // Subtle dark vignette so clock digits stay super crisp on any photo
            val scrim = Paint().apply {
                shader = LinearGradient(
                    0f, 0f, 0f, H.toFloat(),
                    intArrayOf(Color.argb(115, 0, 0, 0), Color.argb(65, 0, 0, 0), Color.argb(145, 0, 0, 0)),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), scrim)
        } else if (cfg.bgColor != cfg.bgGradColor) {
            val p = Paint().apply {
                shader = LinearGradient(0f, 0f, 0f, H.toFloat(), cfg.bgColor, cfg.bgGradColor, Shader.TileMode.CLAMP)
            }
            c.drawRect(0f, 0f, W.toFloat(), H.toFloat(), p)
        } else {
            c.drawColor(cfg.bgColor)
        }
        return bmp
    }

    /** Renders a live 256x402 preview for the Android editor UI and for preview.bin. */
    fun renderPreview(cfg: NativeConfig): Bitmap {
        val bmp = buildBackground(cfg)
        val c = Canvas(bmp)
        val (dw, dh) = digitSize(cfg.layout)
        val (hx0, hy0, mx0, my0) = digitPositions(cfg, dw, dh)
        val tf = typefaceFor(cfg.fontStyle)

        drawDigitOnCanvas(c, "1", hx0, hy0, dw, dh, cfg.hourColor, tf)
        drawDigitOnCanvas(c, "0", hx0 + dw - 6, hy0, dw, dh, cfg.hourColor, tf)
        drawDigitOnCanvas(c, "0", mx0, my0, dw, dh, cfg.minColor, tf)
        drawDigitOnCanvas(c, "8", mx0 + dw - 6, my0, dw, dh, cfg.minColor, tf)

        if (cfg.showMetrics) {
            val mp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = cfg.metricColor
                textSize = 22f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val my = if (cfg.clockPos == 2) 48f else 376f
            c.drawText("6.420    78 bpm", W / 2f, my, mp)
        }
        return bmp
    }

    private fun digitSize(layout: Int): Pair<Int, Int> = when (layout) {
        0 -> 78 to 108   // Stacked big (Apple Numerals Duo style)
        1 -> 54 to 84    // Horizontal HH MM
        else -> 64 to 92 // Minimal photo clock
    }

    private data class ClockCoords(val hx: Int, val hy: Int, val mx: Int, val my: Int)

    private fun digitPositions(cfg: NativeConfig, dw: Int, dh: Int): ClockCoords {
        return if (cfg.layout == 1) {
            // Horizontal HH MM
            val totalW = dw * 4 - 8
            val sx = ((W - totalW) / 2).coerceAtLeast(4)
            val sy = when (cfg.clockPos) {
                0 -> 46
                2 -> H - dh - 56
                else -> (H - dh) / 2
            }
            ClockCoords(sx, sy, sx + dw * 2 + 2, sy)
        } else {
            // Stacked HH over MM
            val pairW = dw * 2 - 6
            val hx = ((W - pairW) / 2).coerceAtLeast(8)
            val totalH = dh * 2 - 8
            val hy = when (cfg.clockPos) {
                0 -> 34
                2 -> H - totalH - 46
                else -> (H - totalH) / 2 - 8
            }
            ClockCoords(hx, hy, hx, hy + dh - 8)
        }
    }

    private fun drawDigitOnCanvas(c: Canvas, ch: String, x: Int, y: Int, w: Int, h: Int, color: Int, tf: Typeface) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            typeface = tf
            textSize = h * 0.88f
            textAlign = Paint.Align.CENTER
            setShadowLayer(4f, 0f, 2f, Color.argb(140, 0, 0, 0))
        }
        val fm = p.fontMetrics
        val baseline = y + (h - (fm.descent - fm.ascent)) / 2f - fm.ascent
        c.drawText(ch, x + w / 2f, baseline, p)
    }

    private fun renderDigitBitmap(digit: Int, w: Int, h: Int, color: Int, tf: Typeface): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawDigitOnCanvas(c, digit.toString(), 0, 0, w, h, color, tf)
        return bmp
    }

    /** Encodes a Bitmap into the Galaxy Fit3 native watchface image block (0x82 RGB565 or 0x80 RGB565+Alpha8). */
    private fun encodeImageBlock(bmp: Bitmap, withAlpha: Boolean): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val bpp = if (withAlpha) 3 else 2
        val rawLen = w * h * bpp
        val bb = ByteBuffer.allocate(16 + rawLen).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(w.toShort())
        bb.putShort(h.toShort())
        bb.putInt(if (withAlpha) 0x80 else 0x82)
        bb.putInt(rawLen + 4)
        bb.putInt(0)
        for (c in px) {
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val rgb565 = ((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or (b ushr 3)
            bb.put((rgb565 and 0xFF).toByte())
            bb.put(((rgb565 ushr 8) and 0xFF).toByte())
            if (withAlpha) {
                bb.put(((c ushr 24) and 0xFF).toByte())
            }
        }
        return bb.array()
    }

    /** Builds setting.bin (256 bytes, LQ_WF header). */
    private fun buildSettingBin(slotIdx: Int): ByteArray {
        val wfNum = 900 + slotIdx
        val idStr = String.format("%05d", wfNum)
        val name = "SM-R390_${idStr}_256x402"
        val uniqueId = 10900 + slotIdx
        val out = ByteArray(256)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        "LQ_WF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        bb.putInt(0x0C, 0x12345678)
        idStr.toByteArray(Charsets.US_ASCII).copyInto(out, 0x10)
        bb.putInt(0x30, uniqueId)
        bb.putShort(0x34, 1)         // 1 style (style0.bin)
        bb.putShort(0x36, -1)        // 0xFFFF
        name.toByteArray(Charsets.US_ASCII).copyInto(out, 0x39)
        name.toByteArray(Charsets.US_ASCII).copyInto(out, 0x79)
        return out
    }

    /** Builds preview.bin (178x280 RGB565 block). */
    private fun buildPreviewBin(cfg: NativeConfig): ByteArray {
        val full = renderPreview(cfg)
        val scaled = Bitmap.createScaledBitmap(full, PREVIEW_W, PREVIEW_H, true)
        val bytes = encodeImageBlock(scaled, withAlpha = false)
        scaled.recycle()
        full.recycle()
        return bytes
    }

    /** Builds style0.bin (or aod.bin when isAod=true). */
    private fun buildStyleBin(cfg: NativeConfig, isAod: Boolean): ByteArray {
        val (dw, dh) = digitSize(cfg.layout)
        val (hx, hy, mx, my) = digitPositions(cfg, dw, dh)
        val tf = typefaceFor(cfg.fontStyle)

        val dataStream = ByteArrayOutputStream()
        val bgOff = 0
        if (!isAod) {
            val bgBmp = buildBackground(cfg)
            dataStream.write(encodeImageBlock(bgBmp, withAlpha = false))
            bgBmp.recycle()
        }

        val hCol = if (isAod) dimColor(cfg.hourColor) else cfg.hourColor
        val mCol = if (isAod) dimColor(cfg.minColor) else cfg.minColor

        val hOffsets = IntArray(10)
        for (d in 0..9) {
            hOffsets[d] = dataStream.size()
            val db = renderDigitBitmap(d, dw, dh, hCol, tf)
            dataStream.write(encodeImageBlock(db, withAlpha = true))
            db.recycle()
        }
        val mOffsets = IntArray(10)
        for (d in 0..9) {
            mOffsets[d] = dataStream.size()
            val db = renderDigitBitmap(d, dw, dh, mCol, tf)
            dataStream.write(encodeImageBlock(db, withAlpha = true))
            db.recycle()
        }

        val descStream = ByteArrayOutputStream()
        var wid = 0

        // Widget 0: Full-screen background image (non-AOD only)
        if (!isAod) {
            descStream.write(buildImageWidget(wid++, 0, 0, bgOff))
        }

        // Hour tens (0..2), Hour ones (0..9), Minute tens (0..5), Minute ones (0..9)
        descStream.write(buildSelectWidget(wid++, 2, hx, hy, hOffsets.sliceArray(0..2)))
        descStream.write(buildSelectWidget(wid++, 3, hx + dw - 6, hy, hOffsets))
        descStream.write(buildSelectWidget(wid++, 10, mx, my, mOffsets.sliceArray(0..5)))
        descStream.write(buildSelectWidget(wid++, 11, mx + dw - 6, my, mOffsets))

        // Optional native dynamic text metrics (Steps = 29, HR = 41)
        if (!isAod && cfg.showMetrics) {
            val metricY = if (cfg.clockPos == 2) 22 else 362
            descStream.write(buildTextWidget(wid++, 29, 16, metricY, 108, 28, cfg.metricColor))
            descStream.write(buildTextWidget(wid++, 41, 136, metricY, 104, 28, cfg.metricColor))
        }

        val descBytes = descStream.toByteArray()
        val dataBytes = dataStream.toByteArray()
        val dataOffset = 24 + descBytes.size

        val out = ByteBuffer.allocate(dataOffset + dataBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(0x12345678)
        out.putInt(wid)
        out.putInt(descBytes.size)
        out.putInt(dataBytes.size)
        out.putInt(0x00000200)
        out.putInt(dataOffset)
        out.put(descBytes)
        out.put(dataBytes)
        return out.array()
    }

    private fun buildImageWidget(wid: Int, x: Int, y: Int, imgOffset: Int): ByteArray {
        val bb = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(1)                 // type = IMAGE
        bb.putInt(0)                 // data_type = static
        bb.putInt(0)
        bb.putShort(40)              // record_size
        bb.putShort(wid.toShort())
        bb.putLong(0)
        bb.putShort(x.toShort())
        bb.putShort(y.toShort())
        bb.putShort(0)
        bb.putShort(0x0014)
        bb.putInt(imgOffset)
        bb.putInt(0)
        return bb.array()
    }

    private fun buildSelectWidget(wid: Int, dataType: Int, x: Int, y: Int, offsets: IntArray): ByteArray {
        val recSize = 36 + offsets.size * 4
        val bb = ByteBuffer.allocate(recSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(3)                 // type = SELECT_PIC
        bb.putInt(dataType)
        bb.putInt(0)
        bb.putShort(recSize.toShort())
        bb.putShort(wid.toShort())
        bb.putLong(0)
        bb.putShort(x.toShort())
        bb.putShort(y.toShort())
        bb.putShort(0)
        bb.putShort(0x0014)
        bb.putInt(offsets.size)
        for (o in offsets) bb.putInt(o)
        return bb.array()
    }

    private fun buildTextWidget(wid: Int, dataType: Int, x: Int, y: Int, w: Int, h: Int, rgba: Int): ByteArray {
        val bb = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(5)                 // type = DYNAMIC TEXT
        bb.putInt(dataType)
        bb.putInt(0)
        bb.putShort(56)
        bb.putShort(wid.toShort())
        bb.putLong(0)
        bb.putShort(x.toShort())
        bb.putShort(y.toShort())
        bb.putShort(w.toShort())
        bb.putShort(h.toShort())
        bb.putShort(0)
        bb.putShort(0x0014)
        bb.put(Color.red(rgba).toByte())
        bb.put(Color.green(rgba).toByte())
        bb.put(Color.blue(rgba).toByte())
        bb.put(0xFF.toByte())
        bb.put(0); bb.put(1); bb.put(0); bb.put(1)
        bb.putShort(-1)
        return bb.array()
    }

    private fun dimColor(c: Int): Int = Color.rgb(
        (Color.red(c) * 65) / 100,
        (Color.green(c) * 65) / 100,
        (Color.blue(c) * 65) / 100
    )

    /**
     * Builds and uploads a complete native watchface into /user/wf/custom{slotIdx}/
     * and safely registers it in /user/wf/wf_manager.cfg so it appears in the official watchface picker!
     */
    fun installNative(
        adapter: BluetoothAdapter,
        mac: String,
        cfg: NativeConfig,
        onProgress: (String) -> Unit = {}
    ) {
        val slotIdx = cfg.slotIndex.coerceIn(1, 3)
        val dir = "/user/wf/custom$slotIdx"
        val nandDir = "/nand$dir"
        val wfId = 900 + slotIdx
        val uniqueStr = (10900 + slotIdx).toString()

        onProgress("Gerando pacote nativo...")
        val setting = buildSettingBin(slotIdx)
        val preview = buildPreviewBin(cfg)
        val style0 = buildStyleBin(cfg, isAod = false)
        val aod = buildStyleBin(cfg, isAod = true)

        val client = Fit3RfcommClient(adapter)
        try {
            onProgress("Enviando setting.bin...")
            client.sendFile(mac, setting, "$dir/setting.bin")
            onProgress("Enviando preview.bin...")
            client.sendFile(mac, preview, "$dir/preview.bin")
            onProgress("Enviando style0.bin (${style0.size / 1024} KB)...")
            client.sendFile(mac, style0, "$dir/style0.bin")
            onProgress("Enviando aod.bin (${aod.size / 1024} KB)...")
            client.sendFile(mac, aod, "$dir/aod.bin")

            onProgress("Lendo /user/wf/wf_manager.cfg...")
            client.close()
            Thread.sleep(400)
            val cfgBytes = client.readFile(mac, "/user/wf/wf_manager.cfg")
                ?: throw IllegalStateException("Nao foi possivel ler /user/wf/wf_manager.cfg")
            val updated = registerInManagerCfg(cfgBytes, wfId, uniqueStr, nandDir)
            onProgress("Registrando no seletor nativo...")
            client.close()
            Thread.sleep(400)
            client.sendFile(mac, updated, "/user/wf/wf_manager.cfg")
        } finally {
            client.close()
        }
    }

    /**
     * Removes custom slots (wfId 901..903 or /custom paths) from /user/wf/wf_manager.cfg
     * so the official Samsung Galaxy Wearable app works normally again.
     * Falls back to the bundled clean stock wf_manager.cfg if the file on the watch is unreadable or corrupt.
     */
    fun restoreManagerCfg(
        adapter: BluetoothAdapter,
        mac: String,
        fallbackStock: ByteArray?,
        onProgress: (String) -> Unit = {}
    ): String {
        val client = Fit3RfcommClient(adapter)
        try {
            onProgress("Lendo /user/wf/wf_manager.cfg da pulseira...")
            val current = try {
                client.readFile(mac, "/user/wf/wf_manager.cfg")
            } catch (_: Throwable) {
                null
            }
            client.close()
            Thread.sleep(400)

            val (cleaned, removedCount, usedFallback) = if (current != null && current.size == 1232) {
                val res = stripCustomSlots(current)
                if (res.first != null) Triple(res.first!!, res.second, false)
                else if (fallbackStock != null && fallbackStock.size == 1232) Triple(fallbackStock, -1, true)
                else throw IllegalStateException("wf_manager.cfg invalido e sem backup")
            } else if (fallbackStock != null && fallbackStock.size == 1232) {
                Triple(fallbackStock, -1, true)
            } else {
                throw IllegalStateException("Nao foi possivel ler /user/wf/wf_manager.cfg")
            }

            onProgress("Enviando wf_manager.cfg restaurado...")
            client.sendFile(mac, cleaned, "/user/wf/wf_manager.cfg")
            return when {
                usedFallback -> "wf_manager.cfg original restaurado! Reinicie a Galaxy Fit3 para o Galaxy Wearable voltar ao normal."
                removedCount > 0 -> "$removedCount slot(s) custom removido(s)! Reinicie a Galaxy Fit3 para o Galaxy Wearable voltar ao normal."
                else -> "wf_manager.cfg verificado e reenviado sem slots custom. Reinicie a Galaxy Fit3."
            }
        } finally {
            client.close()
        }
    }

    private fun stripCustomSlots(orig: ByteArray): Pair<ByteArray?, Int> {
        val buf = orig.copyOf()
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val count = bb.getInt(0).coerceIn(0, 10)
        if (count == 0) return null to 0

        val kept = mutableListOf<ByteArray>()
        val keptIds = mutableListOf<Int>()
        var removed = 0
        for (i in 0 until count) {
            val off = 0x20 + i * 0x78
            val wid = bb.getInt(off)
            val path = String(buf, off + 0x15, 64, Charsets.US_ASCII).substringBefore('\u0000')
            val isCustom = wid in 901..999 || path.contains("/custom", ignoreCase = true)
            if (isCustom || wid <= 0 || path.isBlank()) {
                if (isCustom) removed++
            } else {
                kept.add(buf.copyOfRange(off, off + 0x78))
                keptIds.add(wid)
            }
        }
        if (kept.isEmpty()) return null to removed

        // Clear all 10 slots and write back only valid Samsung stock/Wearable slots
        for (i in 0x20 until buf.size) buf[i] = 0
        bb.putInt(0, kept.size)
        val activeId = bb.getInt(4)
        val prevId = bb.getInt(8)
        if (activeId !in keptIds) bb.putInt(4, keptIds.first())
        if (prevId !in keptIds) bb.putInt(8, keptIds.first())

        kept.forEachIndexed { idx, slotBytes ->
            slotBytes.copyInto(buf, 0x20 + idx * 0x78)
        }
        return buf to removed
    }

    private fun registerInManagerCfg(orig: ByteArray, wfId: Int, uniqueStr: String, nandDir: String): ByteArray {
        val buf = orig.copyOf()
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var count = bb.getInt(0).coerceIn(0, 10)

        var targetSlot = -1
        for (i in 0 until count) {
            val off = 0x20 + i * 0x78
            if (bb.getInt(off) == wfId) {
                targetSlot = i
                break
            }
        }
        if (targetSlot < 0) {
            if (count < 10) {
                targetSlot = count
                count++
                bb.putInt(0, count)
            } else {
                // Replace last slot if all 10 slots are full
                targetSlot = 9
            }
        }

        val off = 0x20 + targetSlot * 0x78
        for (i in 0 until 0x78) buf[off + i] = 0
        bb.putInt(off, wfId)
        uniqueStr.toByteArray(Charsets.US_ASCII).copyInto(buf, off + 0x04)
        nandDir.toByteArray(Charsets.US_ASCII).copyInto(buf, off + 0x15)
        buf[off + 0x56] = 0xFF.toByte()
        buf[off + 0x57] = 0xFF.toByte()
        buf[off + 0x58] = 1 // 1 style (style0.bin)
        buf[off + 0x59] = 0 // active style 0

        return buf
    }
}
