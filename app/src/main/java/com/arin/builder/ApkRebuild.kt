package com.arin.builder

import android.content.Context
import com.arin.terminal.Linux
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Rebuilds a decoded APK project (edited in the reverse-engineering chat) back into an installable APK, using the
 * pure-Java tools set up by [Linux.installAndroidTools]: APKEditor to rebuild (no arm64 aapt2 needed) and
 * uber-apk-signer to sign. Everything runs inside Arin's built-in Linux; the finished APK is copied out so
 * [ApkInstaller.install] can open Android's installer for it.
 *
 * Convention: projects decoded for editing live under /root/files/rea/<name>. The "Rebuild & install" button
 * rebuilds the most recently changed one; REA can also rebuild any folder on request.
 */
object ApkRebuild {

    /** Where decoded, editable projects live inside Linux. */
    const val PROJECTS_DIR = "/root/files/rea"

    data class Project(val name: String, val linuxPath: String, val modified: Long)

    /** A folder that looks like a decoded app (apktool or APKEditor output), wherever the model put it. */
    private fun looksDecoded(d: File): Boolean {
        if (File(d, "apktool.yml").exists()) return true
        val hasManifest = File(d, "AndroidManifest.xml").exists() || File(d, "AndroidManifest.xml.json").exists()
        val hasParts = d.listFiles { f -> f.isDirectory && (f.name.startsWith("smali") || f.name == "res" || f.name == "root" || f.name == "resources") }
            ?.isNotEmpty() == true
        return hasManifest && hasParts
    }

    /** When something in the project was last edited. A folder's own time only changes when files are added or removed. */
    private fun lastEdited(d: File): Long {
        var m = d.lastModified()
        var seen = 0
        for (f in d.walkTopDown().maxDepth(6)) {
            if (f.lastModified() > m) m = f.lastModified()
            if (++seen >= 20_000) break
        }
        return m
    }

    /**
     * Decoded projects, newest first: everything under [PROJECTS_DIR], plus any decoded app the model put one or two
     * folders down in /root/files (it doesn't always follow the convention, and the button must still find it).
     */
    /** [chatSub]: only this chat's own decoded apps (its folder under /root/files), never another tab's. */
    fun projects(context: Context, chatSub: String? = null): List<Project> =
        decodedFolders(context, chatSub).map { (path, dir) -> Project(path.removePrefix("/root/files/"), path, lastEdited(dir)) }
            .sortedByDescending { it.modified }

    /** Whether any decoded project exists — a quick check that never scans every file (safe on the main thread). */
    fun hasProjects(context: Context, chatSub: String? = null): Boolean = decodedFolders(context, chatSub).isNotEmpty()

    private fun decodedFolders(context: Context, chatSub: String? = null): Map<String, File> {
        val rootfs = Linux.rootfs(context)
        if (chatSub != null) {
            // Tab isolation (2026-12-09): this chat's folder only — its rea/<name> projects and decoded apps directly in it.
            val own = File(rootfs, "root/files/$chatSub")
            val mine = LinkedHashMap<String, File>()
            File(own, "rea").listFiles { f -> f.isDirectory }?.forEach { mine["/root/files/$chatSub/rea/${it.name}"] = it }
            own.listFiles { f -> f.isDirectory && f.name != "rea" && !f.name.startsWith(".") }?.forEach { top ->
                if (looksDecoded(top)) mine["/root/files/$chatSub/${top.name}"] = top
            }
            return mine
        }
        val files = File(rootfs, "root/files")
        val rea = File(files, "rea")
        val found = LinkedHashMap<String, File>()
        rea.listFiles { f -> f.isDirectory }?.forEach { found["$PROJECTS_DIR/${it.name}"] = it }
        files.listFiles { f -> f.isDirectory && f.name != "rea" && f.name != "chats" && !f.name.startsWith(".") }?.forEach { top ->
            if (looksDecoded(top)) {
                found["/root/files/${top.name}"] = top
            } else {
                top.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.forEach { sub ->
                    if (looksDecoded(sub)) found["/root/files/${top.name}/${sub.name}"] = sub
                }
            }
        }
        return found
    }

    /** The most recently changed decoded project, or null if there is none yet. */
    fun newestProject(context: Context, chatSub: String? = null): Project? = projects(context, chatSub).firstOrNull()

    // ---- Resume: a rebuild that was interrupted (app closed, stopped) can continue from the saved project. ----
    // Everything needed survives on disk: the decoded, edited project lives in Linux at the saved path, so
    // resuming re-runs only the rebuild+sign step — the slow decode and all edits are never lost or redone.

    @Serializable
    // stage: "running" (in progress) | "interrupted" (was running when the app was killed — crash/battery — and reported once) | "done"
    private data class RebuildState(val projectPath: String, val stage: String, val chat: String = "")

    private val json = Json { ignoreUnknownKeys = true }
    private fun stateFile(context: Context) = File(context.filesDir, "rebuild-state.json")
    private fun read(context: Context): RebuildState? = stateFile(context).takeIf { it.exists() }
        ?.let { f -> runCatching { json.decodeFromString<RebuildState>(f.readText()) }.getOrNull() }

    /** Marks a rebuild of [projectPath] as in progress, so it can be resumed if interrupted. */
    fun markRunning(context: Context, projectPath: String, chat: String = "") {
        runCatching { stateFile(context).writeText(json.encodeToString(RebuildState(projectPath, "running", chat))) }
    }

    /** Clears the saved rebuild state (after a successful install). */
    fun clearState(context: Context) {
        runCatching { stateFile(context).delete() }
    }

    /**
     * If a rebuild was left in progress and its decoded project still exists on disk, returns that project's
     * path so the UI can offer "Resume rebuild"; otherwise null.
     */
    fun resumable(context: Context, chat: String? = null): String? {
        val s = read(context) ?: return null
        if (chat != null && s.chat != chat) return null // another tab's rebuild is never resumed here
        if (s.stage != "running" && s.stage != "interrupted") return null
        val dir = File(Linux.rootfs(context), s.projectPath.removePrefix("/"))
        return if (dir.exists()) s.projectPath else null
    }

    /**
     * On startup: if a rebuild was still marked "running" (so the app was killed mid-rebuild — a crash or battery death,
     * which runs no catch block), returns its chat id so a summary can be posted there, and flips the state to
     * "interrupted" so it's reported only once. The rebuild stays resumable. Returns null if nothing was interrupted.
     */
    fun takeInterrupted(context: Context): String? {
        val s = read(context) ?: return null
        if (s.stage != "running") return null
        runCatching { stateFile(context).writeText(json.encodeToString(s.copy(stage = "interrupted"))) }
        return s.chat
    }

    class RebuildError(message: String) : Exception(message)

    /**
     * The real reason a rebuild failed, in plain words: the exception line and the file it names, not the end of a Java
     * stack trace (which only says where inside the tool it happened).
     */
    internal fun cause(log: String): String {
        val lines = log.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val real = lines.filter { !it.startsWith("at ") && !it.startsWith("...") }
        val exc = real.firstOrNull { Regex("""(Exception|Error)\b[:\s]|\berror:|\bW: |failed""", RegexOption.IGNORE_CASE).containsMatchIn(it) }
        val causedBy = real.lastOrNull { it.startsWith("Caused by:") }
        val file = (listOfNotNull(causedBy, exc) + real).joinToString(" ").take(6_000).split(Regex("""[\s:'"(),]+"""))
            .firstOrNull { '/' in it && Regex("""(^|/)(res|smali\w*|assets|root)/|AndroidManifest\.xml""").containsMatchIn(it) }
        val why = (causedBy ?: exc ?: real.lastOrNull() ?: "Rebuild failed.").replace(Regex("""^(Caused by: )?([\w$]+\.)+"""), "").take(300)
        val plain = when {
            Regex("(?i)xmlpull|xml|parse|unexpected|tag|attribute").containsMatchIn(why) -> "An edited XML file has a mistake the tool can't read"
            Regex("(?i)smali|dex|register|invoke|method").containsMatchIn(why) -> "An edited smali (code) file has a mistake"
            Regex("(?i)no such file|not found|FileNotFound|scanDirectory|directory").containsMatchIn(why) -> "A file or folder the rebuild needs is missing or in the wrong place"
            Regex("(?i)OutOfMemory|heap").containsMatchIn(why) -> "The phone ran out of memory during the rebuild"
            else -> "The rebuild tool reported an error"
        }
        // The rebuild helper ends a failure with one "ERROR: …" line saying which step broke; keep it in the message.
        val step = real.lastOrNull { it.startsWith("ERROR: ") }?.removePrefix("ERROR: ")?.take(300)
        return "$plain" + (file?.let { " (in $it)" } ?: "") + ". Tool's message: $why" + (step?.takeIf { it != why }?.let { " — $it" } ?: "")
    }

    /**
     * Rebuilds and signs [projectLinuxPath] (a decoded-project folder, or an already-built APK), returning the
     * finished signed APK copied into the app's cache. Progress lines are reported through [log].
     */
    suspend fun rebuildAndSign(
        context: Context,
        projectLinuxPath: String,
        log: (String) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        if (!Linux.installed(context)) throw RebuildError("The built-in Linux isn't installed yet. Open Settings → Linux and install it first.")
        // The rebuild tools are installed here, the first time, instead of stopping and asking you to do it yourself.
        val rea = File(Linux.rootfs(context), "opt/rea-android")
        val toolsThere = File(rea, "apktool.jar").length() > 0 &&
            File(rea, "APKEditor.jar").length() > 0 &&
            File(rea, "uber-apk-signer.jar").length() > 0 &&
            File(Linux.rootfs(context), "root/.arin/arin-rebuild.keystore").exists()
        if (!toolsThere) {
            log("Installing the rebuild tools (one time only)…")
            Linux.installAndroidTools(context, log)
        }
        // Always the newest helper, so a fix to it reaches phones that already have the tools.
        Linux.writeRebuildHelper(context)
        val cmd = "bash ${Linux.REBUILD_SIGN_SCRIPT} '${projectLinuxPath.replace("'", "'\\''")}'"
        // No output name is given: the helper names the APK after the app, so two apps never overwrite each other.
        var r = Linux.run(context, cmd, timeoutMs = 20 * 60_000L, onOutput = log)
        if (r.exitCode != 0 || r.error != null) {
            val combined = r.stderr + "\n" + r.stdout
            val repairableToolError = Regex(
                "(?i)(Invalid or corrupt jarfile|NoClassDefFoundError|Exec format error|cannot execute binary|is missing|isn't installed|No aapt2|command not found)"
            ).containsMatchIn(combined)
            if (repairableToolError) {
                log("Detected missing or broken rebuild tool — auto-downloading tools and retrying…")
                Linux.installAndroidTools(context, log)
                Linux.writeRebuildHelper(context)
                r = Linux.run(context, cmd, timeoutMs = 20 * 60_000L, onOutput = log)
            }
        }
        if (r.exitCode != 0 || r.error != null) {
            throw RebuildError(r.error ?: cause(r.stderr + "\n" + r.stdout))
        }
        // The helper prints the finished APK's Linux path on its last stdout line; else any APK path it printed; else the
        // newest APK made in the last minute — so a built APK is never missed.
        val printed = r.stdout.trim().lines().lastOrNull { it.isNotBlank() }?.trim()
        val builtInLinux = listOfNotNull(printed?.takeIf { it.endsWith(".apk", true) })
            .plus(com.arin.terminal.AdbGuard.printedApks(r.stdout + "\n" + r.stderr).reversed())
            .map { File(Linux.rootfs(context), it.removePrefix("/")) }
            .firstOrNull { it.isFile && it.length() > 0 }
            ?: com.arin.terminal.AdbGuard.newestApk(context)
            ?: throw RebuildError(if (printed == null) "Rebuild finished but produced no APK path." else "Couldn't find the rebuilt APK at $printed.")
        val outDir = File(context.cacheDir, "rebuilt-apks").apply { mkdirs() }
        val name = builtInLinux.name.ifBlank { "rebuilt-signed.apk" }
        val dest = File(outDir, name)
        builtInLinux.inputStream().use { input -> dest.outputStream().use { input.copyTo(it, 1 shl 16) } }
        dest
    }
}
