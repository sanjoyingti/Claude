package com.arin

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Debug
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Memory notes and the bug report (owner's request, 2026-12-04). When Android shuts Arin down for memory it leaves no
 * error behind — only "Out of memory". So Arin writes a short note every 30 seconds (what it was doing, its memory, the
 * phone's free memory, Linux's memory); after a shutdown those notes say what was going on. "Report a problem" in
 * Settings puts everything in one report: notes, every recent shutdown in full, saved errors and Arin's own system log.
 */
object MemoryWatch {
    private const val KEEP = 40
    private fun notesFile(c: Context) = File(c.filesDir, "memory-notes.txt")
    private fun time() = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    /** The notes from before this start (the previous run's last minutes), read once when Arin starts. */
    @Volatile var previousRun: String = ""
        private set

    fun start(c: Context) {
        val app = c.applicationContext
        previousRun = runCatching { notesFile(app).readText() }.getOrDefault("")
        runCatching { notesFile(app).writeText("") }
        ArinApp.scope.launch(Dispatchers.IO) {
            while (true) {
                runCatching { note(app) }
                delay(30_000)
            }
        }
        // Memory guard: a command in Arin's Linux that eats the phone's memory is stopped before Android closes Arin.
        ArinApp.scope.launch(Dispatchers.IO) {
            while (true) {
                runCatching { guard(app) }
                runCatching { com.arin.app.ReplyService.ensure(app) }
                delay(1_000)
            }
        }
    }

    /** Something that happened, written into the notes the crash report shows. Same text at most once a minute. */
    fun event(c: Context, text: String) {
        val now = System.currentTimeMillis()
        if (text == lastEvent && now - lastEventAt < 60_000) return
        lastEvent = text; lastEventAt = now
        runCatching { notesFile(c.applicationContext).appendText("${time()} | $text\n") }
    }
    @Volatile private var lastEvent = ""
    @Volatile private var lastEventAt = 0L

    /** A Linux command Arin stopped to keep itself alive: when, what, how much memory. */
    class Stop(val time: Long, val what: String, val mb: Long)

    @Volatile var lastStop: Stop? = null
        private set

    /**
     * The owner's crash (2026-12-04): a command in Arin's Linux grew to 5.8 GB, the phone fell to 593 MB free and Android
     * closed Arin itself. Now, when the phone gets that low, the biggest of Arin's own Linux processes is stopped instead
     * (the command fails with a note saying why), so Arin keeps running.
     */
    private fun guard(c: Context) {
        val am = c.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        // Full power: Linux commands may use all the memory the phone has; Arin steps in only at the last moment,
        // when Android itself is about to start closing apps.
        val limit = maxOf(500L * 1_048_576, mi.threshold + 200L * 1_048_576)
        if (mi.availMem > limit && !mi.lowMemory) return
        val me = android.os.Process.myPid()
        val uid = android.os.Process.myUid()
        var best = -1
        var bestKb = 0L
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == me) return@forEach
            val status = runCatching { File(d, "status").readText() }.getOrNull() ?: return@forEach
            if (Regex("""(?m)^Uid:\s+(\d+)""").find(status)?.groupValues?.get(1)?.toIntOrNull() != uid) return@forEach
            if (isLinuxWorker(pid)) return@forEach
            val kb = Regex("""(?m)^VmRSS:\s+(\d+)""").find(status)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            if (kb > bestKb) { bestKb = kb; best = pid }
        }
        if (best <= 0 || bestKb < 300L * 1024) return
        val what = runCatching { File("/proc/$best/cmdline").readText().replace('\u0000', ' ').trim() }.getOrDefault("").ifBlank { "pid $best" }
        android.os.Process.sendSignal(best, android.os.Process.SIGNAL_KILL)
        val stop = Stop(System.currentTimeMillis(), what.take(200), bestKb / 1024)
        lastStop = stop
        runCatching {
            val f = notesFile(c)
            f.appendText("${time()} | STOPPED a Linux command using ${stop.mb} MB (phone free ${mi.availMem / 1_048_576} MB): ${stop.what}\n")
        }
    }

    /** One line: time, on screen or not, what's running, Arin's memory, Linux's memory, the phone's free memory. */
    fun snapshot(c: Context): String {
        val am = c.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val pssMb = Debug.getPss() / 1024
        val heapMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1_048_576
        val linuxMb = childrenRssKb() / 1024
        val web = runCatching { com.arin.webai.WebAskPages.pages.size }.getOrDefault(0)
        val running = com.arin.app.ReplyService.running().ifBlank { "nothing" }
        val me = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }
        val busy = if (!ArinApp.inForeground && running != "nothing") " (Android: ${BugReport.importanceText(me.importance)})" else ""
        return "${time()} | ${if (ArinApp.inForeground) "on screen" else "in background"}$busy | running: $running | " +
            "Arin ${pssMb} MB (Java $heapMb MB) | Linux tools ${linuxMb} MB | Web AI pages $web | " +
            "phone free ${mi.availMem / 1_048_576} of ${mi.totalMem / 1_048_576} MB${if (mi.lowMemory) " (LOW)" else ""}"
    }

    private fun note(c: Context) {
        val f = notesFile(c)
        val lines = (runCatching { f.readLines() }.getOrDefault(emptyList()) + snapshot(c)).takeLast(KEEP)
        f.writeText(lines.joinToString("\n") + "\n")
    }

    /** Memory used by Arin's own child processes (Linux, Gradle, Java tools), from /proc (kB). */
    fun childrenRssKb(): Long {
        val me = android.os.Process.myPid()
        val uid = android.os.Process.myUid()
        var total = 0L
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == me) return@forEach
            val status = runCatching { File(d, "status").readText() }.getOrNull() ?: return@forEach
            val u = Regex("""(?m)^Uid:\s+(\d+)""").find(status)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            if (u != uid) return@forEach
            if (isLinuxWorker(pid)) return@forEach // the small helper process itself, not a tool
            total += Regex("""(?m)^VmRSS:\s+(\d+)""").find(status)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        }
        return total
    }

    /** True for Arin's separate Linux process (LinuxWorker) — the tools run under it, it isn't one of them. */
    private fun isLinuxWorker(pid: Int): Boolean = runCatching {
        File("/proc/$pid/cmdline").readText().substringBefore('\u0000').endsWith(com.arin.terminal.LinuxWorker.PROCESS_SUFFIX)
    }.getOrDefault(false)

    /** Low memory: close the idle hidden Web AI pages (a busy one keeps going). */
    fun trim() {
        runCatching {
            val pages = com.arin.webai.WebAskPages.pages
            pages.values.filter { !it.busy }.forEach { pages.remove(it.key) }
        }
    }

    /** Arin's own system log (this app's lines only; [pid]: one earlier run's), newest last. */
    fun logcat(pid: Int? = null, lines: Int = 400): String = runCatching {
        val cmd = mutableListOf("logcat", "-d", "-v", "time", "-t", lines.toString())
        if (pid != null) cmd += "--pid=$pid"
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread { runCatching { out.append(p.inputStream.bufferedReader().readText()) } }.apply { start() }
        if (!p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) p.destroy()
        reader.join(1_000)
        out.toString().takeLast(60_000)
    }.getOrDefault("")
}

object BugReport {
    private fun reason(r: Int) = when (r) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Out of memory (Android closed it)"
        ApplicationExitInfo.REASON_CRASH -> "Crash (an error in Arin)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
        ApplicationExitInfo.REASON_ANR -> "Freeze (not responding)"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Too much battery or CPU"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "Closed by you (or Force stop)"
        ApplicationExitInfo.REASON_USER_STOPPED -> "Stopped by you"
        ApplicationExitInfo.REASON_SIGNALED -> "Stopped by a system signal (often memory)"
        ApplicationExitInfo.REASON_EXIT_SELF -> "Arin closed itself"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "A part it needed stopped"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "A permission changed"
        ApplicationExitInfo.REASON_OTHER -> "Other (system)"
        else -> "Reason $r"
    }

    fun importanceText(i: Int) = when {
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "on screen"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "working in the background (notification shown)"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "partly visible"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "background service"
        i <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "in the background, idle"
        else -> "gone ($i)"
    }

    /** Every recent shutdown in full (Android 11+). */
    fun exits(c: Context, max: Int = 8, withLog: Boolean = false): String {
        if (Build.VERSION.SDK_INT < 30) return "(Android 10 or older keeps no shutdown reasons)"
        val am = c.getSystemService(ActivityManager::class.java)
        val list = runCatching { am.getHistoricalProcessExitReasons(c.packageName, 0, max) }.getOrDefault(emptyList())
        if (list.isEmpty()) return "(none recorded)"
        return list.joinToString("\n\n") { r ->
            buildString {
                appendLine("• ${Date(r.timestamp)} — ${reason(r.reason)}")
                appendLine("  Arin was: ${importanceText(r.importance)} · memory then: ${r.pss / 1024} MB proportional, ${r.rss / 1024} MB resident · status ${r.status} · process ${r.processName} (pid ${r.pid})")
                r.description?.takeIf { it.isNotBlank() }?.let { appendLine("  Android's note: $it") }
                if (withLog) MemoryWatch.logcat(r.pid, 150).takeIf { it.isNotBlank() }?.let { append("  Arin's log from that run (last lines):\n").append(it.prependIndent("    ")) }
            }.trimEnd()
        }
    }

    /** The whole report, as text. */
    suspend fun build(c: Context): String = withContext(Dispatchers.IO) {
        val am = c.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val stat = runCatching { android.os.StatFs(c.filesDir.path) }.getOrNull()
        buildString {
            appendLine("ARIN BUG REPORT — ${Date()}")
            appendLine("Arin ${ArinApp.versionLabel(c)} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Phone memory: ${mi.availMem / 1_048_576} MB free of ${mi.totalMem / 1_048_576} MB${if (mi.lowMemory) " — LOW now" else ""} (Android starts closing apps below ${mi.threshold / 1_048_576} MB)")
            appendLine("Largest memory Arin may use: ${am.largeMemoryClass} MB · storage free: ${(stat?.availableBytes ?: 0) / 1_073_741_824} GB")
            appendLine("Now: ${MemoryWatch.snapshot(c)}")
            appendLine()
            appendLine("== RECENT SHUTDOWNS (newest first) ==")
            appendLine(exits(c, withLog = true))
            appendLine()
            appendLine("== MEMORY NOTES FROM BEFORE THE LAST START (every 30 s) ==")
            appendLine(MemoryWatch.previousRun.ifBlank { "(none)" })
            appendLine("== MEMORY NOTES SINCE THIS START ==")
            appendLine(runCatching { File(c.filesDir, "memory-notes.txt").readText() }.getOrDefault("").ifBlank { "(none yet)" })
            appendLine()
            appendLine("== SAVED ERRORS (newest first) ==")
            val entries = CrashLog.entries(c).take(10)
            if (entries.isEmpty()) appendLine("(none)")
            entries.forEach { e -> appendLine("--- ${Date(e.time)} · ${e.kind} · ${e.title}"); appendLine(e.text.take(8_000)) }
            appendLine()
            appendLine("== ARIN'S SYSTEM LOG (this run, last lines) ==")
            appendLine(MemoryWatch.logcat(android.os.Process.myPid(), 400).ifBlank { "(empty)" })
        }
    }

    /** Saves the report to Download as Arin-bug-report-….txt; returns a line for the owner. */
    suspend fun save(c: Context, text: String): String = withContext(Dispatchers.IO) {
        val name = "Arin-bug-report-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".txt"
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                (com.arin.settings.ArinFolder.newDownload(c, name) ?: error("no file")).use { it.write(text.toByteArray()) }
                "Saved to Download/$name"
            } else {
                val f = File(c.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS) ?: c.filesDir, name)
                f.writeText(text)
                "Saved to ${f.absolutePath}"
            }
        }.getOrElse { "Couldn't save the report: ${it.message}" }
    }
}
