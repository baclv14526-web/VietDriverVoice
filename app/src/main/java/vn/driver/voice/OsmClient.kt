package vn.driver.voice

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Place(val name: String, val distanceM: Double)

/** Truy vấn OpenStreetMap: Overpass (đường, địa danh) và Nominatim (phường). */
object OsmClient {
    private const val UA = "VietDriverVoice/1.0 (Android)"
    private val OVERPASS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    )

    private fun request(url: String, body: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 15000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept-Language", "vi")
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                c.outputStream.use {
                    it.write(("data=" + URLEncoder.encode(body, "UTF-8")).toByteArray())
                }
            }
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun overpass(query: String): JSONObject {
        var last: Exception? = null
        for (ep in OVERPASS) {
            try {
                return JSONObject(request(ep, query))
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException("Overpass lỗi")
    }

    // ---------- Hình học ----------
    private fun distToSegment(lat: Double, lon: Double,
                              aLat: Double, aLon: Double,
                              bLat: Double, bLon: Double): Double {
        val k = 111_320.0
        val cosL = cos(Math.toRadians(lat))
        val ax = (aLon - lon) * k * cosL; val ay = (aLat - lat) * k
        val bx = (bLon - lon) * k * cosL; val by = (bLat - lat) * k
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0.0) 0.0 else max(0.0, min(1.0, (-ax * dx - ay * dy) / len2))
        return hypot(ax + t * dx, ay + t * dy)
    }

    private fun distPoint(lat: Double, lon: Double, pLat: Double, pLon: Double): Double =
        distToSegment(lat, lon, pLat, pLon, pLat, pLon)

    // ---------- Đường gần nhất ----------
    fun nearestRoad(lat: Double, lon: Double, radius: Int = 300): Place? {
        val q = "[out:json][timeout:10];" +
            "way(around:$radius,$lat,$lon)[\"highway\"][\"name\"]" +
            "[\"highway\"!~\"footway|path|steps|cycleway|pedestrian|track|corridor|bridleway|proposed|construction|platform\"];" +
            "out tags geom;"
        val els = overpass(q).getJSONArray("elements")
        var best: Place? = null
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            val name = e.optJSONObject("tags")?.optString("name").orEmpty()
            val g = e.optJSONArray("geometry") ?: continue
            if (name.isEmpty()) continue
            val pts = ArrayList<DoubleArray>()
            for (j in 0 until g.length()) {
                val p = g.optJSONObject(j) ?: continue
                pts.add(doubleArrayOf(p.getDouble("lat"), p.getDouble("lon")))
            }
            if (pts.isEmpty()) continue
            var d = Double.MAX_VALUE
            if (pts.size == 1) {
                d = distPoint(lat, lon, pts[0][0], pts[0][1])
            } else {
                for (j in 0 until pts.size - 1) {
                    d = min(d, distToSegment(lat, lon, pts[j][0], pts[j][1], pts[j + 1][0], pts[j + 1][1]))
                }
            }
            val cur = best
            if (d <= radius && (cur == null || d < cur.distanceM)) best = Place(name, d)
        }
        return best
    }

    // ---------- Địa danh nổi tiếng gần nhất ----------
    fun nearestLandmark(lat: Double, lon: Double, radius: Int = 500): Place? {
        val a = "(around:$radius,$lat,$lon)"
        val q = "[out:json][timeout:10];(" +
            "nwr$a[\"name\"][\"amenity\"~\"hospital|clinic|school|university|college|kindergarten|townhall|police|fire_station|courthouse|post_office|bank|marketplace|library|theatre|cinema|bus_station|fuel\"];" +
            "nwr$a[\"name\"][\"tourism\"~\"attraction|museum|hotel|gallery|viewpoint\"];" +
            "nwr$a[\"name\"][\"historic\"];" +
            "nwr$a[\"name\"][\"office\"=\"government\"];" +
            "nwr$a[\"name\"][\"leisure\"~\"park|stadium\"];" +
            "nwr$a[\"name\"][\"building\"~\"hospital|school|university|public|government|civic|commercial|retail|hotel\"];" +
            ");out tags center;"
        val els = overpass(q).getJSONArray("elements")
        var best: Place? = null
        for (i in 0 until els.length()) {
            val e = els.getJSONObject(i)
            val name = e.optJSONObject("tags")?.optString("name").orEmpty()
            if (name.isEmpty()) continue
            val pLat: Double; val pLon: Double
            if (e.has("lat")) {
                pLat = e.getDouble("lat"); pLon = e.getDouble("lon")
            } else {
                val c = e.optJSONObject("center") ?: continue
                pLat = c.getDouble("lat"); pLon = c.getDouble("lon")
            }
            val d = distPoint(lat, lon, pLat, pLon)
            val cur = best
            if (cur == null || d < cur.distanceM) best = Place(name, d)
        }
        return best
    }

    // ---------- Tên phường (Nominatim) ----------
    fun wardName(lat: Double, lon: Double): String? {
        val url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=16" +
            "&addressdetails=1&accept-language=vi&lat=$lat&lon=$lon"
        val addr = JSONObject(request(url)).optJSONObject("address") ?: return null
        for (key in listOf("suburb", "quarter", "village", "town", "city_district", "neighbourhood")) {
            val v = addr.optString(key)
            if (v.isNotEmpty()) return v
        }
        return null
    }
}
