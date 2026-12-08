package vn.driver.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class UiState(
    val running: Boolean = false,
    val headline: String = "Sẵn sàng",
    val detail: String = "Bấm Bắt đầu để đọc tên đường khi lái xe",
    val source: String = "—",
    val accuracy: String = "—",
    val warning: String? = null
)

class LocationService : Service() {

    companion object {
        const val TICK_INTERVAL_MS = 30_000L       // 30 giây gửi định vị 1 lần
        const val REQUEST_INTERVAL_MS = 15_000L    // các nguồn vị trí cập nhật nền thường xuyên hơn để luôn có vị trí mới
        const val SPEAK_INTERVAL_MS = 55_000L      // ~1 phút đọc 1 lần (trừ sai số)
        const val CACHE_RADIUS_M = 50f             // đứng yên/di chuyển ít: dùng lại kết quả cũ, khỏi gọi OSM
        const val CACHE_TTL_MS = 10 * 60_000L
        const val MAX_AGE_MS = 120_000L            // vị trí cũ hơn 2 phút thì bỏ
        const val MAX_ACCURACY_M = 1000f           // sai số lớn hơn thì không đọc
        const val ROAD_RADIUS_M = 300
        const val LANDMARK_RADIUS_M = 500
        const val ACTION_READ_NOW = "vn.driver.voice.READ_NOW"
        const val ACTION_STOP = "vn.driver.voice.STOP"
        private const val CHANNEL = "driver_voice"

        @Volatile var state = UiState()
            private set
        @Volatile var listener: ((UiState) -> Unit)? = null

        @Synchronized
        fun update(f: (UiState) -> UiState) {
            state = f(state)
            listener?.invoke(state)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private lateinit var lm: LocationManager
    private lateinit var tts: TextToSpeech
    private var wakeLock: PowerManager.WakeLock? = null
    private var ttsReady = false
    private var started = false
    @Volatile private var best: Location? = null
    @Volatile private var gotLiveFix = false
    @Volatile private var forceSpeak = false
    @Volatile private var lastSpoken = 0L
    private var cache: Cached? = null

    private class Cached(val lat: Double, val lon: Double, val time: Long, val text: String, val warn: String?)

    private val locListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (isBetter(location, best)) best = location
            if (!gotLiveFix) {              // có vị trí thật đầu tiên -> đọc luôn, khỏi chờ 30 giây
                gotLiveFix = true
                scope.launch { tick() }
            }
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        tts = TextToSpeech(this) { st ->
            if (st == TextToSpeech.SUCCESS) {
                val r = tts.setLanguage(Locale("vi", "VN"))
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                tts.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                if (!ttsReady) update { it.copy(warning = "Chưa có giọng đọc tiếng Việt. Bấm \"Giọng đọc\" để cài.") }
            } else {
                update { it.copy(warning = "Không khởi tạo được Text-to-Speech") }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_READ_NOW -> {
                if (started) { forceSpeak = true; scope.launch { tick() } }
                return START_STICKY
            }
        }
        if (started) return START_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Đọc tên đường", NotificationManager.IMPORTANCE_LOW)
        )
        val flagsPi = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flagsPi)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, LocationService::class.java).setAction(ACTION_STOP), flagsPi
        )
        val notif = Notification.Builder(this, CHANNEL)
            .setContentTitle("Đang đọc tên đường")
            .setContentText("Định vị mỗi 30 giây")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stop), "Dừng", stop).build())
            .build()
        ServiceCompat.startForeground(this, 1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)

        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "driverVoice:service").apply { acquire() }

        // Đăng ký đồng thời GPS + mạng (Wi-Fi/di động) + Fused (Android 12+)
        val names = mutableListOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        if (Build.VERSION.SDK_INT >= 31) names.add(LocationManager.FUSED_PROVIDER)
        var registered = 0
        for (p in names) {
            if (!lm.allProviders.contains(p)) continue
            try {
                lm.requestLocationUpdates(p, REQUEST_INTERVAL_MS, 0f, locListener, Looper.getMainLooper())
                registered++
                try {
                    lm.getLastKnownLocation(p)?.let { if (isBetter(it, best)) best = it }
                } catch (_: SecurityException) {}
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        if (registered == 0) {
            update { it.copy(warning = "Không có nguồn vị trí nào hoạt động. Kiểm tra quyền Vị trí.") }
            stopSelf()
            return START_NOT_STICKY
        }

        started = true
        update { UiState(running = true, headline = "Đang tìm vị trí...", detail = providerHint()) }
        scope.launch {
            while (isActive) {
                tick()
                delay(TICK_INTERVAL_MS)
            }
        }
        return START_STICKY
    }

    // ---------- Chọn vị trí tốt nhất giữa GPS / Wi-Fi / di động ----------
    private fun accOf(l: Location) = if (l.hasAccuracy()) l.accuracy else 9999f

    private fun isBetter(new: Location, cur: Location?): Boolean {
        if (cur == null) return true
        val dt = (new.elapsedRealtimeNanos - cur.elapsedRealtimeNanos) / 1_000_000
        if (dt > 30_000) return true
        if (dt < -30_000) return false
        val accDelta = accOf(new) - accOf(cur)
        val moreAccurate = accDelta < 0
        val lessAccurate = accDelta > 0
        val muchLess = accDelta > 200
        val sameProvider = new.provider == cur.provider
        return moreAccurate || (dt > 0 && !lessAccurate) || (dt > 0 && !muchLess && sameProvider)
    }

    private fun label(provider: String?) = when (provider) {
        LocationManager.GPS_PROVIDER -> "GPS"
        LocationManager.NETWORK_PROVIDER -> "Wi-Fi / Di động"
        "fused" -> "Kết hợp"
        else -> provider ?: "—"
    }

    private fun providerHint(): String =
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER) && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
            "Hãy bật Vị trí (Location) trong cài đặt điện thoại"
        else "Đang chờ tín hiệu GPS, Wi-Fi hoặc mạng di động"

    // ---------- Mỗi 30 giây ----------
    private suspend fun tick() {
        if (!mutex.tryLock()) return
        try {
            val loc = best
            if (loc == null) {
                update { it.copy(headline = "Đang tìm vị trí...", detail = providerHint()) }
                return
            }
            val ageMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000
            val acc = accOf(loc)
            update { it.copy(source = label(loc.provider), accuracy = if (acc < 9999f) "±${acc.toInt()} m" else "—") }
            if (ageMs > MAX_AGE_MS) {
                update { it.copy(headline = "Mất tín hiệu vị trí", detail = "Vị trí cuối cách đây ${ageMs / 1000} giây. ${providerHint()}") }
                return
            }
            val force = forceSpeak
            if (!force && System.currentTimeMillis() - lastSpoken < SPEAK_INTERVAL_MS) return
            if (acc > MAX_ACCURACY_M) {
                update { it.copy(headline = "Tín hiệu vị trí yếu", detail = "Sai số ±${acc.toInt()} m, chờ vị trí tốt hơn") }
                return
            }
            forceSpeak = false

            val c = cache
            val now = System.currentTimeMillis()
            val dist = FloatArray(1)
            if (c != null) Location.distanceBetween(loc.latitude, loc.longitude, c.lat, c.lon, dist)
            val (text, warn) = if (c != null && dist[0] < CACHE_RADIUS_M && now - c.time < CACHE_TTL_MS) {
                Pair(c.text, c.warn)
            } else {
                buildMessage(loc.latitude, loc.longitude, acc).also { r ->
                    r.first?.let { cache = Cached(loc.latitude, loc.longitude, now, it, r.second) }
                }
            }
            if (text == null) {
                update { it.copy(headline = "Chưa xác định được tên đường", detail = "Không có dữ liệu OSM quanh vị trí này", warning = warn) }
                return
            }
            speak(text)
            lastSpoken = System.currentTimeMillis()
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            update { it.copy(headline = text, detail = "${label(loc.provider)} · ±${acc.toInt()} m · $time", warning = warn) }
        } catch (e: Exception) {
            update { it.copy(warning = "Lỗi OSM: ${e.message ?: e.javaClass.simpleName}. Sẽ thử lại sau.") }
        } finally {
            mutex.unlock()
        }
    }

    /** Trả về (câu đọc, cảnh báo nếu phải dùng nguồn dự phòng). */
    private fun buildMessage(lat: Double, lon: Double, acc: Float): Pair<String?, String?> {
        var warn: String? = null
        var overpassOk = true

        try {
            OsmClient.nearestRoad(lat, lon, ROAD_RADIUS_M)?.let {
                val name = roadName(it.name)
                val msg = if (it.distanceM <= 40 && acc <= 60) "Đang đi trên $name" else "Gần $name"
                return Pair(msg, null)
            }
        } catch (e: Exception) {
            overpassOk = false
            warn = "Máy chủ Overpass đang quá tải, đang dùng nguồn dự phòng (${e.message?.take(60)})"
        }

        if (overpassOk) {
            try {
                OsmClient.nearestLandmark(lat, lon, LANDMARK_RADIUS_M)?.let { return Pair("Gần ${it.name}", null) }
            } catch (e: Exception) {
                warn = "Máy chủ Overpass đang quá tải, đang dùng nguồn dự phòng (${e.message?.take(60)})"
            }
        }

        val rev = OsmClient.reverse(lat, lon)   // lỗi mạng thì ném ra để hiển thị
        if (!overpassOk) rev.road?.let { return Pair("Gần ${roadName(it)}", warn) }
        rev.ward?.let { return Pair("Bạn đang ở $it", warn) }
        return Pair(null, warn)
    }

    private val prefixes = listOf(
        "đường", "phố", "quốc lộ", "đại lộ", "tỉnh lộ", "ngõ", "ngách", "hẻm", "cầu",
        "hầm", "đèo", "cao tốc", "vòng xoay", "quảng trường", "bến", "lối"
    )

    private fun roadName(n: String): String {
        val l = n.lowercase(Locale("vi", "VN"))
        return if (prefixes.any { l.startsWith(it) }) n else "đường $n"
    }

    private fun speak(text: String) {
        if (!ttsReady) return
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "road-${System.currentTimeMillis()}")
    }

    override fun onDestroy() {
        started = false
        try { lm.removeUpdates(locListener) } catch (_: Exception) {}
        tts.stop(); tts.shutdown()
        scope.cancel()
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        update { UiState(running = false, headline = "Đã dừng", detail = "Bấm Bắt đầu để tiếp tục") }
        super.onDestroy()
    }
}
