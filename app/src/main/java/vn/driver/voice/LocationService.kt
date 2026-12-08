package vn.driver.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class LocationService : Service() {

    companion object {
        const val LOCATION_INTERVAL_MS = 30_000L   // 30 giây lấy GPS 1 lần
        const val SPEAK_INTERVAL_MS = 55_000L      // ~1 phút đọc 1 lần (trừ sai số GPS)
        const val ROAD_RADIUS_M = 300
        const val LANDMARK_RADIUS_M = 500
        private const val CHANNEL = "driver_voice"

        @Volatile var running = false
        @Volatile var onStatus: ((String) -> Unit)? = null
        @Volatile var lastStatus = "Chưa chạy"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var lm: LocationManager
    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private var lastSpoken = 0L
    private var busy = false

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = handleLocation(location)
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) = report("GPS đang tắt, hãy bật định vị")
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
                if (!ttsReady) report("Chưa có giọng đọc tiếng Việt. Bấm \"Cài giọng tiếng Việt\".")
            } else {
                report("Không khởi tạo được Text-to-Speech")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Đọc tên đường", NotificationManager.IMPORTANCE_LOW)
        )
        val notif = Notification.Builder(this, CHANNEL)
            .setContentTitle("Đang đọc tên đường")
            .setContentText("Cập nhật vị trí mỗi 30 giây")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(this, 1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)

        try {
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, LOCATION_INTERVAL_MS, 0f, listener, Looper.getMainLooper()
            )
            running = true
            report("Đang chờ tín hiệu GPS...")
        } catch (e: SecurityException) {
            report("Thiếu quyền vị trí")
            stopSelf()
        } catch (e: Exception) {
            report("Không bật được GPS: ${e.message}")
            stopSelf()
        }
        return START_STICKY
    }

    private fun handleLocation(loc: Location) {
        val now = System.currentTimeMillis()
        if (busy || now - lastSpoken < SPEAK_INTERVAL_MS) return
        busy = true
        scope.launch {
            try {
                val msg = buildMessage(loc.latitude, loc.longitude)
                if (msg == null) {
                    report("Không xác định được tên đường/địa danh")
                } else {
                    speak(msg)
                    lastSpoken = System.currentTimeMillis()
                    report(msg)
                }
            } catch (e: Exception) {
                report("Lỗi mạng/OSM, thử lại ở lần định vị sau")
            } finally {
                busy = false
            }
        }
    }

    private fun buildMessage(lat: Double, lon: Double): String? {
        OsmClient.nearestRoad(lat, lon, ROAD_RADIUS_M)?.let {
            val name = roadName(it.name)
            return if (it.distanceM <= 40) "Đang đi trên $name" else "Gần $name"
        }
        OsmClient.nearestLandmark(lat, lon, LANDMARK_RADIUS_M)?.let { return "Gần ${it.name}" }
        OsmClient.wardName(lat, lon)?.let { return "Bạn đang ở $it" }
        return null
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

    private fun report(s: String) {
        lastStatus = s
        onStatus?.invoke(s)
    }

    override fun onDestroy() {
        running = false
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
        tts.stop(); tts.shutdown()
        scope.cancel()
        report("Đã dừng")
        super.onDestroy()
    }
}
