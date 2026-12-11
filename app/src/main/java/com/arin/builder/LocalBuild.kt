package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import com.arin.terminal.Linux
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Compiles a project into an APK in the built-in Linux (JDK, Gradle, Android SDK installed from
 * Settings → Linux). Build mode uses it to check and fix each version on the phone before GitHub:
 * errors come back in seconds or minutes instead of a GitHub round trip.
 */
object LocalBuild {

    sealed class Outcome {
        /**
         * Compiled. [apkPath] is a copy in the phone's public Download folder named [savedName] (or, when Android
         * refused that, in app storage, with [savedError] saying why).
         */
        data class Ok(
            val apkPath: String,
            val size: Long,
            val installFile: File? = null,
            val savedName: String? = null,
            val savedError: String? = null,
        ) : Outcome() {
            /** "Saved to Downloads: <name>", or why it couldn't be. */
            val savedLine get() = savedName?.let { "Saved to Downloads: $it" } ?: "Couldn't save it to Downloads (${savedError.orEmpty()}); it's at $apkPath"
        }
        /** The code didn't compile; [log] holds the errors. */
        data class Errors(val log: String) : Outcome()
        /** The phone couldn't run the build (memory, download, tools); GitHub builds it instead. */
        data class Skipped(val reason: String) : Outcome()
    }

    fun available(context: Context?): Boolean = context != null && Linux.androidBuildReady(context)

    private fun dir(context: Context, slug: String) = File(Linux.rootfs(context), "root/projects/$slug")

    /** Whether a full copy of this project is already on the phone. */
    fun hasCopy(context: Context, slug: String) = File(dir(context, slug), "settings.gradle.kts").exists()

    /** Writes (or, for null, deletes) project files in the phone copy. */
    suspend fun write(context: Context, slug: String, files: Map<String, ByteArray?>) = withContext(Dispatchers.IO) {
        val root = dir(context, slug).apply { mkdirs() }
        files.forEach { (path, bytes) ->
            val f = File(root, path)
            if (!f.canonicalPath.startsWith(root.canonicalPath)) return@forEach
            if (bytes == null) f.delete() else {
                f.parentFile?.mkdirs()
                f.writeBytes(bytes)
            }
        }
    }

    suspend fun writeFiles(context: Context, slug: String, files: Map<String, File>) = withContext(Dispatchers.IO) {
        val root = dir(context, slug).apply { mkdirs() }
        files.forEach { (path, src) ->
            val f = File(root, path)
            if (!f.canonicalPath.startsWith(root.canonicalPath) || !src.exists()) return@forEach
            f.parentFile?.mkdirs()
            src.copyTo(f, overwrite = true)
        }
    }

    private val codeError = Regex("""(^e: |error:|Unresolved reference|AAPT|resource .* not found|Android resource linking failed|Manifest merger failed|Compilation error)""", RegexOption.IGNORE_CASE)
    private val envError = Regex("""(OutOfMemoryError|Java heap space|Could not resolve|Could not GET|Could not download|UnknownHost|timed out|Connection reset|daemon disappeared|Killed|Bad system call|cannot execute binary|Exec format error|No such file or directory: .*aapt2|SDK location not found|licen[cs]e)""", RegexOption.IGNORE_CASE)

    private val autoRepairError = Regex(
        "(?i)(ARIN_TOOLS_MISSING|Missing build tools|Exec format error|cannot execute binary|No such file or directory: .*aapt2|SDK location not found|licen[cs]e|arin-build:.*not found|No Gradle)"
    )

    /** Runs the build and sorts the result into compiled / code errors / couldn't build here. */
    suspend fun build(context: Context, slug: String, appName: String, onLine: (String) -> Unit): Outcome {
        val arinBuild = File(Linux.rootfs(context), "usr/local/bin/arin-build")
        // Also when an older arin-build is there: the new one picks the right Java and installs missing tools itself.
        if (!arinBuild.exists() || !Linux.androidBuildReady(context)) {
            onLine("Installing missing Android build tools automatically…")
            Linux.installAndroidBuild(context, onLine)
        }
        var r = Linux.run(context, "arin-build /root/projects/$slug", timeoutMs = 40 * 60_000L) { line ->
            if (line.startsWith("> Task") || line.startsWith("BUILD") || line.startsWith("Auto-installing") || line.startsWith("Installing Android SDK")) {
                onLine(line.take(120))
            }
        }
        if (r.exitCode != 0 && r.error == null && autoRepairError.containsMatchIn(r.combined())) {
            onLine("Build tool issue detected — downloading/repairing build tools and retrying…")
            Linux.installAndroidBuild(context, onLine)
            r = Linux.run(context, "arin-build /root/projects/$slug", timeoutMs = 40 * 60_000L) { line ->
                if (line.startsWith("> Task") || line.startsWith("BUILD")) onLine(line.take(120))
            }
        }
        val out = r.combined()
        if (r.exitCode == 0) {
            val path = Regex("""ARIN_APK=(\S+)""").find(out)?.groupValues?.get(1)
            val apk = path?.let { File(Linux.rootfs(context), it.removePrefix("/")) }
            if (apk == null || !apk.exists()) return Outcome.Skipped("The build said it worked, but no APK was found.")
            return withContext(Dispatchers.IO) { save(context, apk, appName) }
        }
        if (r.error != null) return Outcome.Skipped(r.error)
        // Owner's request (2026-12-04): a build that never reached Gradle (tools still missing, setup output only) is a
        // problem with this phone's build tools, never with the app's code — so no model is asked to "fix" the code.
        out.lines().firstOrNull { it.startsWith("Flutter apps can't be compiled") }?.let { return Outcome.Skipped(it.trim()) }
        if (out.contains("ARIN_TOOLS_MISSING") || out.contains("Missing build tools") ||
            !Regex("""(?m)^> Task |BUILD FAILED|^e: |FAILURE: """).containsMatchIn(out)) {
            val why = out.lines().firstOrNull { it.contains("ARIN_TOOLS_MISSING") }?.substringAfter("ARIN_TOOLS_MISSING:")?.trim()
                ?: out.lines().lastOrNull { it.isNotBlank() && !it.startsWith("Auto-installing") && !it.startsWith("Downloading") }?.trim()
                ?: "the build tools didn't start"
            return Outcome.Skipped("This phone's Android build tools aren't ready (${why.take(160)}) — not a problem in the app's code")
        }
        val errors = GitHubClient.extractErrors(out.substringAfter("---- errors ----", out).lines())
            .ifBlank { out.lines().filter { it.isNotBlank() }.takeLast(30).joinToString("\n") }
        return if (codeError.containsMatchIn(errors) && !envError.containsMatchIn(errors.lines().take(6).joinToString("\n"))) {
            Outcome.Errors(errors.take(6_000))
        } else {
            Outcome.Skipped(errors.lines().firstOrNull { it.isNotBlank() && !it.startsWith("*") }?.take(200) ?: "Unknown problem")
        }
    }

    /** Zips the project's source (without build output) into Download/Arin. Returns where it went. */
    suspend fun saveSourceZip(context: Context, slug: String, appName: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val root = dir(context, slug)
            val tmp = File(context.cacheDir, "$slug-source.zip")
            val skip = Regex("""(^|/)(build|\.gradle|\.kotlin|\.idea|\.cxx)(/|$)""")
            java.util.zip.ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
                root.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.relativeTo(root).path.replace('\\', '/')
                    if (skip.containsMatchIn(rel) || rel == "local.properties" || rel == "build.log") return@forEach
                    zip.putNextEntry(java.util.zip.ZipEntry("$slug/$rel"))
                    f.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            val out = saveToDownloads(context, tmp, safeName(appName) + "-source.zip", "application/zip")
            tmp.delete()
            out
        }.getOrNull()
    }

    private fun safeName(appName: String) = appName.replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifEmpty { "app" }

    private fun saveToDownloads(context: Context, src: File, name: String, mime: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/Arin")
            }
            val uri = runCatching { context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) }.getOrNull()
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                return "/storage/emulated/0/Download/Arin/$name"
            }
        }
        val f = File(context.getExternalFilesDir(null), name)
        src.copyTo(f, overwrite = true)
        return f.absolutePath
    }

    /**
     * Saves the signed APK to the public Download folder (<app_name>_<YYYYMMDD_HHMMSS>.apk) right away — before any
     * install or test is tried — and keeps a private copy Android's installer can open.
     */
    private fun save(context: Context, apk: File, appName: String): Outcome {
        val name = safeName(appName) + "-phone-build.apk"
        // A private copy Android's installer can open (shared through Arin's file provider).
        val installFile = runCatching { File(File(context.cacheDir, "apks").apply { mkdirs() }, name).also { apk.copyTo(it, overwrite = true) } }.getOrNull()
        val saved = DownloadsExport.trySave(context, apk, appName)
        saved.getOrNull()?.let { return Outcome.Ok(it.path, apk.length(), installFile, it.name) }
        // Downloads refused it: keep it in Arin's own storage and say why.
        val f = File(context.getExternalFilesDir(null), name)
        apk.copyTo(f, overwrite = true)
        return Outcome.Ok(f.absolutePath, apk.length(), installFile, savedError = saved.exceptionOrNull()?.message ?: "unknown reason")
    }
}
