package com.arin.player.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.arin.player.MainActivity
import com.arin.player.R
import com.arin.player.data.Languages
import com.arin.player.data.Session
import com.arin.player.data.Settings
import com.arin.player.data.SpokenLanguage
import com.arin.player.online.PlaybackSource
import com.arin.player.online.StreamBooster
import com.arin.player.online.sourceFor
import com.arin.player.ui.displayName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Holds the engine of the video that was opened last. It belongs to the app, not to a screen. */
object SubtitleHub {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + Session.survive(null))
    val current = MutableStateFlow<SubtitleEngine?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val busy = current.flatMapLatest { it?.busy ?: flowOf(false) }

    /** The running engine when it is the same video and language, else a new one (what is finished is kept on disk). */
    fun open(context: Context, language: SpokenLanguage, cacheId: String, source: () -> PlaybackSource): SubtitleEngine {
        current.value?.let { e ->
            if (e.source.cacheId == cacheId && e.language.code == language.code) {
                e.attached = true
                e.watched = true
                e.resume()
                return e
            }
            e.stop()
        }
        val app = context.applicationContext
        Speech.init(app)
        val engine = SubtitleEngine(app, source(), language)
        current.value = engine
        // the service is started while the app is still on the screen, then Android lets it run on
        scope.launch {
            var before = false
            engine.busy.collect { now ->
                if (now && !before && current.value === engine) {
                    runCatching { ContextCompat.startForegroundService(app, Intent(app, GenerationService::class.java)) }
                }
                before = now
            }
        }.also { job -> scope.launch { current.first { it !== engine }; job.cancel() } }
        return engine
    }

    /** Back in the app: makes sure the background service really runs while there is work. */
    fun keepAlive(context: Context) {
        if (current.value?.busy?.value != true) return
        val app = context.applicationContext
        runCatching { ContextCompat.startForegroundService(app, Intent(app, GenerationService::class.java)) }
    }

    /** Android ended the app and started only the service again: go on with the last video, without a screen. */
    suspend fun restore(context: Context): Boolean {
        if (current.value != null) return true
        val session = Session(context)
        val request = session.request ?: return false
        val length = session.lengthMs
        if (length <= 0) return false
        val source = runCatching { sourceFor(context.applicationContext, request) { displayName(context, it) } }.getOrNull() ?: return false
        if (current.value != null) return true // the player was faster
        val language = Languages.byCode(Settings(context).videoLanguage(source.cacheId))
        val engine = open(context, language, source.cacheId) { StreamBooster.boost(source, background = true) }
        engine.attached = false
        engine.watched = false
        engine.onPosition(session.positionMs)
        engine.start(length)
        return true
    }

    /** The player was closed. Unfinished subtitles go on in the background; a finished engine frees its memory. */
    fun leave(engine: SubtitleEngine) {
        engine.attached = false
        engine.watched = false
        if (current.value === engine && !engine.busy.value) {
            current.value = null
            engine.stop()
        }
    }
}

/** Keeps the app awake and shows a notification while subtitles are being made in the background. */
class GenerationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + Session.survive(null))
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var watching = false
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val type = when {
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        val started = runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), type) }.isSuccess
        if (intent?.action == ACTION_STOP) {
            SubtitleHub.current.value?.pause()
            lastStart = startId
            finish()
            return START_NOT_STICKY
        }
        lastStart = startId
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            holdAwake()
            scope.launch {
                SubtitleHub.restore(this@GenerationService)
                while (SubtitleHub.busy.first()) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
                    delay(2000)
                }
                SubtitleHub.current.value?.let { if (!it.attached) SubtitleHub.leave(it) }
                watching = false
                finish()
            }
        }
        // when Android has to end the app, it starts this service again
        return START_STICKY
    }

    private fun finish() {
        // not when there is already new work
        if (stopSelfResult(lastStart)) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun holdAwake() {
        if (wakeLock != null) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arinplayer:subtitles").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L)
            }
        @Suppress("DEPRECATION")
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "arinplayer:subtitles")?.apply {
                setReferenceCounted(false)
                runCatching { acquire() }
            }
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, "Making subtitles", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notification(): Notification {
        val e = SubtitleHub.current.value
        val percent = ((e?.progress?.value ?: 0f) * 100).toInt()
        val eta = e?.eta?.value.orEmpty()
        val status = e?.status?.value.orEmpty()
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, GenerationService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Making subtitles · $percent%" + if (eta.isNotEmpty()) " · $eta" else "")
            .setContentText(if (status.startsWith("⚠")) status else e?.source?.title.orEmpty())
            .setProgress(100, percent, percent == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "subtitles"
        const val NOTIFICATION_ID = 15
        const val ACTION_STOP = "com.arin.player.STOP_SUBTITLES"
    }
}
