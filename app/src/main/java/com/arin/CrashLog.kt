package com.arin

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a log of crashes and errors on the phone (Logs in the side panel), so they can be copied and
 * sent to get them fixed. The newest crash is also shown once when Arin opens again.
 */
object CrashLog {
    private const val MAX_ENTRIES = 40

    /** One saved log entry. */
    data class Entry(val file: File, val time: Long, val kind: String, val title: String, val text: String)

    private fun lastCrash(context: Context) = File(context.filesDir, "last-crash.txt")
    private fun dir(context: Context) = File(context.filesDir, "logs").apply { mkdirs() }

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(app, error, "thread ${thread.name}", crash = true)
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * Android 11+ remembers why the app last stopped. A freeze ("isn't responding"), running out of memory or a crash in
     * native code leave no Java error behind, so read them here when Arin starts and add them to Logs.
     */
    fun checkExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val prefs = context.getSharedPreferences("crashlog", Context.MODE_PRIVATE)
            // v2: crash reports are read properly now, so the last few exits are read once more with the new reader.
            val seen = prefs.getLong("seen_exit_v2", 0L)
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 5).filter { it.timestamp > seen }
            var newest = seen
            val found = mutableListOf<Pair<android.app.ApplicationExitInfo, String>>()
            for (r in reasons.sortedBy { it.timestamp }) {
                newest = maxOf(newest, r.timestamp)
                // Arin's separate Linux process: Android closing it (out of memory) is not Arin closing — the command that
                // was running already said so in its result.
                if (r.processName?.endsWith(com.arin.terminal.LinuxWorker.PROCESS_SUFFIX) == true) continue
                val kind = when (r.reason) {
                    android.app.ApplicationExitInfo.REASON_ANR -> "Freeze (not responding)"
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "Out of memory"
                    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Too much battery or CPU"
                    android.app.ApplicationExitInfo.REASON_CRASH -> null // already logged with its full error
                    else -> null
                } ?: continue
                found += r to kind
            }
            // Marked as read first: if Android closes Arin while the details below are being read, they aren't read again
            // (and again) at every start.
            prefs.edit().putLong("seen_exit_v2", newest).apply()
            if (found.isEmpty()) return
            // Full details (owner's request, 2026-12-04): where Arin was, both memory numbers, what it was doing (memory
            // notes) and Arin's own system log from that run — an "Out of memory" shutdown leaves no error otherwise.
            // The notes are read now, before this start begins writing new ones.
            val notes = runCatching { java.io.File(context.filesDir, "memory-notes.txt").readLines().takeLast(10).joinToString("\n") }.getOrDefault("")
            fun summary(r: android.app.ApplicationExitInfo) = "When: ${java.util.Date(r.timestamp)}\nDescription: ${r.description ?: "-"}\n" +
                "Arin was: ${BugReport.importanceText(r.importance)}\n" +
                "Memory used: ${r.pss / 1024} MB proportional, ${r.rss / 1024} MB resident\n" +
                (if (notes.isNotBlank()) "\nWhat Arin was doing (notes every 30 s, last one is just before):\n$notes\n" else "")
            // The message shown once when Arin opens: written now (it's quick), so it still shows on this start.
            found.first().let { (r, kind) ->
                if (!lastCrash(context).exists()) lastCrash(context).writeText(("$kind\n" + summary(r) +
                    "\n(The full report, with the crash trace and Arin's log from that run, is in Logs in the side panel.)").take(6_000))
            }
            // Reading the crash trace (an ANR trace can be megabytes) and Arin's system log (logcat waits up to 5 s for each
            // shutdown) used to happen right here, on the main thread, while Arin was starting: the start froze, Android
            // closed Arin as "not responding", and the next start read that new freeze too — so Arin hung and closed by
            // itself again. Now they are read in the background; the full entry goes to Logs exactly as before.
            val app = context.applicationContext
            Thread {
                found.forEach { (r, kind) ->
                    runCatching {
                        // A native crash comes as a binary tombstone: read it properly (crashed thread first), never as raw text.
                        val raw = runCatching { r.traceInputStream?.use { it.readBytes() } }.getOrNull()
                        val trace = (if (r.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) raw?.let { Tombstone.read(it) } else null)
                            ?: raw?.let { b -> String(b, Charsets.UTF_8).filter { it == '\n' || it == '\t' || !it.isISOControl() && it != '\uFFFD' } }?.take(10_000).orEmpty()
                        val log = if (r.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE) "" else MemoryWatch.logcat(r.pid, 150)
                        val details = summary(r) +
                            (if (log.isNotBlank()) "\nArin's log from that run (last lines):\n$log\n" else "") +
                            "\n${trace.take(14_000)}"
                        save(app, "Crash", "$kind: ${r.description ?: ""}".take(160), header(app) + "\n" + details)
                    }
                }
            }.apply { isDaemon = true; name = "arin-exit-reasons"; start() }
        }
    }

    private fun header(context: Context) =
        "Arin ${ArinApp.versionLabel(context)} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}"

    /** Writes [error] down: a crash (the app closed) or an error that was caught. */
    fun record(context: Context, error: Throwable, where: String = "", crash: Boolean = false) {
        runCatching {
            val text = buildString {
                appendLine(header(context))
                if (where.isNotBlank()) appendLine("Where: $where")
                appendLine(error.stackTraceToString().take(12_000))
            }
            val title = (error.javaClass.simpleName + ": " + (error.message ?: "")).take(160)
            save(context, if (crash) "Crash" else "Error", title, text)
            if (crash) lastCrash(context).writeText(text)
        }
    }

    /** Writes down a problem that isn't an exception: a failed build, a failed reply. */
    fun note(context: Context, kind: String, title: String, details: String) {
        runCatching { save(context, kind, title.take(160), header(context) + "\n" + details.take(12_000)) }
    }

    @Synchronized
    private fun save(context: Context, kind: String, title: String, text: String) {
        val d = dir(context)
        val time = System.currentTimeMillis()
        File(d, "$time-${kind.lowercase()}.txt").writeText("$kind\n$title\n$text")
        d.listFiles().orEmpty().sortedByDescending { it.name }.drop(MAX_ENTRIES).forEach { it.delete() }
    }

    /** Every saved entry, newest first. */
    fun entries(context: Context): List<Entry> = dir(context).listFiles().orEmpty().sortedByDescending { it.name }.mapNotNull { f ->
        runCatching {
            val lines = f.readText().split('\n', limit = 3)
            Entry(f, f.name.substringBefore('-').toLongOrNull() ?: f.lastModified(), lines[0], lines.getOrElse(1) { "" }, lines.getOrElse(2) { "" })
        }.getOrNull()
    }

    fun delete(entry: Entry) { entry.file.delete() }

    fun clear(context: Context) {
        dir(context).listFiles().orEmpty().forEach { it.delete() }
        lastCrash(context).delete()
    }

    fun format(e: Entry): String =
        "${e.kind} · ${SimpleDateFormat("d MMM yyyy, HH:mm:ss", Locale.ENGLISH).format(Date(e.time))}\n${e.title}\n${e.text}"

    /** The newest crash, once (for the message shown when Arin opens). It stays in Logs. */
    fun takeReport(context: Context): String? = runCatching {
        val f = lastCrash(context)
        if (!f.exists()) null else f.readText().also { f.delete() }
    }.getOrNull()

    /** For coroutine scopes: an error inside a background job is logged instead of closing the app. */
    fun handler(context: () -> Context?) = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        context()?.let { record(it, e, "background job (kept running)") }
    }
}
