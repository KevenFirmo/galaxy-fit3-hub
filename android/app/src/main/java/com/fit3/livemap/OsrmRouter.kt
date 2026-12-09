package com.fit3.livemap

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Resolves a shared Google Maps link / address into (lat, lon) and fetches the full
 * driving/cycling route polyline from public OSRM so the watch displays the blue route ahead.
 */
object OsrmRouter {

    data class RouteResult(
        val destLat: Double,
        val destLon: Double,
        val destName: String,
        val points: List<OsmTileRenderer.GeoPoint>
    )

    fun resolveAndRoute(
        fromLat: Double,
        fromLon: Double,
        sharedText: String
    ): RouteResult? {
        val (lat, lon, label) = parseDestination(sharedText, fromLat, fromLon) ?: return null
        val pts = fetchOsrmPolyline(fromLat, fromLon, lat, lon)
        return RouteResult(lat, lon, label, pts)
    }

    /**
     * Auto-routes to a street name mentioned in a Google Maps notification near the user's GPS.
     */
    fun routeToNearbyStreet(
        fromLat: Double,
        fromLon: Double,
        streetRaw: String
    ): RouteResult? {
        val clean = streetRaw
            .replace(Regex("""(?i)\b(vire|mantenha-se|siga|continue|pegue|entre|na|no|para|em frente|a esquerda|à esquerda|a direita|à direita|levemente|retorno|rotatoria|rotatória|turn left|turn right|onto|toward|head)\b"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (clean.length < 3) return null
        val hit = geocodeNominatim(clean, fromLat, fromLon) ?: return null
        val pts = fetchOsrmPolyline(fromLat, fromLon, hit.first, hit.second)
        if (pts.size < 2) return null
        return RouteResult(hit.first, hit.second, hit.third, pts)
    }

    private fun parseDestination(raw: String, nearLat: Double, nearLon: Double): Triple<Double, Double, String>? {
        val text = raw.trim()
        extractCoords(text)?.let { (la, lo) -> return Triple(la, lo, "Destino") }

        val urlMatch = Regex("""https?://\S+""").find(text)?.value
        if (urlMatch != null) {
            val expanded = followRedirect(urlMatch)
            extractCoords(expanded)?.let { (la, lo) -> return Triple(la, lo, "Destino") }
        }

        val cleanQuery = text.replace(Regex("""https?://\S+"""), "").trim()
        if (cleanQuery.length >= 3) {
            return geocodeNominatim(cleanQuery, nearLat, nearLon)
        }
        return null
    }

    private fun extractCoords(s: String): Pair<Double, Double>? {
        val patterns = listOf(
            Regex("""@(-?\d+\.\d+),(-?\d+\.\d+)"""),
            Regex("""[?&](?:q|ll|destination)=(-?\d+\.\d+),(-?\d+\.\d+)"""),
            Regex("""(-?\d{1,2}\.\d{4,}),\s*(-?\d{1,3}\.\d{4,})""")
        )
        for (p in patterns) {
            val m = p.find(s)
            if (m != null) {
                val la = m.groupValues[1].toDoubleOrNull()
                val lo = m.groupValues[2].toDoubleOrNull()
                if (la != null && lo != null && la in -90.0..90.0 && lo in -180.0..180.0) {
                    return la to lo
                }
            }
        }
        return null
    }

    private fun followRedirect(urlStr: String): String {
        return try {
            var cur = urlStr
            repeat(3) {
                val conn = (URL(cur).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 4000
                    readTimeout = 4000
                    setRequestProperty("User-Agent", "Fit3LiveMap/1.0")
                }
                val loc = conn.getHeaderField("Location") ?: return cur
                cur = loc
            }
            cur
        } catch (_: Exception) {
            urlStr
        }
    }

    private fun geocodeNominatim(query: String, nearLat: Double, nearLon: Double): Triple<Double, Double, String>? {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val d = 0.08
            val vb = "${nearLon - d},${nearLat + d},${nearLon + d},${nearLat - d}"
            val url = URL("https://nominatim.openstreetmap.org/search?q=$q&format=json&limit=1&viewbox=$vb")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "Fit3LiveMap/1.0 (Android)")
            }
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            val obj = arr.getJSONObject(0)
            Triple(
                obj.getDouble("lat"),
                obj.getDouble("lon"),
                obj.optString("display_name", query).substringBefore(",").take(32)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchOsrmPolyline(
        fromLat: Double,
        fromLon: Double,
        toLat: Double,
        toLon: Double
    ): List<OsmTileRenderer.GeoPoint> {
        return try {
            val url = URL(
                "https://router.project-osrm.org/route/v1/driving/$fromLon,$fromLat;$toLon,$toLat?overview=full&geometries=geojson"
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "Fit3LiveMap/1.0")
            }
            if (conn.responseCode != 200) return emptyList()
            val root = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val routes = root.optJSONArray("routes") ?: return emptyList()
            if (routes.length() == 0) return emptyList()
            val coords = routes.getJSONObject(0)
                .getJSONObject("geometry")
                .getJSONArray("coordinates")
            val out = ArrayList<OsmTileRenderer.GeoPoint>(coords.length())
            for (i in 0 until coords.length()) {
                val pair = coords.getJSONArray(i)
                out.add(OsmTileRenderer.GeoPoint(pair.getDouble(1), pair.getDouble(0)))
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }
}
