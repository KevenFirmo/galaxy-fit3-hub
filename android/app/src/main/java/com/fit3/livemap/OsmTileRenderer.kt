package com.fit3.livemap

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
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
    private val tokenProvider: () -> String = { MapSyncService.mapboxToken },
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
        streetName: String = "",
        overSpeed: Boolean = false,
        nonBlocking: Boolean = false,
        view25D: Boolean = false
    ): Bitmap {
        val use25D = view25D && (navActive || futureRoute.size >= 2)
        val bmp = Bitmap.createBitmap(F3mEncoder.MAP_W, F3mEncoder.MAP_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgCol = if (theme == MapTheme.SUN) Color.rgb(245, 245, 242) else Color.BLACK
        canvas.drawColor(bgCol)

        val n = 2.0.pow(zoom.toDouble())
        val xExact = lonToTileX(lon, n)
        val yExact = latToTileY(lat, n)

        val tileX = floor(xExact).toInt()
        val tileY = floor(yExact).toInt()
        val pxInTile = ((xExact - tileX) * 256.0).toFloat()
        val pyInTile = ((yExact - tileY) * 256.0).toFloat()

        val centerX = F3mEncoder.MAP_W / 2f
        var arrowX = centerX
        var arrowY = 270f
        val centerY = 270f

        val hideLabels = (zoom <= 15 || zoom >= 18 || theme == MapTheme.MINIMAL)
        val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)

        if (use25D) {
            // Render flat rotated map at proportional 256:402 aspect (320x480) to avoid any squashing
            val flatW = 320
            val flatH = 480
            val flatBmp = Bitmap.createBitmap(flatW, flatH, Bitmap.Config.ARGB_8888)
            val fc = Canvas(flatBmp)
            fc.drawColor(bgCol)

            val fcx = flatW / 2f
            val fcy = flatH * 0.67f
            fc.save()
            if (trackUp) fc.rotate(-headingDeg, fcx, fcy)

            var drawnCount = 0
            for (dx in -1..1) {
                for (dy in -1..1) {
                    val tile = fetchTile(zoom, tileX + dx, tileY + dy, theme, hideLabels, nonBlocking = nonBlocking)
                    if (tile != null) {
                        fc.drawBitmap(tile, fcx - pxInTile + dx * 256f, fcy - pyInTile + dy * 256f, tilePaint)
                        drawnCount++
                    }
                }
            }
            if (nonBlocking && drawnCount == 0) {
                val centerTile = fetchTile(zoom, tileX, tileY, theme, hideLabels, nonBlocking = false)
                if (centerTile != null) fc.drawBitmap(centerTile, fcx - pxInTile, fcy - pyInTile, tilePaint)
            }
            if (futureRoute.size >= 2) {
                val remaining = trimRouteAhead(futureRoute, lat, lon)
                if (remaining.size >= 2) {
                    drawPolyline(fc, remaining, n, xExact, yExact, fcx, fcy, theme, isPrimary = true)
                }
            }
            if (destination != null) {
                val dx = fcx + ((lonToTileX(destination.lon, n) - xExact) * 256.0).toFloat()
                val dy = fcy + ((latToTileY(destination.lat, n) - yExact) * 256.0).toFloat()
                val pinFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 72, 72) }
                val pinStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2.5f
                }
                fc.drawCircle(dx, dy, 8f, pinFill)
                fc.drawCircle(dx, dy, 8f, pinStroke)
            }
            fc.restore()

            // Proportional 2.5D trapezoid (preserves true 1:1 street aspect ratio without squashing!)
            val m = Matrix()
            val src = floatArrayOf(
                0f, 48f,                   // top-left (slightly wider horizon)
                flatW.toFloat(), 48f,      // top-right
                flatW - 34f, flatH.toFloat(), // bottom-right
                34f, flatH.toFloat()       // bottom-left
            )
            val dst = floatArrayOf(
                0f, 0f,
                F3mEncoder.MAP_W.toFloat(), 0f,
                F3mEncoder.MAP_W.toFloat(), F3mEncoder.MAP_H.toFloat(),
                0f, F3mEncoder.MAP_H.toFloat()
            )
            m.setPolyToPoly(src, 0, dst, 0, 4)
            canvas.drawBitmap(flatBmp, m, tilePaint)
            flatBmp.recycle()

            // Map exact user position through the 2.5D matrix so arrow stays glued to the road/route
            val mappedUser = floatArrayOf(fcx, fcy)
            m.mapPoints(mappedUser)
            arrowX = mappedUser[0]
            arrowY = mappedUser[1]
        } else {
            // Native 1:1 pixel scale for maximum razor sharpness on the 256x402 Fit3 AMOLED
            canvas.save()
            if (trackUp) {
                canvas.rotate(-headingDeg, centerX, centerY)
            }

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
            if (nonBlocking && drawnCount == 0) {
                val centerTile = fetchTile(zoom, tileX, tileY, theme, hideLabels, nonBlocking = false)
                if (centerTile != null) {
                    canvas.drawBitmap(centerTile, centerX - pxInTile, centerY - pyInTile, tilePaint)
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

        // Note: only draw real street-snapped OSRM routes (never a fake geometric L-line over buildings)

        // Top & bottom AMOLED vignette gradients (matches 256x402 Apple/Fit3 reference)
        if (theme != MapTheme.SUN) {
            val topGrad = Paint().apply {
                shader = LinearGradient(
                    0f, 0f, 0f, 100f,
                    Color.argb(218, 0, 0, 0), Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, F3mEncoder.MAP_W.toFloat(), 100f, topGrad)

            val botGrad = Paint().apply {
                shader = LinearGradient(
                    0f, 402f, 0f, 290f,
                    Color.argb(230, 0, 0, 0), Color.TRANSPARENT, Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 290f, F3mEncoder.MAP_W.toFloat(), 402f, botGrad)
        }

        // Green position arrow with subtle halo glued to exact road/route position
        drawUserArrow(canvas, arrowX, arrowY, if (trackUp) 0f else headingDeg, tilted25D = use25D)

        // Top centered speed pill (x=78, y=16, w=100, h=38, rx=19)
        drawTopSpeedPill(canvas, speedKmh, overSpeed)

        // Top-right North compass (cx=226, cy=44, r=14)
        drawNorthCompass(canvas, 226f, 44f, if (trackUp) -headingDeg else 0f, theme)

        // Bottom turn-by-turn card (x=14, y=312, w=228, h=78, rx=26)
        if (navActive || streetName.isNotBlank()) {
            drawBottomTurnCard(canvas, turnCode, distTurnM, streetName)
        }

        return bmp
    }

    private fun trimRouteAhead(pts: List<GeoPoint>, lat: Double, lon: Double): List<GeoPoint> {
        if (pts.size < 2) return pts
        // Project user position onto the nearest route SEGMENT (not vertex) so the line
        // stays 100% glued to the real road and never cuts diagonally across buildings!
        var bestSeg = 0
        var bestT = 0.0
        var bestDist2 = Double.MAX_VALUE
        for (i in 0 until pts.lastIndex) {
            val ax = pts[i].lon
            val ay = pts[i].lat
            val bx = pts[i + 1].lon
            val by = pts[i + 1].lat
            val abx = bx - ax
            val aby = by - ay
            val ab2 = abx * abx + aby * aby
            val t = if (ab2 > 1e-14) {
                (((lon - ax) * abx + (lat - ay) * aby) / ab2).coerceIn(0.0, 1.0)
            } else 0.0
            val px = ax + t * abx
            val py = ay + t * aby
            val dx = lon - px
            val dy = lat - py
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist2) {
                bestDist2 = d2
                bestSeg = i
                bestT = t
            }
        }
        val a = pts[bestSeg]
        val b = pts[bestSeg + 1]
        val snap = GeoPoint(a.lat + bestT * (b.lat - a.lat), a.lon + bestT * (b.lon - a.lon))
        val out = ArrayList<GeoPoint>(pts.size - bestSeg)
        out.add(snap)
        for (i in (bestSeg + 1) until pts.size) {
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
        // Bright cyan route (#32D2FF) at native 1:1 scale (13px dark casing + 8px cyan core)
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = if (isPrimary) 13.0f else 4.0f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(50, 210, 255)
            style = Paint.Style.STROKE
            strokeWidth = if (isPrimary) 8.0f else 2.2f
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
            color = if (theme == MapTheme.SUN) Color.rgb(18, 52, 110) else Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 16f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (theme == MapTheme.SUN) Color.rgb(10, 132, 255) else Color.rgb(50, 210, 255)
            style = Paint.Style.STROKE
            strokeWidth = 9f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(path, glow)
        canvas.drawPath(path, core)
    }

    private fun drawNorthCompass(canvas: Canvas, cx: Float, cy: Float, northAngleDeg: Float, theme: MapTheme) {
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 28, 28, 30)
        }
        canvas.drawCircle(cx, cy, 14f, bg)

        // Red north dot orbiting the rim (cx=226, cy=32 -> r=12)
        val rad = Math.toRadians((northAngleDeg - 90f).toDouble())
        val nx = cx + (12f * cos(rad)).toFloat()
        val ny = cy + (12f * sin(rad)).toFloat()
        canvas.drawCircle(nx, ny, 2.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 69, 58) })

        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("N", cx, cy + 5.5f, txt)
    }

    private fun drawTopSpeedPill(canvas: Canvas, speedKmh: Int, overSpeed: Boolean) {
        val pillRect = RectF(78f, 16f, 178f, 54f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (overSpeed) Color.argb(242, 255, 69, 58) else Color.argb(235, 28, 28, 30)
        }
        canvas.drawRoundRect(pillRect, 19f, 19f, bg)

        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 25f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.RIGHT
        }
        val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (overSpeed) Color.argb(220, 255, 255, 255) else Color.rgb(152, 152, 159)
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        canvas.drawText(speedKmh.toString(), 117f, 43f, numPaint)
        canvas.drawText("km/h", 121f, 43f, unitPaint)
    }

    private fun drawBottomTurnCard(canvas: Canvas, turnCode: Int, distTurnM: Int, streetName: String) {
        val cardRect = RectF(14f, 312f, 242f, 390f)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(245, 28, 28, 30)
        }
        canvas.drawRoundRect(cardRect, 26f, 26f, bg)

        // Blue maneuver circle (cx=53, cy=351, r=25)
        val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(10, 132, 255)
        }
        canvas.drawCircle(53f, 351f, 25f, circlePaint)

        // White rounded-cap turn icon inside circle (origin 33, 331 -> 40x40 box)
        val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4.8f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        canvas.save()
        canvas.translate(33f, 331f)
        val p = Path()
        when (turnCode) {
            2 -> { // Left turn
                p.moveTo(27f, 31f); p.lineTo(27f, 21f); p.quadTo(27f, 14f, 20f, 14f); p.lineTo(10f, 14f)
                p.moveTo(15f, 7f); p.lineTo(8f, 14f); p.lineTo(15f, 21f)
            }
            3 -> { // Right turn (matches reference SVG)
                p.moveTo(13f, 31f); p.lineTo(13f, 21f); p.quadTo(13f, 14f, 20f, 14f); p.lineTo(30f, 14f)
                p.moveTo(25f, 7f); p.lineTo(32f, 14f); p.lineTo(25f, 21f)
            }
            4 -> { // Slight left
                p.moveTo(24f, 31f); p.lineTo(24f, 21f); p.lineTo(13f, 10f)
                p.moveTo(13f, 18f); p.lineTo(13f, 10f); p.lineTo(21f, 10f)
            }
            5 -> { // Slight right
                p.moveTo(16f, 31f); p.lineTo(16f, 21f); p.lineTo(27f, 10f)
                p.moveTo(19f, 10f); p.lineTo(27f, 10f); p.lineTo(27f, 18f)
            }
            6 -> { // U-turn
                p.moveTo(27f, 31f); p.lineTo(27f, 15f); p.quadTo(27f, 9f, 20f, 9f); p.quadTo(13f, 9f, 13f, 15f); p.lineTo(13f, 25f)
                p.moveTo(8f, 20f); p.lineTo(13f, 26f); p.lineTo(18f, 20f)
            }
            else -> { // Straight / Default
                p.moveTo(20f, 31f); p.lineTo(20f, 9f)
                p.moveTo(13f, 16f); p.lineTo(20f, 9f); p.lineTo(27f, 16f)
            }
        }
        canvas.drawPath(p, iconPaint)
        canvas.restore()

        val distStr = when {
            distTurnM <= 0 -> "Siga"
            distTurnM < 25 -> "Agora"
            distTurnM >= 1000 -> String.format("%.1f km", distTurnM / 1000f)
            else -> "$distTurnM m"
        }
        val distPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = -0.03f
        }
        canvas.drawText(distStr, 90f, 349f, distPaint)

        val streetPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(152, 152, 159)
            textSize = 16.5f
            typeface = Typeface.DEFAULT
        }
        val label = streetName.ifBlank { "Navegando" }
        val ellipsized = TextUtils.ellipsize(label, streetPaint, 142f, TextUtils.TruncateAt.END).toString()
        canvas.drawText(ellipsized, 90f, 374f, streetPaint)
    }

    private fun lonToTileX(lon: Double, n: Double): Double = (lon + 180.0) / 360.0 * n

    private fun latToTileY(lat: Double, n: Double): Double {
        val latRad = lat * PI / 180.0
        return (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
    }

    private fun drawUserArrow(canvas: Canvas, cx: Float, cy: Float, headingDeg: Float, tilted25D: Boolean = false) {
        canvas.save()
        // Soft green pulse halo (#30d158) matching Fit3 reference SVG
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(68, 48, 209, 88) }
        canvas.drawCircle(cx, cy, 22f, halo)
        if (tilted25D) {
            canvas.scale(1.04f, 0.84f, cx, cy)
        }
        canvas.rotate(headingDeg, cx, cy)
        val path = Path().apply {
            moveTo(cx, cy - 18f)
            lineTo(cx + 13f, cy + 15f)
            lineTo(cx, cy + 7f)
            lineTo(cx - 13f, cy + 15f)
            close()
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(48, 209, 88)
            style = Paint.Style.FILL
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 3f
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(path, fill)
        canvas.drawPath(path, stroke)
        canvas.restore()
    }

    private fun mapboxStyleFor(theme: MapTheme): String = when (theme) {
        MapTheme.SUN -> "mapbox/streets-v12"
        MapTheme.MINIMAL -> "mapbox/dark-v11"
        MapTheme.DARK -> "mapbox/dark-v11"
    }

    private fun fetchTile(z: Int, x: Int, y: Int, theme: MapTheme, hideLabels: Boolean, nonBlocking: Boolean = false): Bitmap? {
        val maxTile = 1 shl z
        if (y < 0 || y >= maxTile) return null
        val wrappedX = ((x % maxTile) + maxTile) % maxTile
        val mbToken = tokenProvider().trim()
        val useMb = mbToken.startsWith("pk.")
        val prefix = if (useMb) "mb2/${theme.id}" else "esri2/${theme.id}/${if (hideLabels) "nl" else "lb"}"
        val key = "$prefix/$z/$wrappedX/$y"
        cache.get(key)?.let { return it }

        val rawFile = diskCacheDir?.let {
            val tag = if (useMb) "mb2_${theme.id}" else "esri2"
            File(it, "${tag}_${z}_${wrappedX}_${y}.png")
        }
        var raw: Bitmap? = if (rawFile != null && rawFile.exists()) {
            BitmapFactory.decodeFile(rawFile.absolutePath)
        } else {
            null
        }

        if (raw == null) {
            if (nonBlocking) {
                prefetchTileAsync(z, wrappedX, y, theme, hideLabels)
                return null
            }
            raw = downloadTile(z, wrappedX, y, theme, mbToken, rawFile)
        }

        val src = raw ?: return null
        // Mapbox navigation-night/day tiles already have gorgeous native styling!
        val styled = if (useMb) {
            if (src.width == 256 && src.height == 256) src else Bitmap.createScaledBitmap(src, 256, 256, true)
        } else {
            stylizeEsriTile(src, theme, hideLabels)
        }
        if (styled !== src) src.recycle()
        cache.put(key, styled)
        return styled
    }

    private fun prefetchTileAsync(z: Int, x: Int, y: Int, theme: MapTheme, hideLabels: Boolean) {
        val maxTile = 1 shl z
        if (y < 0 || y >= maxTile) return
        val wrappedX = ((x % maxTile) + maxTile) % maxTile
        val mbToken = tokenProvider().trim()
        val useMb = mbToken.startsWith("pk.")
        val prefix = if (useMb) "mb2/${theme.id}" else "esri2/${theme.id}/${if (hideLabels) "nl" else "lb"}"
        val key = "$prefix/$z/$wrappedX/$y"
        if (cache.get(key) != null) return
        if (!inFlight.add(key)) return

        fetchExecutor.execute {
            try {
                val rawFile = diskCacheDir?.let {
                    val tag = if (useMb) "mb2_${theme.id}" else "esri2"
                    File(it, "${tag}_${z}_${wrappedX}_${y}.png")
                }
                val raw = if (rawFile != null && rawFile.exists()) {
                    BitmapFactory.decodeFile(rawFile.absolutePath)
                } else {
                    downloadTile(z, wrappedX, y, theme, mbToken, rawFile)
                }
                if (raw != null) {
                    val styled = if (useMb) {
                        if (raw.width == 256 && raw.height == 256) raw else Bitmap.createScaledBitmap(raw, 256, 256, true)
                    } else {
                        stylizeEsriTile(raw, theme, hideLabels)
                    }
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

    private fun downloadTile(z: Int, wrappedX: Int, y: Int, theme: MapTheme, mbToken: String, rawFile: File?): Bitmap? {
        val urls = buildList {
            if (mbToken.startsWith("pk.")) {
                val style = mapboxStyleFor(theme)
                add("https://api.mapbox.com/styles/v1/$style/tiles/256/$z/$wrappedX/$y?access_token=$mbToken")
            }
            add("https://services.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/$z/$y/$wrappedX")
            add("https://tile.openstreetmap.org/$z/$wrappedX/$y.png")
        }
        for (u in urls) {
            try {
                val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500
                    readTimeout = 4500
                    setRequestProperty("User-Agent", "Fit3LiveMap/2.0 (Android; GalaxyFit3)")
                    setRequestProperty("Accept", "image/*")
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

    /** Smoothly styles Esri World Street Map without hard-threshold speckles or jagged edges. */
    private fun stylizeEsriTile(src: Bitmap, theme: MapTheme, hideLabels: Boolean): Bitmap {
        val w = src.width
        val h = src.height

        // Daylight (Sol Forte): preserve Esri's original crisp Apple/Google-like colors with gentle contrast
        if (theme == MapTheme.SUN) {
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val contrast = 1.12f
            val offset = (-0.5f * contrast + 0.5f) * 255f
            val cm = ColorMatrix(
                floatArrayOf(
                    contrast, 0f, 0f, 0f, offset,
                    0f, contrast, 0f, 0f, offset,
                    0f, 0f, contrast, 0f, offset,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            val p = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(cm) }
            c.drawBitmap(src, 0f, 0f, p)
            return out
        }

        // AMOLED Dark & Minimal: smooth continuous dark-mode transform (zero orange speckles, zero jagged lines)
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val isMin = theme == MapTheme.MINIMAL

        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val lum = (r * 3 + g * 6 + b) / 10
            val maxC = maxOf(r, maxOf(g, b))
            val minC = minOf(r, minOf(g, b))
            val sat = maxC - minC

            px[i] = when {
                b > r + 14 && b > g + 4 -> Color.rgb(18, 56, 94)             // water
                g > r + 6 && g > b + 12 && lum > 150 -> Color.rgb(24, 62, 44) // parks
                sat < 16 && lum > 224 -> {                                    // smooth white roads -> silver-slate
                    val t = (lum - 224) / 31f
                    val v = (76 + t * 92).toInt().coerceIn(76, 172)
                    Color.rgb((v - 6).coerceAtLeast(0), v, (v + 12).coerceAtMost(255))
                }
                lum < 150 -> {                                                // road borders & labels
                    if (hideLabels && lum < 95) {
                        Color.rgb(34, 42, 54)
                    } else {
                        val t = (150 - lum) / 150f
                        val v = (84 + t * 116).toInt().coerceIn(84, 200)
                        Color.rgb(v, (v + 5).coerceAtMost(255), (v + 12).coerceAtMost(255))
                    }
                }
                else -> {                                                     // warm land & buildings -> deep AMOLED
                    if (isMin) {
                        Color.rgb(18, 22, 28)
                    } else {
                        val v = (18 + ((245 - lum.coerceAtMost(245)) / 95f) * 18).toInt().coerceIn(18, 36)
                        Color.rgb(v, v + 4, v + 10)
                    }
                }
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}
