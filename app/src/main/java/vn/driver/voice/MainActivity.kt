package vn.driver.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.content.res.ColorStateList
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import com.google.android.material.card.MaterialCardView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.MaterialColors

class MainActivity : AppCompatActivity() {

    private lateinit var tvPill: TextView
    private lateinit var tvHeadline: TextView
    private lateinit var tvDetail: TextView
    private lateinit var tvWarning: TextView
    private lateinit var tvSource: TextView
    private lateinit var tvAccuracy: TextView
    private lateinit var btnToggle: MaterialButton
    private lateinit var btnReadNow: MaterialButton
    private lateinit var tvUsageTitle: TextView
    private lateinit var tvReqCount: TextView
    private lateinit var tvBytes: TextView
    private lateinit var tvUsageDetail: TextView
    private lateinit var tvUsageSummary: TextView
    private lateinit var usageBody: View
    private lateinit var ivUsageChevron: ImageView
    private lateinit var cardUsage: MaterialCardView
    private var usageExpanded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        OsmClient.initUsage(this)

        tvPill = findViewById(R.id.tvPill)
        tvHeadline = findViewById(R.id.tvHeadline)
        tvDetail = findViewById(R.id.tvDetail)
        tvWarning = findViewById(R.id.tvWarning)
        tvSource = findViewById(R.id.tvSource)
        tvAccuracy = findViewById(R.id.tvAccuracy)
        btnToggle = findViewById(R.id.btnToggle)
        btnReadNow = findViewById(R.id.btnReadNow)
        tvUsageTitle = findViewById(R.id.tvUsageTitle)
        tvReqCount = findViewById(R.id.tvReqCount)
        tvBytes = findViewById(R.id.tvBytes)
        tvUsageDetail = findViewById(R.id.tvUsageDetail)
        tvUsageSummary = findViewById(R.id.tvUsageSummary)
        usageBody = findViewById(R.id.usageBody)
        ivUsageChevron = findViewById(R.id.ivUsageChevron)
        cardUsage = findViewById(R.id.cardUsage)

        // Mặc định thu gọn; bấm vào thẻ để mở rộng / thu gọn
        setUsageExpanded(savedInstanceState?.getBoolean("usage_expanded") ?: false, animate = false)
        cardUsage.setOnClickListener { setUsageExpanded(!usageExpanded, animate = true) }

        btnToggle.setOnClickListener {
            if (LocationService.state.running) {
                stopService(Intent(this, LocationService::class.java))
            } else {
                startReading()
            }
        }
        btnReadNow.setOnClickListener {
            startService(Intent(this, LocationService::class.java).setAction(LocationService.ACTION_READ_NOW))
        }
        findViewById<View>(R.id.btnVoice).setOnClickListener { installVoice() }

        // Chọn mức âm lượng giọng đọc (lưu lại, service đọc khi phát)
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val volGroup = findViewById<MaterialButtonToggleGroup>(R.id.volGroup)
        volGroup.check(
            when (prefs.getInt("gain_pct", 200)) {
                100 -> R.id.btnVol100
                300 -> R.id.btnVol300
                else -> R.id.btnVol200
            }
        )
        volGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            val pct = when (id) { R.id.btnVol100 -> 100; R.id.btnVol300 -> 300; else -> 200 }
            prefs.edit().putInt("gain_pct", pct).apply()
            // Đang chạy thì đọc thử ngay để nghe mức mới
            if (LocationService.state.running) {
                startService(Intent(this, LocationService::class.java).setAction(LocationService.ACTION_READ_NOW))
            }
        }

        render(LocationService.state)
    }

    override fun onResume() {
        super.onResume()
        LocationService.listener = { s -> runOnUiThread { render(s) } }
        render(LocationService.state)
    }

    override fun onPause() {
        LocationService.listener = null
        super.onPause()
    }

    private fun render(s: UiState) {
        tvPill.text = if (s.running) "●  ĐANG CHẠY" else "●  ĐÃ DỪNG"
        tvHeadline.text = s.headline
        tvDetail.text = s.detail
        tvSource.text = s.source
        tvAccuracy.text = s.accuracy
        tvWarning.visibility = if (s.warning == null) View.GONE else View.VISIBLE
        tvWarning.text = s.warning

        val bg: Int; val fg: Int
        if (s.running) {
            btnToggle.text = "Dừng"
            btnToggle.setIconResource(R.drawable.ic_stop)
            bg = MaterialColors.getColor(btnToggle, com.google.android.material.R.attr.colorError)
            fg = MaterialColors.getColor(btnToggle, com.google.android.material.R.attr.colorOnError)
        } else {
            btnToggle.text = "Bắt đầu"
            btnToggle.setIconResource(R.drawable.ic_play)
            bg = MaterialColors.getColor(btnToggle, com.google.android.material.R.attr.colorPrimary)
            fg = MaterialColors.getColor(btnToggle, com.google.android.material.R.attr.colorOnPrimary)
        }
        btnToggle.backgroundTintList = ColorStateList.valueOf(bg)
        btnToggle.setTextColor(fg)
        btnToggle.iconTint = ColorStateList.valueOf(fg)
        btnReadNow.isEnabled = s.running
        renderUsage()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("usage_expanded", usageExpanded)
    }

    private fun setUsageExpanded(expanded: Boolean, animate: Boolean) {
        if (animate) TransitionManager.beginDelayedTransition(cardUsage.parent as ViewGroup, AutoTransition())
        usageExpanded = expanded
        usageBody.visibility = if (expanded) View.VISIBLE else View.GONE
        tvUsageSummary.visibility = if (expanded) View.GONE else View.VISIBLE
        ivUsageChevron.contentDescription = if (expanded) "Thu gọn" else "Mở rộng"
        val target = if (expanded) 180f else 0f
        if (animate) ivUsageChevron.animate().rotation(target).setDuration(200).start()
        else ivUsageChevron.rotation = target
    }

    private fun formatBytes(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> String.format(Locale("vi", "VN"), "%.0f KB", b / 1024.0)
        else -> String.format(Locale("vi", "VN"), "%.2f MB", b / 1048576.0)
    }

    private fun renderUsage() {
        val u = OsmClient.usage()
        val day = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(Date())
        tvUsageTitle.text = "Dữ liệu OSM hôm nay ($day)"
        tvUsageSummary.text = "${u.totalReq} request · ${formatBytes(u.totalBytes)}"
        tvReqCount.text = u.totalReq.toString()
        tvBytes.text = formatBytes(u.totalBytes)
        val at = if (u.updatedAt == 0L) "chưa có request nào"
                 else "cập nhật lúc " + SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(u.updatedAt))
        tvUsageDetail.text =
            "Overpass: ${u.overpassReq} request · ${formatBytes(u.overpassBytes)}\n" +
            "Nominatim: ${u.nominatimReq} request · ${formatBytes(u.nominatimBytes)}\n" +
            "Request lỗi: ${u.failed} · $at\n" +
            "Dung lượng đo sau khi giải nén. Khuyến nghị Overpass: dưới 10.000 request và 1 GB mỗi ngày."
    }

    private fun startReading() {
        val need = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = need.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 100) else launchService()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        val ok = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        if (ok) {
            launchService()
        } else {
            LocationService.update { it.copy(warning = "Cần cấp quyền Vị trí (nên chọn \"Chính xác\") để ứng dụng hoạt động") }
        }
    }

    private fun launchService() {
        ContextCompat.startForegroundService(this, Intent(this, LocationService::class.java))
        askIgnoreBatteryOptimization()
    }

    /** Hỏi một lần để máy (Oppo/Xiaomi...) không tự tắt app khi chạy nền. */
    private fun askIgnoreBatteryOptimization() {
        val pm = getSystemService(PowerManager::class.java)
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !prefs.getBoolean("asked_battery", false)) {
            prefs.edit().putBoolean("asked_battery", true).apply()
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {}
        }
    }

    private fun installVoice() {
        try {
            startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
        } catch (e: Exception) {
            try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) } catch (_: Exception) {}
        }
    }
}
