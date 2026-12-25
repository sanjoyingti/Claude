package com.arin.player.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import android.os.Build
import com.arin.player.online.PlayRequest
import com.arin.player.online.isNetworkUri
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/**
 * The video that is open and the moment it is at, kept on disk. Android may recreate the screen or end the whole app
 * while it is minimised; with this the user finds the same video again and the subtitles go on.
 */
class Session(context: Context) {
    private val app = context.applicationContext
    private val p = app.getSharedPreferences("session", Context.MODE_PRIVATE)

    val request: PlayRequest?
        get() = runCatching {
            val headers = JSONObject(p.getString("headers", "{}")!!)
            PlayRequest(Uri.parse(p.getString("uri", null)!!), headers.keys().asSequence().associateWith { headers.getString(it) }, p.getBoolean("direct", false))
        }.getOrNull()
    val positionMs get() = p.getLong("pos", 0)
    val lengthMs get() = p.getLong("length", 0)

    /** The player is open (not closed with Back). */
    val open get() = p.getBoolean("open", false)

    fun start(r: PlayRequest) {
        if (request?.uri != r.uri) p.edit().clear().apply()
        p.edit().putString("uri", r.uri.toString()).putString("headers", JSONObject(r.headers).toString())
            .putBoolean("direct", r.direct).putBoolean("open", true).apply()
    }

    fun at(positionMs: Long, lengthMs: Long) = p.edit().putLong("pos", positionMs).putLong("length", lengthMs).apply()

    fun close() = p.edit().putBoolean("open", false).putLong("pos", 0).apply()

    /** The video to show again, or null. A video that ends the app each time is not opened over and over. */
    fun toRestore(): PlayRequest? {
        if (!open) return null
        val now = System.currentTimeMillis()
        val quick = now - p.getLong("restored", 0) < 20_000
        p.edit().putLong("restored", now).commit()
        val r = request ?: return null
        if (quick || !readable(r.uri)) {
            close()
            return null
        }
        return r
    }

    private fun readable(uri: Uri) = isNetworkUri(uri) ||
        runCatching { app.contentResolver.openFileDescriptor(uri, "r")!!.close() }.isSuccess

    companion object {
        private var watching = false

        /** For background work: an unexpected error is noted down and ends that work only, not the app. */
        fun survive(context: Context?) = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
            android.util.Log.e("ArinPlayer", "background work failed", e)
            context?.getSharedPreferences("crash", Context.MODE_PRIVATE)?.edit()?.putString("background", "$e at ${e.stackTrace.firstOrNull { it.className.startsWith("com.arin") }}")?.apply()
        }

        /** The report of an interruption the user hasn't been told about yet. */
        fun newInterruption(context: Context): String? {
            val report = lastInterruption(context, faultsOnly = true) ?: return null
            val log = context.getSharedPreferences("crash", Context.MODE_PRIVATE)
            if (log.getString("told", "") == report) return null
            log.edit().putString("told", report).apply()
            return report
        }

        /** Remembers why the app broke down, for the line at the end of Settings. */
        fun watchCrashes(context: Context) {
            if (watching) return
            watching = true
            val log = context.applicationContext.getSharedPreferences("crash", Context.MODE_PRIVATE)
            val before = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                runCatching {
                    val at = e.stackTrace.firstOrNull { it.className.startsWith("com.arin") } ?: e.stackTrace.firstOrNull()
                    log.edit().putString("what", "$e at $at").putLong("when", System.currentTimeMillis()).commit()
                }
                before?.uncaughtException(t, e)
            }
        }

        /** Why Android ended the app the last time that wasn't the user's doing, or null. */
        fun lastInterruption(context: Context, faultsOnly: Boolean = false): String? = runCatching {
            if (Build.VERSION.SDK_INT < 30) return null
            val x = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(null, 0, 10).firstOrNull { it.reason in REASONS && (!faultsOnly || (it.reason in FAULTS && !it.processName.endsWith(":speech"))) } ?: return null
            val log = context.getSharedPreferences("crash", Context.MODE_PRIVATE)
            val trace = if (x.reason == ApplicationExitInfo.REASON_ANR || x.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) traceOf(x) else ""
            val detail = if (trace.isNotEmpty()) trace else if (x.reason == ApplicationExitInfo.REASON_CRASH && x.timestamp - log.getLong("when", 0) in 0..60_000) log.getString("what", "") else x.description
            val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(x.timestamp))
            val part = if (x.processName.endsWith(":speech")) "speech engine, the player went on: " else ""
            "$time · $part${REASONS[x.reason]} · ${x.pss / 1024} MB${if (detail.isNullOrBlank()) "" else " · ${detail.take(500)}"}"
        }.getOrNull()

        /** The few lines of Android's report that name the place in the code. */
        private fun traceOf(x: ApplicationExitInfo): String = runCatching {
            val raw = x.traceInputStream?.use { s ->
                val b = ByteArray(300_000)
                var n = 0
                while (n < b.size) {
                    val r = s.read(b, n, b.size - n)
                    if (r < 0) break
                    n += r
                }
                String(b, 0, n, Charsets.ISO_8859_1)
            }.orEmpty()
            if (x.reason == ApplicationExitInfo.REASON_ANR) {
                raw.substringAfter("\"main\"", "").lines().map { it.trim() }.filter { it.startsWith("at ") || it.startsWith("native:") }
                    .take(6).joinToString(" ")
            } else {
                Regex("[\\x20-\\x7e]{6,}").findAll(raw).map { it.value }.filter { ".so" in it || "SIG" in it || "_" in it && "(" in it }
                    .distinct().take(8).joinToString(" ")
            }
        }.getOrDefault("")

        private val FAULTS = if (Build.VERSION.SDK_INT < 30) emptySet() else setOf(
            ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        )

        private val REASONS = if (Build.VERSION.SDK_INT < 30) emptyMap() else mapOf(
            ApplicationExitInfo.REASON_LOW_MEMORY to "the phone ran out of memory",
            ApplicationExitInfo.REASON_SIGNALED to "ended by the system",
            ApplicationExitInfo.REASON_CRASH to "error in the app",
            ApplicationExitInfo.REASON_CRASH_NATIVE to "error in the video or speech library",
            ApplicationExitInfo.REASON_ANR to "the app didn't answer",
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "used too much battery",
            ApplicationExitInfo.REASON_OTHER to "ended by the system",
        )
    }
}
