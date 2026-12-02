package jeeptrack.driver

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telephony.SmsManager
import jeeptrack.protocol.Codec
import jeeptrack.protocol.Report

/**
 * Foreground service: every 10 s it turns the newest location into a report, stores it in the outbox, and publishes it
 * when MQTT is up. Every second it asks FallbackPolicy whether to text the newest report instead.
 */
class TrackingService : Service(), LocationListener, MqttLink.Listener {
    private val handler = Handler(Looper.getMainLooper())
    private var settings: DriverSettings? = null
    private lateinit var outbox: Outbox
    private lateinit var seqStore: SeqStore
    private lateinit var link: MqttLink
    private val policy = FallbackPolicy()
    private var latest: Location? = null
    private var lastReport: Report? = null
    private var lastReportMs: Long? = null
    private var linkStarted = false
    private var tickCount = 0
    private var smsDay = -1L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (TrackerState.running) return START_STICKY
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        val prefs = getSharedPreferences("driver", Context.MODE_PRIVATE)
        val parsed = try {
            SettingsParser.parse(prefs.getString("settings", "") ?: "")
        } catch (e: IllegalArgumentException) {
            fail("settings: ${e.message}"); return START_NOT_STICKY
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            fail("location permission not granted"); return START_NOT_STICKY
        }
        settings = parsed
        outbox = Outbox(SqliteOutboxStore(this))
        seqStore = SeqStore(PrefsSeq(prefs))
        link = MqttLink(parsed, { resources.openRawResource(R.raw.dev_ca) }, this)
        val lm = getSystemService(LocationManager::class.java)
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, 10_000L, 0f, this)
        }
        TrackerState.error = null
        TrackerState.running = true
        handler.post(tick)
        return START_STICKY
    }

    private val tick = object : Runnable {
        override fun run() {
            try { oneSecond() } catch (e: Exception) { TrackerState.error = "tick: ${e.message}" }
            handler.postDelayed(this, 1000)
        }
    }

    private fun oneSecond() {
        val now = System.currentTimeMillis()
        // The dead-zone switch is the only thing that stops/starts MQTT here; the library reconnects by itself otherwise.
        if (!TrackerState.deadZone && !linkStarted) { link.start(); linkStarted = true }
        if (TrackerState.deadZone && linkStarted) { link.stop(); linkStarted = false }
        if (tickCount++ % 10 == 0) reportOnce(now)
        val s = settings ?: return
        val r = lastReport
        if (policy.onTick(now, link.connected, r?.seq, lastReportMs) == SmsAction.SEND && r != null && s.gateway.isNotEmpty()) {
            sendSms(s, r, now)
        }
        TrackerState.connected = link.connected
        TrackerState.unsent = outbox.pendingCount()
    }

    private fun reportOnce(now: Long) {
        val loc = latest ?: return
        if (now - loc.time > 120_000) return // no recent fix (indoors, GPS off): report nothing rather than a stale position
        val nowSec = now / 1000
        val r = buildReport(
            settings!!.jeepId, seqStore.next(nowSec), nowSec, loc.latitude, loc.longitude, loc.speed, loc.bearing,
            if (loc.hasAccuracy()) loc.accuracy else 6553f,
        )
        outbox.add(r) // always stored first, published second
        lastReport = r
        lastReportMs = now
        TrackerState.lastFixSec = nowSec
        if (link.connected) link.publishPos(Codec.encode(r)) { outbox.markSent(r.seq) }
    }

    // SmsManager is a system service only from Android 12 (API 31); on Android 10 and 11 getSystemService returns null.
    @Suppress("DEPRECATION")
    private fun smsManager(): SmsManager =
        if (Build.VERSION.SDK_INT >= 31) getSystemService(SmsManager::class.java) else SmsManager.getDefault()

    private fun sendSms(s: DriverSettings, r: Report, now: Long) {
        try {
            smsManager().sendTextMessage(s.gateway, null, Codec.smsEncode(r, s.smsKey), null, null)
            val day = now / 86_400_000L
            if (day != smsDay) { smsDay = day; TrackerState.smsToday = 0 }
            TrackerState.smsToday++
        } catch (e: Exception) {
            TrackerState.error = "SMS: ${e.message}"
        }
    }

    override fun onConnected() {
        // Paho thread. Upload everything still unsent (the live publish may already be in flight; the server ignores duplicates).
        for (b in outbox.batches()) link.publishBatch(b.payload) { b.seqs.forEach(outbox::markSent) }
    }

    override fun onDisconnected() {}

    override fun onLocationChanged(location: Location) { latest = location }
    @Deprecated("Deprecated in Java") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        if (TrackerState.running) {
            getSystemService(LocationManager::class.java).removeUpdates(this)
            link.stop()
        }
        TrackerState.running = false
        TrackerState.connected = false
        super.onDestroy()
    }

    private fun fail(msg: String) { TrackerState.error = msg; stopSelf() }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("tracking", "Tracking", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, "tracking").setContentTitle("JeepTrack running")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation).setOngoing(true).build()
    }

    private class PrefsSeq(private val p: SharedPreferences) : SeqPrefs {
        override fun get() = p.getLong("seq", 0L)
        override fun put(v: Long) { p.edit().putLong("seq", v).commit() } // commit: survive a kill right after
    }

    companion object { const val ACTION_STOP = "jeeptrack.driver.STOP" }
}
