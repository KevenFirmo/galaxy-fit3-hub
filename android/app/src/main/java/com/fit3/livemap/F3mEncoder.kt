package com.fit3.livemap

import android.graphics.Bitmap
import android.graphics.Color
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.zip.CRC32

/**
 * Encodes a 256x296 Bitmap + navigation metadata into the 38,080-byte .f3m binary format
 * read by src/watch/apps/map.c on the Galaxy Fit3.
 * Supports both AMOLED Dark and High-Contrast Daylight palettes.
 */
object F3mEncoder {
    const val MAP_W = 256
    const val MAP_H = 402
    const val HEADER_SIZE = 128
    const val PALETTE_SIZE = 64
    const val PIXEL_SIZE = (MAP_W * MAP_H) / 2       // 51,456 bytes
    const val IMG_SIZE = PALETTE_SIZE + PIXEL_SIZE   // 51,520 bytes
    const val TOTAL_SIZE = HEADER_SIZE + IMG_SIZE    // 51,648 bytes

    const val MAGIC = 0x314D3346                     // "F3M1"
    const val VERSION: Short = 1

    const val FLAG_NAV = 1 shl 0
    const val FLAG_GPS = 1 shl 1
    const val FLAG_BUZZ = 1 shl 2
    const val FLAG_KEEP_ON = 1 shl 3

    val PALETTE_DARK = intArrayOf(
        Color.rgb(0, 0, 0),        // 0: pure AMOLED black
        Color.rgb(28, 28, 30),     // 1: Apple dark card (#1C1C1E)
        Color.rgb(38, 38, 42),     // 2: minor roads / blocks (#26262A)
        Color.rgb(58, 58, 63),     // 3: secondary roads (#3A3A3F)
        Color.rgb(92, 94, 102),    // 4: primary roads
        Color.rgb(152, 152, 159),  // 5: muted labels (#98989F)
        Color.rgb(202, 208, 218),  // 6: bright major roads
        Color.rgb(255, 255, 255),  // 7: crisp white text & arrows
        Color.rgb(50, 210, 255),   // 8: bright cyan route (#32D2FF)
        Color.rgb(10, 132, 255),   // 9: Apple blue maneuver circle (#0A84FF)
        Color.rgb(48, 209, 88),    // 10: Apple green position arrow (#30D158)
        Color.rgb(22, 90, 43),     // 11: green halo / parks
        Color.rgb(255, 69, 58),    // 12: Apple red north dot / overspeed (#FF453A)
        Color.rgb(22, 54, 92),     // 13: water
        Color.rgb(245, 185, 50),   // 14: highways / amber
        Color.rgb(18, 22, 28)      // 15: subtle dark land
    )

    val PALETTE_SUN = intArrayOf(
        Color.rgb(245, 245, 242),  // 0: bright daylight land
        Color.rgb(218, 220, 224),  // 1: buildings
        Color.rgb(178, 226, 184),  // 2: parks
        Color.rgb(142, 198, 245),  // 3: water
        Color.rgb(152, 152, 159),  // 4: muted labels (#98989F)
        Color.rgb(74, 82, 94),     // 5: secondary roads
        Color.rgb(28, 28, 30),     // 6: Apple dark HUD cards (#1C1C1E)
        Color.rgb(220, 128, 0),    // 7: highways
        Color.rgb(50, 210, 255),   // 8: bright cyan route (#32D2FF)
        Color.rgb(10, 132, 255),   // 9: Apple blue maneuver circle (#0A84FF)
        Color.rgb(48, 209, 88),    // 10: Apple green position arrow (#30D158)
        Color.rgb(255, 69, 58),    // 11: Apple red north dot / overspeed (#FF453A)
        Color.rgb(255, 255, 255),  // 12: crisp white
        Color.rgb(0, 0, 0),        // 13: pure black casing / ink
        Color.rgb(160, 120, 65),   // 14: footpaths
        Color.rgb(255, 195, 0)     // 15: yellow highlight
    )

    data class NavMeta(
        val seq: Int,
        val navActive: Boolean = false,
        val gpsFix: Boolean = false,
        val buzz: Boolean = false,
        val turnCode: Int = 0,
        val zoom: Int = 17,
        val heading: Int = 0,
        val speedKmh: Int = 0,
        val etaMin: Int = 0,
        val distTurnM: Int = 0,
        val distTotalM: Int = 0,
        val turnText: String = "",
        val infoText: String = "",
        val sunTheme: Boolean = false,
        val keepOn: Boolean = false
    )

    private val lutDark: ByteArray by lazy { buildLut(PALETTE_DARK) }
    private val lutSun: ByteArray by lazy { buildLut(PALETTE_SUN) }

    private fun buildLut(palette: IntArray): ByteArray {
        val pr = IntArray(16) { Color.red(palette[it]) }
        val pg = IntArray(16) { Color.green(palette[it]) }
        val pb = IntArray(16) { Color.blue(palette[it]) }
        val lut = ByteArray(32768)
        var idx = 0
        for (r5 in 0 until 32) {
            val r = (r5 shl 3) or (r5 ushr 2)
            for (g5 in 0 until 32) {
                val g = (g5 shl 3) or (g5 ushr 2)
                for (b5 in 0 until 32) {
                    val b = (b5 shl 3) or (b5 ushr 2)
                    var bestIdx = 0
                    var bestDist = Int.MAX_VALUE
                    for (i in 0 until 16) {
                        val dr = r - pr[i]
                        val dg = g - pg[i]
                        val db = b - pb[i]
                        val d = dr * dr + dg * dg + db * db
                        if (d < bestDist) {
                            bestDist = d
                            bestIdx = i
                        }
                    }
                    lut[idx++] = bestIdx.toByte()
                }
            }
        }
        return lut
    }

    fun encode(bitmap: Bitmap, meta: NavMeta): ByteArray {
        val scaled = if (bitmap.width == MAP_W && bitmap.height == MAP_H) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, MAP_W, MAP_H, true)
        }

        val palette = if (meta.sunTheme) PALETTE_SUN else PALETTE_DARK
        val lut = if (meta.sunTheme) lutSun else lutDark
        val pixels = IntArray(MAP_W * MAP_H)
        scaled.getPixels(pixels, 0, MAP_W, 0, 0, MAP_W, MAP_H)

        val imgPayload = ByteArray(IMG_SIZE)
        for (i in 0 until 16) {
            val c = palette[i]
            imgPayload[i * 4 + 0] = Color.blue(c).toByte()
            imgPayload[i * 4 + 1] = Color.green(c).toByte()
            imgPayload[i * 4 + 2] = Color.red(c).toByte()
            imgPayload[i * 4 + 3] = 0xFF.toByte()
        }

        var outIdx = PALETTE_SIZE
        var p = 0
        while (p < pixels.size) {
            val c1 = pixels[p]
            val k1 = ((c1 ushr 9) and 0x7C00) or ((c1 ushr 6) and 0x03E0) or ((c1 ushr 3) and 0x001F)
            val c2 = pixels[p + 1]
            val k2 = ((c2 ushr 9) and 0x7C00) or ((c2 ushr 6) and 0x03E0) or ((c2 ushr 3) and 0x001F)
            val hi = lut[k1].toInt() and 0x0F
            val lo = lut[k2].toInt() and 0x0F
            imgPayload[outIdx++] = ((hi shl 4) or lo).toByte()
            p += 2
        }

        val crc = CRC32().apply { update(imgPayload) }.value.toInt()
        var flags = 0
        if (meta.navActive) flags = flags or FLAG_NAV
        if (meta.gpsFix) flags = flags or FLAG_GPS
        if (meta.buzz) flags = flags or FLAG_BUZZ
        if (meta.keepOn) flags = flags or FLAG_KEEP_ON

        val out = ByteBuffer.allocate(TOTAL_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(MAGIC)
        out.putShort(VERSION)
        out.putShort(flags.toShort())
        out.putInt(meta.seq)
        out.putInt(crc)
        out.putShort(MAP_W.toShort())
        out.putShort(MAP_H.toShort())
        out.put(meta.turnCode.coerceIn(0, 8).toByte())
        out.put(meta.zoom.coerceIn(1, 20).toByte())
        out.putShort((meta.heading % 360).toShort())
        out.putShort(meta.speedKmh.coerceIn(0, 999).toShort())
        out.putShort(meta.etaMin.coerceIn(0, 9999).toShort())
        out.putInt(meta.distTurnM.coerceAtLeast(0))
        out.putInt(meta.distTotalM.coerceAtLeast(0))
        out.put(toAsciiFixed(meta.turnText, 44))
        out.put(toAsciiFixed(meta.infoText, 48))
        out.put(imgPayload)
        return out.array()
    }

    private fun nearestPaletteIndex(argb: Int, palette: IntArray): Int {
        val r = Color.red(argb)
        val g = Color.green(argb)
        val b = Color.blue(argb)
        var bestIdx = 0
        var bestDist = Int.MAX_VALUE
        for (i in 0 until 16) {
            val pc = palette[i]
            val dr = r - Color.red(pc)
            val dg = g - Color.green(pc)
            val db = b - Color.blue(pc)
            val d = dr * dr + dg * dg + db * db
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun toAsciiFixed(text: String, len: Int): ByteArray {
        val norm = Normalizer.normalize(text, Normalizer.Form.NFD)
        val clean = buildString {
            for (ch in norm) {
                if (ch.code in 32..126) append(ch)
            }
        }
        val bytes = ByteArray(len)
        val src = clean.toByteArray(Charsets.US_ASCII)
        val n = minOf(src.size, len - 1)
        System.arraycopy(src, 0, bytes, 0, n)
        return bytes
    }
}
