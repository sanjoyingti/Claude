package com.meera.app

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.audiofx.Visualizer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.sqrt

/** Keeps Meera listening for her name while you use other apps (shows a notification, as Android requires). */
class ListenService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Ears.release(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); running = false
            Bus.state("off")
            return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "Meera listening", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ListenService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Meera is listening")
            .setContentText("Say \"Meera\" any time, even while music plays")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop listening", stop).build())
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(1, n)
        } catch (e: Exception) {
            stopSelf(); return START_NOT_STICKY
        }
        running = true
        Brain.attach(applicationContext)
        Ears.startWake(applicationContext)
        BeatTracker.start()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        Ears.release(); BeatTracker.stop()
        super.onDestroy()
    }

    companion object {
        const val CH = "listen"
        const val ACTION_STOP = "stop"
        @Volatile var running = false

        fun start(c: Context) {
            if (!Prefs.wakeEnabled || !Ears.hasMic(c)) return
            try { c.startForegroundService(Intent(c, ListenService::class.java)) } catch (_: Exception) {}
        }
        fun stop(c: Context) { try { c.startService(Intent(c, ListenService::class.java).setAction(ACTION_STOP)) } catch (_: Exception) {} }
    }
}

/** Optional helper (Settings → Accessibility → Meera phone control) that taps switches like Wi-Fi for you. */
class MeeraAccessibility : AccessibilityService() {
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() { instance = null; super.onDestroy() }

    /** Finds the switch next to one of [labels] on screen and sets it. */
    fun setSwitch(labels: List<String>, on: Boolean, tries: Int = 4, then: (Boolean) -> Unit = {}) {
        val root = rootInActiveWindow
        val target = root?.let { findSwitch(it, labels) }
        if (target == null) {
            if (tries > 0) Handler(Looper.getMainLooper()).postDelayed({ setSwitch(labels, on, tries - 1, then) }, 600) else then(false)
            return
        }
        if (target.isChecked != on) {
            var n: AccessibilityNodeInfo? = target
            while (n != null && !n.isClickable) n = n.parent
            (n ?: target).performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        then(true)
    }

    private fun findSwitch(root: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        for (l in labels) {
            for (node in root.findAccessibilityNodeInfosByText(l)) {
                var row: AccessibilityNodeInfo? = node
                repeat(4) {
                    val r = row ?: return@repeat
                    findCheckable(r)?.let { return it }
                    row = r.parent
                }
            }
        }
        return null
    }

    private fun findCheckable(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (n.isCheckable) return n
        for (i in 0 until n.childCount) n.getChild(i)?.let { c -> findCheckable(c)?.let { return it } }
        return null
    }

    companion object { @Volatile var instance: MeeraAccessibility? = null }
}

/** Listens to what the phone is playing and finds the beat, so her dancing follows the song. */
object BeatTracker {
    private var viz: Visualizer? = null
    private var avg = 0.0
    private var lastBeat = 0L
    private val intervals = ArrayDeque<Long>()
    private var loudSince = 0L
    private var quietSince = 0L

    fun start() {
        if (viz != null) return
        try {
            val v = Visualizer(0)
            v.captureSize = 512
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(vis: Visualizer?, wave: ByteArray?, rate: Int) { if (wave != null) analyse(wave) }
                override fun onFftDataCapture(vis: Visualizer?, fft: ByteArray?, rate: Int) {}
            }, Visualizer.getMaxCaptureRate(), true, false)
            v.enabled = true
            viz = v
        } catch (_: Exception) { viz = null } // not allowed on this phone: she dances at a steady tempo instead
    }

    fun stop() { try { viz?.release() } catch (_: Exception) {}; viz = null }

    private fun analyse(wave: ByteArray) {
        var sum = 0.0
        for (b in wave) { val s = (b.toInt() and 0xff) - 128; sum += s * s }
        val e = sqrt(sum / wave.size)
        val now = System.currentTimeMillis()
        avg = avg * 0.95 + e * 0.05
        if (e > 3) { if (loudSince == 0L) loudSince = now; quietSince = 0 } else { if (quietSince == 0L) quietSince = now; loudSince = 0 }
        if (loudSince != 0L && now - loudSince > 2000 && !Bus.musicPlaying) Bus.music(true)
        if (quietSince != 0L && now - quietSince > 4000 && Bus.musicPlaying) Bus.music(false)
        if (e > avg * 1.35 && e > 4 && now - lastBeat > 280) {
            if (lastBeat > 0) {
                val dt = now - lastBeat
                if (dt in 300..1200) { intervals.addLast(dt); if (intervals.size > 16) intervals.removeFirst() }
            }
            lastBeat = now
            val bpm = if (intervals.size >= 4) 60000.0 / intervals.sorted()[intervals.size / 2] else 0.0
            Bus.beat(if (bpm in 60.0..190.0) bpm else 0.0, true)
        }
    }
}
