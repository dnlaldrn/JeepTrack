package jeeptrack.driver

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One screen: paste settings, start/stop, the dead-zone switch, and a status line. */
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var settingsText: TextView
    private lateinit var statusText: TextView
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
            fitsSystemWindows = true // Android 15 draws content under the title bar otherwise, hiding the first buttons
        }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { onClick() }
            box.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        settingsText = TextView(this).apply { textSize = 16f }
        statusText = TextView(this).apply { textSize = 16f }
        button("Paste settings from clipboard") { pasteSettings() }
        box.addView(settingsText)
        button("Start") { start() }
        button("Stop") { startService(Intent(this, TrackingService::class.java).setAction(TrackingService.ACTION_STOP)) }
        box.addView(Switch(this).apply {
            text = "Simulate dead zone (blocks MQTT)"
            isChecked = TrackerState.deadZone
            setOnCheckedChangeListener { _, on -> TrackerState.deadZone = on }
        })
        box.addView(statusText)
        setContentView(box)
        showSettings()
    }

    override fun onResume() {
        super.onResume()
        handler.post(object : Runnable {
            override fun run() { refresh(); handler.postDelayed(this, 1000) }
        })
    }

    override fun onPause() {
        handler.removeCallbacksAndMessages(null)
        super.onPause()
    }

    private fun prefs() = getSharedPreferences("driver", Context.MODE_PRIVATE)

    private fun pasteSettings() {
        val text = getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        try {
            SettingsParser.parse(text)
            prefs().edit().putString("settings", text).apply()
            showSettings()
        } catch (e: IllegalArgumentException) {
            settingsText.text = "Not saved: ${e.message}"
        }
    }

    private fun showSettings() {
        settingsText.text = try {
            val s = SettingsParser.parse(prefs().getString("settings", "") ?: "")
            "Jeep ${s.jeepId} -> ${s.serverUri}\nSMS gateway: ${s.gateway.ifEmpty { "(none)" }}"
        } catch (e: IllegalArgumentException) {
            "No settings yet"
        }
    }

    private fun start() {
        val wanted = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.SEND_SMS)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { requestPermissions(missing.toTypedArray(), 1); return }
        startForegroundService(Intent(this, TrackingService::class.java))
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) start()
    }

    private fun refresh() {
        val t = TrackerState
        val fix = if (t.lastFixSec > 0) clock.format(Date(t.lastFixSec * 1000)) else "-"
        statusText.text = buildString {
            append(if (t.running) "Running" else "Stopped")
            append(" | MQTT: ").append(if (t.connected) "connected" else "not connected")
            append("\nLast report: ").append(fix)
            append("\nUnsent: ").append(t.unsent).append(" | SMS sent today: ").append(t.smsToday)
            t.error?.let { append("\nError: ").append(it) }
        }
    }
}
