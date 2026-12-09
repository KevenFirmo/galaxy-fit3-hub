package com.fit3.livemap

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * Downloads and caches free OpenStreetMap tiles in RAM + disk (offline/tunnel support),
 * renders 3 high-contrast themes (AMOLED Dark, Bright Sun, Minimal), draws the full blue
 * OSRM future route + red destination pin + rotating North (N) compass + speed badge.
 */
class OsmTileRenderer(
    private val diskCacheDir: File? = null,
    private val onTileLoaded: (() -> Unit)? = null
) {

    enum class MapTheme(val id: String, val label: String) {
        DARK("dark", "AMOLED"),
        SUN("sun", "Sol Forte"),
        MINIMAL("minimal", "Minimal");

        companion object {
            fun fromId(id: String?): MapTheme = values().firstOrNull { it.id == id } ?: DARK
        }
    }

    private val cache = LruCache<String, Bitmap>(160)
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val fetchExecutor = Executors.newFixedThreadPool(4)

    data class GeoPoint(val lat: Double, val lon: Double)

    fun render(
        lat: Double,
        lon: Double,
        zoom: Int,
        headingDeg: Float,
        trackUp: Boolean = true,
        theme: MapTheme = MapTheme.DARK,
        speedKmh: Int = 0,
        trail: List<GeoPoint> = emptyList(),
        futureRoute: List<GeoPoint> = emptyList(),
        destination: GeoPoint? = null,
        navActive: Boolean = false,
        turnCode: Int = 0,
        distTurnM: Int = 0,
        overSpeed: Boolean = false,
        nonBlocking: Boolean = false
    ): Bitmap {
        val bmp = Bitmap.createBitmap(F3mEncoder.MAP_W, F3mEncoder.MAP_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(if (theme == MapTheme.SUN) Color.rgb(245, 245, 242) else Color.rgb(18, 22, 28))

        val n = 2.0.pow(zoom.toDouble())
        val xExact = lonToTileX(lon, n)
        val yExact = latToTileY(lat, n)

        val tileX = floor(xExact).toInt()
        val tileY = floor(yExact).toInt()
        val pxInTile = ((xExact - tileX) * 256.0).toFloat()
        val pyInTile = ((yExact - tileY) * 256.0).toFloat()

        val centerX = F3mEncoder.MAP_W / 2f
        val centerY = F3mEncoder.MAP_H / 2f

        canvas.save()
        canvas.scale(1.35f, 1.35f, centerX, centerY)
        if (trackUp) {
            canvas.rotate(-headingDeg, centerX, centerY)
        }

        val hideLabels = (zoom <= 15 || zoom >= 18 || theme == MapTheme.MINIMAL)
        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        var drawnCount = 0
        for (dx in -1..1) {
            for (dy in -1..1) {
                val tile = fetchTile(zoom, tileX + dx, tileY + dy, theme, hideLabels, nonBlocking = nonBlocking)
                if (tile != null) {
                    canvas.drawBitmap(tile, centerX - pxInTile + dx * 256f, centerY - pyInTile + dy * 256f, tilePaint)
                    drawnCount++
                }
            }
        }
        // If cache was completely cold on first frame, wait for center tile synchronously once
        if (nonBlocking && drawnCount == 0) {
            val centerTile = fetchTile(zoom, tileX, tileY, theme, hideLabels, nonBlocking = false)
            if (centerTile != null) {
                canvas.drawBitmap(centerTile, centerX - pxInTile, centerY - pyInTile, tilePaint)
            }
        }
        // Pre-fetch surrounding ring in background so walking/driving never hits a blank tile
        if (nonBlocking) {
            for (dx in -2..2) {
                for (dy in -2..2) {
                    if (kotlin.math.abs(dx) == 2 || kotlin.math.abs(dy) == 2) {
                        prefetchTileAsync(zoom, tileX + dx, tileY + dy, theme, hideLabels)
                    }
                }
            }
        }

        // Draw past GPS breadcrumb trail only as a subtle thin line when no route is active
        if (trail.size >= 2 && futureRoute.isEmpty() && !navActive) {
            drawPolyline(canvas, trail, n, xExact, yExact, centerX, centerY, theme, isPrimary = false)
        }

        // Draw remaining future OSRM route ahead (trimmed to user's current position)
        if (futureRoute.size >= 2) {
            val remaining = trimRouteAhead(futureRoute, lat, lon)
            if (remaining.size >= 2) {
                drawPolyline(canvas, remaining, n, xExact, yExact, centerX, centerY, theme, isPrimary = true)
            }
        }

        // Draw red destination pin
        if (destination != null) {
            val dx = centerX + ((lonToTileX(destination.lon, n) - xExact) * 256.0).toFloat()
            val dy = centerY + ((latToTileY(destination.lat, n) - yExact) * 256.0).toFloat()
            val pinFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 72, 72) }
            val pinStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
            }
            canvas.drawCircle(dx, dy, 8f, pinFill)
            canvas.drawCircle(dx, dy, 8f, pinStroke)
        }

        canvas.restore()

        // If navigation is active but no full OSRM route is loaded yet, draw a crisp blue
        // forward guidance route line matching the upcoming turn direction & distance!
        if (navActive && futureRoute.size < 2) {
            drawNavGuidanceBlueLine(canvas, centerX, centerY, turnCode, distTurnM, theme)
        }

        // Crisp user heading arrow
        drawUserArrow(canvas, centerX, centerY, if (trackUp) 0f else headingDeg)

        // Rotating North (N) compass pill in top-right corner
        drawNorthCompass(canvas, F3mEncoder.MAP_W - 24f, 24f, if (trackUp) -headingDeg else 0f, theme)

        // Round speed badge in bottom-left corner when moving (turns bright red on overspeed!)
        if (speedKmh > 0) {
            drawSpeedBadge(canvas, 26f, F3mEncoder.MAP_H - 26f, speedKmh, theme, overSpeed)
        }

        return bmp
    }

    private fun trimRouteAhead(pts: List<GeoPoint>, lat: Double, lon: Double): List<GeoPoint> {
        if (pts.size < 2) return pts
        var bestIdx = 0
        var bestDist2 = Double.MAX_VALUE
        for (i in pts.indices) {
            val dLat = pts[i].lat - lat
            val dLon = pts[i].lon - lon
            val d2 = dLat * dLat + dLon * dLon
            if (d2 < bestDist2) {
                bestDist2 = d2
                bestIdx = i
            }
        }
        val out = ArrayList<GeoPoint>(pts.size - bestIdx + 1)
        out.add(GeoPoint(lat, lon))
        val startIdx = (bestIdx + 1).coerceAtMost(pts.lastIndex)
        for (i in startIdx until pts.size) {
            out.add(pts[i])
        }
        return out
    }

    private fun drawPolyline(
        canvas: Canvas,
        pts: List<GeoPoint>,
        n: Double,
        xExact: Double,
        yExact: Double,
        cx: Float,
        cy: Float,
        theme: MapTheme,
        isPrimary: Boolean
    ) {
        val path = Path()
        var lastSx = Float.NaN
        var lastSy = Float.NaN
        pts.forEachIndexed { idx, pt ->
            val sx = cx + ((lonToTileX(pt.lon, n) - xExact) * 256.0).toFloat()
            val sy = cy + ((latToTileY(pt.lat, n) - yExact) * 256.0).toFloat()
            if (idx == 0) {
                path.moveTo(sx, sy)
                lastSx = sx; lastSy = sy
            } else {
                // Skip micro-segments (< 2px) so lines stay smooth and never clump
                val dx = sx - lastSx
                val dy = sy - lastSy
                if (dx * dx + dy * dy >= 4f || idx == pts.lastIndex) {
                    path.lineTo(sx, sy)
                    lastSx = sx; lastSy = sy
                }
            }
        }
        // Note: canvas is already scaled 1.35x, so keep strokes crisp & proportional to street width
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (theme == MapTheme.SUN) Color.rgb(90, 165, 255) else Color.rgb(105, 190, 255)
            style = Paint.Style.STROKE
            strokeWidth = if (isPrimary) 5.5f else 2.6f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (theme == MapTheme.SUN) Color.rgb(20, 96, 240) else Color.rgb(45, 130, 255)
            style = Paint.Style.STROKE
            strokeWidth = if (isPrimary) 3.4f else 1.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(path, glow)
        canvas.drawPath(path, core)
    }

    private fun drawNavGuidanceBlueLine(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        turnCode: Int,
        distTurnM: Int,
        theme: MapTheme
    ) {
        val turnDistPx = when {
            distTurnM <= 0 -> 72f
            distTurnM < 60 -> 42f
            distTurnM < 180 -> 64f
            else -> 88f
        }
        val turnY = (cy - turnDistPx).coerceAtLeast(38f)
        val r = 18f
        val path = Path().apply {
            // Start cleanly from user arrow forward (no thick bar behind user)
            moveTo(cx, cy - 10f)
            when (turnCode) {
                2 -> { // Smooth Left turn
                    lineTo(cx, turnY + r)
                    quadTo(cx, turnY, cx - r, turnY)
                    lineTo(28f, turnY)
                }
                3 -> { // Smooth Right turn
                    lineTo(cx, turnY + r)
                    quadTo(cx, turnY, cx + r, turnY)
                    lineTo(F3mEncoder.MAP_W - 28f, turnY)
                }
                4 -> { // Slight left
                    lineTo(cx, turnY + 14f)
                    quadTo(cx, turnY, cx - 14f, turnY - 14f)
                    lineTo(cx - 56f, (turnY - 52f).coerceAtLeast(18f))
                }
                5 -> { // Slight right
                    lineTo(cx, turnY + 14f)
                    quadTo(cx, turnY, cx + 14f, turnY - 14f)
                    lineTo(cx + 56f, (turnY - 52f).coerceAtLeast(18f))
                }
                6 -> { // Smooth U-turn
                    lineTo(cx, turnY + r)
                    quadTo(cx, turnY, cx - r, turnY)
                    quadTo(cx - 2 * r, turnY, cx - 2 * r, turnY + r)
                    lineTo(cx - 2 * r, cy + 20f)
                }
                8 -> { // Roundabout
                    lineTo(cx, turnY + 12f)
                    quadTo(cx + 22f, turnY, cx + 18f, turnY - 16f)
                    quadTo(cx + 8f, turnY - 28f, cx, (turnY - 44f).coerceAtLeast(18f))
                }
                else -> lineTo(cx, 22f) // Straight / Arrive
            }
        }
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (theme == MapTheme.SUN) Color.rgb(90, 165, 255) else Color.rgb(105, 190, 255)
            style = Paint.Style.STROKE
            strokeWidth = 7.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (theme == MapTheme.SUN) Color.rgb(20, 96, 240) else Color.rgb(45, 130, 255)
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(path, glow)
        canvas.drawPath(path, core)
    }

    private fun drawNorthCompass(canvas: Canvas, cx: Float, cy: Float, northAngleDeg: Float, theme: MapTheme) {
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (theme == MapTheme.SUN) Color.rgb(32, 38, 48) else Color.rgb(34, 42, 54)
        }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        canvas.drawCircle(cx, cy, 15f, bg)
        canvas.drawCircle(cx, cy, 15f, border)

        // Red north dot orbiting the rim
        val rad = Math.toRadians((northAngleDeg - 90f).toDouble())
        val nx = cx + (12f * cos(rad)).toFloat()
        val ny = cy + (12f * sin(rad)).toFloat()
        canvas.drawCircle(nx, ny, 3.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 72, 72) })

        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("N", cx, cy + 5f, txt)
    }

    private fun drawSpeedBadge(canvas: Canvas, cx: Float, cy: Float, speedKmh: Int, theme: MapTheme, overSpeed: Boolean) {
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when {
                overSpeed -> Color.rgb(225, 40, 40)
                theme == MapTheme.SUN -> Color.rgb(32, 38, 48)
                else -> Color.rgb(34, 42, 54)
            }
        }
        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (overSpeed) Color.WHITE else Color.rgb(0, 224, 130)
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        canvas.drawCircle(cx, cy, 19f, bg)
        canvas.drawCircle(cx, cy, 19f, border)

        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(speedKmh.toString(), cx, cy + 6f, txt)
    }

    private fun lonToTileX(lon: Double, n: Double): Double = (lon + 180.0) / 360.0 * n

    private fun latToTileY(lat: Double, n: Double): Double {
        val latRad = lat * PI / 180.0
        return (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
    }

    private fun drawUserArrow(canvas: Canvas, cx: Float, cy: Float, headingDeg: Float) {
        canvas.save()
        canvas.rotate(headingDeg, cx, cy)
        val path = Path().apply {
            moveTo(cx, cy - 23f)
            lineTo(cx + 17f, cy + 17f)
            lineTo(cx, cy + 9f)
            lineTo(cx - 17f, cy + 17f)
            close()
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 224, 130)
            style = Paint.Style.FILL
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3.2f
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
        canvas.restore()
    }

    private fun fetchTile(z: Int, x: Int, y: Int, theme: MapTheme, hideLabels: Boolean, nonBlocking: Boolean = false): Bitmap? {
        val maxTile = 1 shl z
        if (y < 0 || y >= maxTile) return null
        val wrappedX = ((x % maxTile) + maxTile) % maxTile
        val key = "${theme.id}/${if (hideLabels) "nl" else "lb"}/$z/$wrappedX/$y"
        cache.get(key)?.let { return it }

        // 1. Try disk cache for raw OSM tile (fast offline / tunnel support)
        val rawFile = diskCacheDir?.let { File(it, "osm_${z}_${wrappedX}_${y}.png") }
        var raw: Bitmap? = if (rawFile != null && rawFile.exists()) {
            BitmapFactory.decodeFile(rawFile.absolutePath)
        } else {
            null
        }

        // 2. Download from OpenStreetMap if not cached on disk
        if (raw == null) {
            if (nonBlocking) {
                prefetchTileAsync(z, wrappedX, y, theme, hideLabels)
                return null
            }
            raw = downloadTile(z, wrappedX, y, rawFile)
        }

        val src = raw ?: return null
        val styled = stylizeTile(src, theme, hideLabels)
        if (styled !== src) src.recycle()
        cache.put(key, styled)
        return styled
    }

    private fun prefetchTileAsync(z: Int, x: Int, y: Int, theme: MapTheme, hideLabels: Boolean) {
        val maxTile = 1 shl z
        if (y < 0 || y >= maxTile) return
        val wrappedX = ((x % maxTile) + maxTile) % maxTile
        val key = "${theme.id}/${if (hideLabels) "nl" else "lb"}/$z/$wrappedX/$y"
        if (cache.get(key) != null) return
        if (!inFlight.add(key)) return

        fetchExecutor.execute {
            try {
                val rawFile = diskCacheDir?.let { File(it, "osm_${z}_${wrappedX}_${y}.png") }
                val raw = if (rawFile != null && rawFile.exists()) {
                    BitmapFactory.decodeFile(rawFile.absolutePath)
                } else {
                    downloadTile(z, wrappedX, y, rawFile)
                }
                if (raw != null) {
                    val styled = stylizeTile(raw, theme, hideLabels)
                    if (styled !== raw) raw.recycle()
                    cache.put(key, styled)
                    onTileLoaded?.invoke()
                }
            } catch (_: Throwable) {
            } finally {
                inFlight.remove(key)
            }
        }
    }

    private fun downloadTile(z: Int, wrappedX: Int, y: Int, rawFile: File?): Bitmap? {
        val urls = listOf(
            "https://tile.openstreetmap.org/$z/$wrappedX/$y.png",
            "https://a.tile.openstreetmap.fr/osmfr/$z/$wrappedX/$y.png"
        )
        for (u in urls) {
            try {
                val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500
                    readTimeout = 4500
                    setRequestProperty("User-Agent", "Fit3LiveMap/1.0 (Android; GalaxyFit3)")
                    setRequestProperty("Accept", "image/png")
                }
                if (conn.responseCode == 200) {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (decoded != null) {
                        if (rawFile != null) {
                            try {
                                rawFile.parentFile?.mkdirs()
                                FileOutputStream(rawFile).use { it.write(bytes) }
                            } catch (_: Exception) {
                            }
                        }
                        return decoded
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun stylizeTile(src: Bitmap, theme: MapTheme, hideLabels: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        val isSun = theme == MapTheme.SUN
        val isMin = theme == MapTheme.MINIMAL

        val cLand = if (isSun) Color.rgb(245, 245, 242) else Color.rgb(18, 22, 28)
        val cBuilding = if (isSun) Color.rgb(218, 220, 224) else if (isMin || hideLabels) cLand else Color.rgb(34, 42, 54)
        val cPark = if (isSun) Color.rgb(178, 226, 184) else Color.rgb(24, 62, 44)
        val cWater = if (isSun) Color.rgb(142, 198, 245) else Color.rgb(18, 56, 94)
        val cRoadMinor = if (isSun) Color.rgb(130, 138, 150) else Color.rgb(104, 116, 134)
        val cRoadPrimary = if (isSun) Color.rgb(32, 38, 48) else Color.rgb(164, 174, 190)
        val cHighway = if (isSun) Color.rgb(220, 128, 0) else Color.rgb(235, 185, 65)
        // Suppress noisy street/POI text labels at very far (<=15) or very close (>=18) zoom
        val cLabel = when {
            hideLabels && isSun -> cBuilding
            hideLabels -> Color.rgb(52, 60, 72)
            isSun -> Color.rgb(18, 22, 28)
            else -> Color.rgb(200, 210, 222)
        }

        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val lum = (r * 3 + g * 6 + b) / 10

            px[i] = when {
                r >= 249 && g >= 249 && b >= 249 -> cRoadPrimary
                b > r + 18 && b > g + 5 -> cWater
                r > b + 28 && r > 180 -> cHighway
                g > r + 10 && g > b + 10 && lum > 140 -> cPark
                lum < 125 -> cLabel
                lum < 185 -> cRoadMinor
                lum < 228 -> cBuilding
                else -> cLand
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}
