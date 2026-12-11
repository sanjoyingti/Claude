package com.arin.voice

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.arin.MainActivity
import com.arin.app.Launch
import kotlin.concurrent.thread

/**
 * Always-on wake word (owner's request, 2026-12-09): listens for the owner's own wake word on the phone, even with the
 * screen off and locked and with Arin closed, then wakes the screen and opens voice mode over the lock screen so the
 * owner can talk and Arin does the task. Starts with the phone (BootReceiver) and keeps running (a foreground service
 * with a small notification). Nothing is recorded or sent anywhere: the audio only goes to the on-phone spotter.
 */
class WakeService : Service() {
    @Volatile private var running = false
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!enabled(this)) {
            // Started with startForegroundService(): Android closes the whole app if the service stops without
            // startForeground() first, so it is called even here, then the service stops (only for this, the newest start).
            runCatching { startAsForeground() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startAsForeground()
        if (!running) startListening()
        return START_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Wake word", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while Arin listens for your wake word"
                setShowBadge(false)
            })
        }
        val open = PendingIntent.getActivity(this, 41, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Listening for “${word(this)}”")
            .setContentText("Say it any time, even with the phone locked.")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(open)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(ID, n)
    }

    @SuppressLint("MissingPermission")
    private fun startListening() {
        running = true
        worker = thread(name = "arin-wake") {
            var rec: com.k2fsa.sherpa.onnx.OnlineRecognizer? = null
            try {
                // The listening model downloads once (about 57 MB); until then, keep trying quietly.
                while (running && !WakeWord.ready(this)) {
                    runCatching { WakeWord.download(this) }
                    if (!WakeWord.ready(this)) Thread.sleep(60_000)
                }
                if (!running) return@thread
                val r = WakeWord.recognizer(this) ?: return@thread
                rec = r
                var stream = r.createStream("")
                val rate = 16000
                val chunk = 1600 // 100 ms
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val buf = ShortArray(chunk)
                var mic: AudioRecord? = null
                // Battery: speech-to-text runs only while there's sound; the last 0.6 s are kept so the first word isn't lost.
                val preRoll = ArrayDeque<FloatArray>()
                var active = false
                var quietMs = 0
                var floor = 0.004f
                var wokeAt = 0L
                val phrase = word(this)
                while (running) {
                    if (paused) {
                        mic?.let { runCatching { it.stop(); it.release() } }
                        mic = null
                        if (active) { r.reset(stream); active = false; wokeAt = 0L }
                        Thread.sleep(300)
                        continue
                    }
                    if (mic == null) {
                        mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, chunk * 4))
                        if (mic.state != AudioRecord.STATE_INITIALIZED) { mic.release(); mic = null; Thread.sleep(2000); continue }
                        mic.startRecording()
                        stream.release(); stream = r.createStream("")
                    }
                    val n = mic.read(buf, 0, chunk)
                    if (n <= 0) { Thread.sleep(50); continue }
                    val f = FloatArray(n) { buf[it] / 32768f }
                    var sum = 0f; for (v in f) sum += v * v
                    val rms = kotlin.math.sqrt(sum / n)
                    val loud = rms > maxOf(floor * 2.5f, 0.006f)
                    if (!active) {
                        floor = floor * 0.97f + rms * 0.03f // follows the room's background noise
                        preRoll.addLast(f); if (preRoll.size > 6) preRoll.removeFirst()
                        if (!loud) continue
                        active = true; quietMs = 0
                        preRoll.forEach { stream.acceptWaveform(it, rate) }; preRoll.clear()
                    } else stream.acceptWaveform(f, rate)
                    quietMs = if (loud) 0 else quietMs + 100
                    while (r.isReady(stream)) r.decode(stream)
                    val text = r.getResult(stream).text
                    if (wokeAt == 0L && WakeWord.find(phrase, text) != null) wokeAt = System.currentTimeMillis()
                    val ended = r.isEndpoint(stream) || quietMs >= 1_500
                    val tooLong = wokeAt != 0L && System.currentTimeMillis() - wokeAt > 8_000
                    if (ended || tooLong) {
                        if (wokeAt != 0L) onWake(WakeWord.after(phrase, text))
                        r.reset(stream)
                        active = false; wokeAt = 0L
                    }
                }
                mic?.let { runCatching { it.stop(); it.release() } }
                stream.release()
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
            } finally {
                runCatching { rec?.release() }
                running = false
            }
        }
    }

    /** Wake word heard: light the screen and open voice mode (over the lock screen when locked); [command] = what followed it. */
    private fun onWake(command: String) {
        paused = true // voice mode takes the microphone; resumed when it closes
        val pm = getSystemService(PowerManager::class.java)
        @Suppress("DEPRECATION")
        runCatching {
            pm.newWakeLock(PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "arin:wake")
                .acquire(5_000)
        }
        val i = Intent(this, MainActivity::class.java).setAction(Launch.ACTION_WAKE)
            .putExtra(Launch.EXTRA_WAKE_COMMAND, command)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        // Directly (Arin may start screens from the background: "Display over other apps") ...
        runCatching { startActivity(i) }
        // ... and as a full-screen notification, which Android shows over the lock screen like an incoming call.
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(WAKE_CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(WAKE_CHANNEL, "Wake word answers", NotificationManager.IMPORTANCE_HIGH))
        }
        val pi = PendingIntent.getActivity(this, 42, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, WAKE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Arin is listening")
            .setContentText("Go ahead, I'm listening.")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setFullScreenIntent(pi, true)
            .setAutoCancel(true)
            .setTimeoutAfter(8_000)
            .build()
        runCatching { nm.notify(WAKE_NOTIFY, n) }
        // If voice mode never opened (blocked), listen again after a while.
        thread { Thread.sleep(20_000); if (!voiceActive) paused = false }
    }

    override fun onDestroy() {
        running = false
        instance = null
        super.onDestroy()
    }

    /** Starts the listener again after the phone restarts or Arin is updated. */
    class BootReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (enabled(context)) start(context)
            runCatching { com.arin.device.Schedules.rearm(context) } // scheduled tasks survive a restart too
        }
    }

    companion object {
        private const val CHANNEL = "arin-wake"
        private const val WAKE_CHANNEL = "arin-wake-now"
        private const val ID = 7301
        private const val WAKE_NOTIFY = 7302
        @Volatile private var instance: WakeService? = null
        /** True while voice mode (or anything else) uses the microphone. */
        @Volatile var paused = false
        @Volatile var voiceActive = false
        @Volatile var lastError: String? = null

        private fun prefs(c: Context) = c.getSharedPreferences("arin-wake", Context.MODE_PRIVATE)
        fun enabled(c: Context) = prefs(c).getBoolean("on", false)
        fun word(c: Context): String = prefs(c).getString("word", null)?.takeIf { it.isNotBlank() } ?: WakeWord.DEFAULT
        fun sensitivity(c: Context): Float = prefs(c).getFloat("sens", 0.5f)

        fun configure(c: Context, on: Boolean, word: String, sensitivity: Float) {
            prefs(c).edit().putBoolean("on", on).putString("word", word.trim()).putFloat("sens", sensitivity).apply()
            stop(c)
            if (on) start(c)
        }

        fun start(c: Context) {
            val i = Intent(c, WakeService::class.java)
            runCatching { if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i) else c.startService(i) }
        }

        fun stop(c: Context) {
            instance?.running = false
            runCatching { c.stopService(Intent(c, WakeService::class.java)) }
        }

        fun isRunning() = instance?.running == true

        /** Voice mode opened / closed: the wake listener gives up / takes back the microphone. */
        fun voiceStarted() { voiceActive = true; paused = true }
        fun voiceEnded() { voiceActive = false; paused = false }

        fun locked(c: Context): Boolean = c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
    }
}
