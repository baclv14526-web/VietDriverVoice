package vn.driver.voice

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Place(val name: String, val distanceM: Double)
data class Admin(val ward: String?, val province: String?)
data class Reverse(val road: String?, val ward: String?, val province: String?)

/** Thống kê dùng OSM trong ngày (theo giờ máy). Dung lượng là số byte nhận về sau khi giải nén. */
data class Usage(
    val date: String,
    val overpassReq: Int, val overpassBytes: Long,
    val nominatimReq: Int, val nominatimBytes: Long,
    val failed: Int,
    val updatedAt: Long          // 0 = hôm nay chưa gọi request nào
) {
    val totalReq get() = overpassReq + nominatimReq
    val totalBytes get() = overpassBytes + nominatimBytes
}

class HttpException(val code: Int, val retryAfterMs: Long?, message: String) : IOException(message)

/**
 * Truy vấn OpenStreetMap theo hướng TIẾT KIỆM số lần gọi:
 *  - Tải dữ liệu theo "ô" (tile ~1 km) rồi tính tên đường/địa danh ngay trên máy.
 *  - Ô dữ liệu lưu bộ nhớ + ổ đĩa (30 ngày): đứng yên hoặc đi lại tuyến quen thuộc = 0 lần gọi.
 *  - Tên phường cache theo ô nhỏ (90 ngày).
 *  - Giãn cách tối thiểu giữa các lần gọi, tự "nghỉ" máy chủ lỗi (backoff tăng dần, tôn trọng Retry-After).
 */
object OsmClient {
    private const val UA = "VietDriverVoice/1.0 (Android; contact: driver-voice-app)"
    private val OVERPASS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://overpass.private.coffee/api/interpreter"
    )
    private const val NOMINATIM = "nominatim.openstreetmap.org"

    // Kích thước ô (độ). Lề phải >= bán kính tìm kiếm (300 m đường, 500 m địa danh)
    private const val TILE = 0.01
    private const val ROAD_MARGIN = 0.0035
    private const val POI_MARGIN = 0.0055
    private const val WARD_TILE = 0.004

    private const val DAY = 24L * 3600 * 1000
    private const val ROAD_TTL = 30 * DAY
    private const val WARD_TTL = 90 * DAY
    private const val OVERPASS_GAP_MS = 2000L
    private const val NOMINATIM_GAP_MS = 1100L

    @Volatile private var cacheDir: File? = null
    private val mem = object : LinkedHashMap<String, Any>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Any>?): Boolean = size > 10
    }
    private val blockedUntil = HashMap<String, Long>()
    private val fails = HashMap<String, Int>()
    private val lastReq = HashMap<String, Long>()

    // ---------- Thống kê trong ngày ----------
    // Khóa riêng cho thống kê/khởi tạo để màn hình không bị đơ khi một request mạng đang chạy
    private val usageLock = Any()
    private val initLock = Any()
    private var prefs: SharedPreferences? = null
    private var uDate = ""
    private var ovReq = 0
    private var ovBytes = 0L
    private var nmReq = 0
    private var nmBytes = 0L
    private var uFail = 0
    private var uAt = 0L

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun saveUsage() {
        prefs?.edit()
            ?.putString("date", uDate)?.putInt("ovReq", ovReq)?.putLong("ovBytes", ovBytes)
            ?.putInt("nmReq", nmReq)?.putLong("nmBytes", nmBytes)
            ?.putInt("fail", uFail)?.putLong("at", uAt)?.apply()
    }

    /** Sang ngày mới thì đặt lại bộ đếm. */
    private fun ensureToday() {
        val t = today()
        if (uDate != t) {
            uDate = t; ovReq = 0; ovBytes = 0; nmReq = 0; nmBytes = 0; uFail = 0; uAt = 0
            saveUsage()
        }
    }

    fun usage(): Usage = synchronized(usageLock) {
        ensureToday()
        Usage(uDate, ovReq, ovBytes, nmReq, nmBytes, uFail, uAt)
    }

    /** Chỉ nạp bộ đếm dùng trong ngày (Activity gọi để hiển thị khi service chưa chạy). */
    fun initUsage(context: Context) {
        synchronized(usageLock) {
            if (prefs != null) return
            val sp = context.applicationContext.getSharedPreferences("osm_usage", Context.MODE_PRIVATE)
            prefs = sp
            uDate = sp.getString("date", "") ?: ""
            ovReq = sp.getInt("ovReq", 0); ovBytes = sp.getLong("ovBytes", 0)
            nmReq = sp.getInt("nmReq", 0); nmBytes = sp.getLong("nmBytes", 0)
            uFail = sp.getInt("fail", 0); uAt = sp.getLong("at", 0)
            ensureToday()
        }
    }

    fun init(context: Context) {
        initUsage(context)
        synchronized(initLock) {
            if (cacheDir != null) return
            val d = File(context.applicationContext.cacheDir, "osm").apply { mkdirs() }
            // Dọn cache cũ quá 90 ngày, giữ tối đa 200 file
            val now = System.currentTimeMillis()
            d.listFiles()?.forEach { if (now - it.lastModified() > WARD_TTL) it.delete() }
            d.listFiles()?.sortedBy { it.lastModified() }?.let { l ->
                if (l.size > 200) l.take(l.size - 200).forEach { it.delete() }
            }
            cacheDir = d
        }
    }

    // ---------- Cache ổ đĩa ----------
    private fun readDisk(key: String, ttl: Long): String? {
        val f = File(cacheDir ?: return null, "$key.gz")
        if (!f.exists() || System.currentTimeMillis() - f.lastModified() > ttl) return null
        return try {
            GZIPInputStream(f.inputStream()).bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            f.delete(); null
        }
    }

    private fun writeDisk(key: String, text: String) {
        val d = cacheDir ?: return
        try {
            GZIPOutputStream(File(d, "$key.gz").outputStream()).bufferedWriter().use { it.write(text) }
        } catch (_: Exception) {}
    }

    private fun readJson(key: String, ttl: Long): JSONObject? =
        try { readDisk(key, ttl)?.let { JSONObject(it) } } catch (e: Exception) { null }

    // ---------- Mạng: giãn cách, backoff ----------
    private fun now() = System.currentTimeMillis()

    private fun throttle(host: String, gap: Long) {
        val wait = (lastReq[host] ?: 0L) + gap - now()
        if (wait > 0) Thread.sleep(wait)
        lastReq[host] = now()
    }

    private fun markOk(key: String) { fails.remove(key); blockedUntil.remove(key) }

    private fun markFail(key: String, retryAfterMs: Long?) {
        val n = (fails[key] ?: 0) + 1
        fails[key] = n
        // 60s, 120s, 240s ... tối đa 15 phút (hoặc theo Retry-After của máy chủ)
        val backoff = retryAfterMs ?: min(15 * 60_000L, 60_000L shl min(n - 1, 4))
        blockedUntil[key] = now() + backoff
    }

    private fun request(url: String, body: String? = null, readTimeout: Int = 12000): String {
        val host = URL(url).host
        throttle(host, if (host == NOMINATIM) NOMINATIM_GAP_MS else OVERPASS_GAP_MS)
        synchronized(usageLock) {
            ensureToday()
            if (host == NOMINATIM) nmReq++ else ovReq++
            uAt = now()
            saveUsage()
        }
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 6000
            c.readTimeout = readTimeout
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept", "application/json")
            c.setRequestProperty("Accept-Language", "vi")
            // Không tự đặt Accept-Encoding: Android tự bật gzip và giải nén, tiết kiệm dữ liệu
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                c.outputStream.use {
                    it.write(("data=" + URLEncoder.encode(body, "UTF-8")).toByteArray())
                }
            }
            val code = c.responseCode
            if (code !in 200..299) {
                val ra = c.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.times(1000)
                throw HttpException(code, ra, "HTTP $code ($host)")
            }
            val bytes = c.inputStream.use { it.readBytes() }
            synchronized(usageLock) {
                if (host == NOMINATIM) nmBytes += bytes.size else ovBytes += bytes.size
                saveUsage()
            }
            return String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            synchronized(usageLock) { uFail++; saveUsage() }
            throw e
        } finally {
            c.disconnect()
        }
    }

    /** Gọi Overpass: bỏ qua máy chủ đang "nghỉ", lỗi thì sang máy chủ khác, trả về JSON đã kiểm tra. */
    private fun overpass(query: String): JSONObject {
        var last: Exception? = null
        var tried = 0
        val deadline = now() + 50_000
        for (ep in OVERPASS) {
            if (now() < (blockedUntil[ep] ?: 0L)) continue
            if (tried > 0 && now() > deadline) break
            tried++
            try {
                val host = URL(ep).host
                val text = request(ep, query, 30000).trim()
                // Khi quá tải, Overpass có thể trả về HTML/XML (vẫn HTTP 200) thay vì JSON
                if (!text.startsWith("{")) throw IOException("$host quá tải (trả về dữ liệu không phải JSON)")
                val json = JSONObject(text)
                val remark = json.optString("remark")
                val empty = (json.optJSONArray("elements")?.length() ?: 0) == 0
                if (remark.isNotEmpty() && empty) throw IOException("$host: ${remark.take(80)}")
                markOk(ep)
                return json
            } catch (e: Exception) {
                markFail(ep, (e as? HttpException)?.retryAfterMs)
                last = e
            }
        }
        if (tried == 0) {
            val soonest = OVERPASS.mapNotNull { blockedUntil[it] }.minOrNull() ?: now()
            throw IOException("Overpass đang tạm nghỉ, thử lại sau ${max(0L, (soonest - now()) / 1000)} giây")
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

    // ---------- Ô dữ liệu đường ----------
    private class Road(val name: String, val pts: DoubleArray)   // lat0,lon0,lat1,lon1,...
    private class Poi(val name: String, val lat: Double, val lon: Double, val radius: Int)

    private fun tileIdx(v: Double, size: Double) = floor(v / size).toInt()

    @Suppress("UNCHECKED_CAST")
    private fun roadTile(lat: Double, lon: Double): List<Road> {
        val ty = tileIdx(lat, TILE); val tx = tileIdx(lon, TILE)
        val key = "r_${ty}_$tx"
        (mem[key] as? List<Road>)?.let { return it }
        val json = readJson(key, ROAD_TTL) ?: run {
            val s = ty * TILE - ROAD_MARGIN; val w = tx * TILE - ROAD_MARGIN
            val n = (ty + 1) * TILE + ROAD_MARGIN; val e = (tx + 1) * TILE + ROAD_MARGIN
            val q = "[out:json][timeout:25];" +
                "way[\"highway\"][\"name\"]" +
                "[\"highway\"!~\"footway|path|steps|cycleway|pedestrian|track|corridor|bridleway|proposed|construction|platform\"]" +
                "($s,$w,$n,$e);out tags geom;"
            overpass(q).also { writeDisk(key, it.toString()) }
        }
        val roads = ArrayList<Road>()
        val els = json.optJSONArray("elements")
        if (els != null) for (i in 0 until els.length()) {
            val el = els.getJSONObject(i)
            val name = el.optJSONObject("tags")?.optString("name").orEmpty()
            val g = el.optJSONArray("geometry") ?: continue
            if (name.isEmpty()) continue
            val pts = ArrayList<Double>()
            for (j in 0 until g.length()) {
                val p = g.optJSONObject(j) ?: continue
                pts.add(p.getDouble("lat")); pts.add(p.getDouble("lon"))
            }
            if (pts.size >= 2) roads.add(Road(name, pts.toDoubleArray()))
        }
        mem[key] = roads
        return roads
    }

    private val GROUP_500_AMENITY = setOf(
        "hospital", "clinic", "school", "university", "college", "kindergarten",
        "townhall", "police", "fire_station", "courthouse", "post_office", "bank", "library"
    )
    private val GROUP_500_BUILDING = setOf("hospital", "school", "university", "public", "government", "civic", "office")

    /** Cơ quan, trường học, bệnh viện, văn phòng: đọc trong 500 m. Siêu thị, TTTM, chợ, cây xăng, bảo tàng, danh lam...: 300 m. */
    private fun poiRadius(tags: JSONObject): Int {
        val big = tags.optString("amenity") in GROUP_500_AMENITY ||
            tags.optString("office") == "government" ||
            tags.optString("building") in GROUP_500_BUILDING
        return if (big) 500 else 300
    }

    @Suppress("UNCHECKED_CAST")
    private fun poiTile(lat: Double, lon: Double): List<Poi> {
        val ty = tileIdx(lat, TILE); val tx = tileIdx(lon, TILE)
        val key = "l2_${ty}_$tx"
        (mem[key] as? List<Poi>)?.let { return it }
        val json = readJson(key, ROAD_TTL) ?: run {
            val s = ty * TILE - POI_MARGIN; val w = tx * TILE - POI_MARGIN
            val n = (ty + 1) * TILE + POI_MARGIN; val e = (tx + 1) * TILE + POI_MARGIN
            val b = "($s,$w,$n,$e)"
            val q = "[out:json][timeout:25];(" +
                // cơ quan, trường học, bệnh viện... + chợ, cây xăng, nơi thờ tự, bến xe, rạp...
                "nwr[\"name\"][\"amenity\"~\"hospital|clinic|school|university|college|kindergarten|townhall|police|fire_station|courthouse|post_office|bank|library|marketplace|fuel|theatre|cinema|bus_station|place_of_worship\"]$b;" +
                // siêu thị, trung tâm thương mại
                "nwr[\"name\"][\"shop\"~\"supermarket|mall|department_store\"]$b;" +
                // bảo tàng, điểm tham quan, khách sạn...
                "nwr[\"name\"][\"tourism\"~\"attraction|museum|hotel|gallery|viewpoint|zoo|theme_park\"]$b;" +
                "nwr[\"name\"][\"historic\"]$b;" +
                "nwr[\"name\"][\"office\"=\"government\"]$b;" +
                "nwr[\"name\"][\"leisure\"~\"park|stadium|garden|sports_centre\"]$b;" +
                "nwr[\"name\"][\"building\"~\"hospital|school|university|public|government|civic|commercial|retail|hotel|office\"]$b;" +
                // ga tàu, tháp, đèn hải đăng
                "nwr[\"name\"][\"railway\"=\"station\"]$b;" +
                "nwr[\"name\"][\"man_made\"~\"tower|lighthouse\"]$b;" +
                ");out tags center;"
            overpass(q).also { writeDisk(key, it.toString()) }
        }
        val pois = ArrayList<Poi>()
        val els = json.optJSONArray("elements")
        if (els != null) for (i in 0 until els.length()) {
            val el = els.getJSONObject(i)
            val tags = el.optJSONObject("tags") ?: continue
            val name = tags.optString("name")
            if (name.isEmpty()) continue
            val r = poiRadius(tags)
            if (el.has("lat")) {
                pois.add(Poi(name, el.getDouble("lat"), el.getDouble("lon"), r))
            } else {
                val c = el.optJSONObject("center") ?: continue
                pois.add(Poi(name, c.getDouble("lat"), c.getDouble("lon"), r))
            }
        }
        mem[key] = pois
        return pois
    }

    // ---------- Ô dữ liệu vùng có tên (tòa nhà, công viên, khu đô thị...) ----------
    private class Area(val name: String, val pts: DoubleArray, val size: Double)

    @Suppress("UNCHECKED_CAST")
    private fun areaTile(lat: Double, lon: Double): List<Area> {
        val ty = tileIdx(lat, TILE); val tx = tileIdx(lon, TILE)
        val key = "ar_${ty}_$tx"
        (mem[key] as? List<Area>)?.let { return it }
        val json = readJson(key, ROAD_TTL) ?: run {
            val m = 0.001
            val s = ty * TILE - m; val w = tx * TILE - m
            val n = (ty + 1) * TILE + m; val e = (tx + 1) * TILE + m
            val b = "($s,$w,$n,$e)"
            val q = "[out:json][timeout:25];(" +
                "way[\"name\"][\"building\"]$b;" +
                "way[\"name\"][\"amenity\"]$b;" +
                "way[\"name\"][\"leisure\"]$b;" +
                "way[\"name\"][\"tourism\"]$b;" +
                "way[\"name\"][\"historic\"]$b;" +
                "way[\"name\"][\"landuse\"~\"residential|commercial|retail|industrial|education|institutional|religious|military\"]$b;" +
                "way[\"name\"][\"place\"~\"neighbourhood|quarter|square|suburb|locality\"]$b;" +
                ");out tags geom;"
            overpass(q).also { writeDisk(key, it.toString()) }
        }
        val areas = ArrayList<Area>()
        val els = json.optJSONArray("elements")
        if (els != null) for (i in 0 until els.length()) {
            val el = els.getJSONObject(i)
            val name = el.optJSONObject("tags")?.optString("name").orEmpty()
            val g = el.optJSONArray("geometry") ?: continue
            if (name.isEmpty()) continue
            val pts = ArrayList<Double>()
            for (j in 0 until g.length()) {
                val p = g.optJSONObject(j) ?: continue
                pts.add(p.getDouble("lat")); pts.add(p.getDouble("lon"))
            }
            val n = pts.size
            // chỉ lấy đường khép kín (vùng): điểm đầu trùng điểm cuối, tối thiểu 4 điểm
            if (n < 8 || pts[0] != pts[n - 2] || pts[1] != pts[n - 1]) continue
            var sum = 0.0
            var k = 0
            while (k + 3 < n) {
                sum += pts[k + 1] * pts[k + 2] - pts[k + 3] * pts[k]
                k += 2
            }
            areas.add(Area(name, pts.toDoubleArray(), Math.abs(sum) / 2))
        }
        mem[key] = areas
        return areas
    }

    private fun inside(lat: Double, lon: Double, p: DoubleArray): Boolean {
        var c = false
        var i = 0
        var j = p.size - 2
        while (i < p.size) {
            val yi = p[i]; val xi = p[i + 1]; val yj = p[j]; val xj = p[j + 1]
            if ((yi > lat) != (yj > lat) && lon < (xj - xi) * (lat - yi) / (yj - yi) + xi) c = !c
            j = i
            i += 2
        }
        return c
    }

    // ---------- API công khai ----------
    /** Đường có tên gần nhất trong bán kính (<= 300 m). Chỉ gọi mạng khi chưa có dữ liệu ô này. */
    @Synchronized
    fun nearestRoad(lat: Double, lon: Double, radius: Int = 300): Place? {
        var best: Place? = null
        for (r in roadTile(lat, lon)) {
            var d = Double.MAX_VALUE
            if (r.pts.size == 2) {
                d = distToSegment(lat, lon, r.pts[0], r.pts[1], r.pts[0], r.pts[1])
            } else {
                var i = 0
                while (i + 3 < r.pts.size) {
                    d = min(d, distToSegment(lat, lon, r.pts[i], r.pts[i + 1], r.pts[i + 2], r.pts[i + 3]))
                    i += 2
                }
            }
            val cur = best
            if (d <= radius && (cur == null || d < cur.distanceM)) best = Place(r.name, d)
        }
        return best
    }

    /** Vùng có tên (tòa nhà, công viên, khu đô thị...) đang chứa vị trí; nhiều vùng lồng nhau thì lấy vùng nhỏ nhất. */
    @Synchronized
    fun currentPlace(lat: Double, lon: Double): Place? {
        var best: Area? = null
        for (a in areaTile(lat, lon)) {
            val cur = best
            if ((cur == null || a.size < cur.size) && inside(lat, lon, a.pts)) best = a
        }
        return best?.let { Place(it.name, 0.0) }
    }

    /** Địa danh gần nhất: nhóm cơ quan/trường/bệnh viện/văn phòng trong 500 m, các nhóm còn lại trong 300 m. */
    @Synchronized
    fun nearestLandmark(lat: Double, lon: Double): Place? {
        var best: Place? = null
        for (p in poiTile(lat, lon)) {
            val d = distToSegment(lat, lon, p.lat, p.lon, p.lat, p.lon)
            val cur = best
            if (d <= p.radius && (cur == null || d < cur.distanceM)) best = Place(p.name, d)
        }
        return best
    }

    private fun admKey(lat: Double, lon: Double) = "adm_${tileIdx(lat, WARD_TILE)}_${tileIdx(lon, WARD_TILE)}"

    private fun putAdmin(lat: Double, lon: Double, ward: String?, province: String?) {
        val key = admKey(lat, lon)
        mem[key] = Admin(ward, province)
        writeDisk(key, "${ward ?: "-"}\n${province ?: "-"}")
    }

    /** Phường/xã + tỉnh/thành phố: cache theo ô ~440 m trong 90 ngày, hầu như không gọi Nominatim. */
    @Synchronized
    fun admin(lat: Double, lon: Double): Admin {
        val key = admKey(lat, lon)
        (mem[key] as? Admin)?.let { return it }
        readDisk(key, WARD_TTL)?.let { txt ->
            val parts = txt.split("\n")
            if (parts.size >= 2) {
                val adm = Admin(parts[0].takeIf { it != "-" }, parts[1].takeIf { it != "-" })
                mem[key] = adm
                return adm
            }
        }
        return reverse(lat, lon).let { Admin(it.ward, it.province) }
    }

    /** Nominatim: chỉ dùng làm nguồn dự phòng khi Overpass lỗi, hoặc để lấy tên phường lần đầu. */
    @Synchronized
    fun reverse(lat: Double, lon: Double): Reverse {
        val until = blockedUntil[NOMINATIM] ?: 0L
        if (now() < until) throw IOException("Nominatim đang tạm nghỉ, thử lại sau ${(until - now()) / 1000} giây")
        try {
            val url = "https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=17" +
                "&addressdetails=1&accept-language=vi&lat=$lat&lon=$lon"
            val text = request(url).trim()
            if (!text.startsWith("{")) throw IOException("Nominatim trả về dữ liệu lỗi")
            markOk(NOMINATIM)
            val addr = JSONObject(text).optJSONObject("address") ?: return Reverse(null, null, null)
            val road = addr.optString("road").takeIf { it.isNotEmpty() }
            var ward: String? = null
            for (k in listOf("suburb", "quarter", "village", "town", "city_district", "neighbourhood")) {
                val v = addr.optString(k)
                if (v.isNotEmpty()) { ward = v; break }
            }
            var province: String? = null
            for (k in listOf("state", "province", "city", "region")) {
                val v = addr.optString(k)
                if (v.isNotEmpty()) { province = v; break }
            }
            putAdmin(lat, lon, ward, province)
            return Reverse(road, ward, province)
        } catch (e: Exception) {
            markFail(NOMINATIM, (e as? HttpException)?.retryAfterMs)
            throw e
        }
    }
}
