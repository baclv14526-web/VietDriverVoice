package vn.driver.voice

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        status = TextView(this).apply { textSize = 20f; gravity = Gravity.CENTER; text = LocationService.lastStatus }
        val start = Button(this).apply { text = "Bắt đầu"; setOnClickListener { startReading() } }
        val stop = Button(this).apply { text = "Dừng"; setOnClickListener { stopService(Intent(this@MainActivity, LocationService::class.java)) } }
        val voice = Button(this).apply { text = "Cài giọng tiếng Việt"; setOnClickListener { installVoice() } }
        listOf(status, start, stop, voice).forEach { root.addView(it) }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        LocationService.onStatus = { s -> runOnUiThread { status.text = s } }
        status.text = LocationService.lastStatus
    }

    override fun onPause() {
        LocationService.onStatus = null
        super.onPause()
    }

    private fun startReading() {
        val need = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = need.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 100) else launchService()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            launchService()
        } else {
            status.text = "Cần cấp quyền vị trí để hoạt động"
        }
    }

    private fun launchService() {
        ContextCompat.startForegroundService(this, Intent(this, LocationService::class.java))
    }

    private fun installVoice() {
        try {
            startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
        } catch (e: Exception) {
            startActivity(Intent("com.android.settings.TTS_SETTINGS"))
        }
    }
}
