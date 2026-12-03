package com.arin.builder

import android.content.ContentValues
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Every signed APK Arin builds, repacks or signs is copied to the phone's public
 * Download folder (/storage/emulated/0/Download/<app_name>_<YYYYMMDD_HHMMSS>.apk) the moment it exists, BEFORE any adb
 * or terminal install is tried, so a failing install can never lose it. Written through MediaStore.Downloads on
 * Android 10+ (no storage permission, no EACCES), finished with IS_PENDING = 0 and a media scan so it shows at once in
 * My Files → Downloads and in Virtual Master → Import → Files. The copy is checked (it exists and is not empty) before
 * Arin says "Saved to Downloads: <name>".
 */
object DownloadsExport {
    const val APK_MIME = "application/vnd.android.package-archive"

    /** A finished copy in Downloads: its real name there (Android may add " (1)"), size, address and path. */
    data class Saved(val name: String, val size: Long, val uri: Uri?, val path: String) {
        /** The line shown in the chat. */
        val line get() = "Saved to Downloads: $name"
    }

    /** Copies already made, so the same APK is never saved twice (key: path, size and time of the source file). */
    private val done = java.util.concurrent.ConcurrentHashMap<String, Saved>()

    private fun key(f: File) = f.absolutePath + "|" + f.length() + "|" + f.lastModified()

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_', '.', '-').take(60)

    /** The app's name for the file: its label from the APK, else the file name without signing suffixes. */
    fun nameOf(context: Context, apk: File): String {
        val label = runCatching {
            val pm = context.packageManager
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apk.absolutePath, 0)?.applicationInfo?.let { ai ->
                ai.sourceDir = apk.absolutePath
                ai.publicSourceDir = apk.absolutePath
                pm.getApplicationLabel(ai).toString()
            }
        }.getOrNull()
        val fromLabel = label?.let { safe(it) }.orEmpty()
        if (fromLabel.isNotEmpty() && !fromLabel.contains('.')) return fromLabel
        val stem = apk.nameWithoutExtension
            .replace(Regex("(?i)[-_.](aligned|signed|debugSigned|unsigned|rebuilt|release|debug|latest|phone-build)"), "")
        return safe(stem).ifEmpty { fromLabel.ifEmpty { "app" } }
    }

    /** The copy of [apk] already saved in this session, if any. */
    fun savedCopy(apk: File): Saved? = if (apk.isFile) done[key(apk)] else null

    /** [save] off the main thread. */
    suspend fun saveApk(context: Context, apk: File, appName: String? = null): Saved =
        withContext(Dispatchers.IO) { save(context, apk, appName) }

    /** [save] off the main thread, reporting a problem instead of throwing (the APK card's Save to Phone button). */
    suspend fun saveApkResult(context: Context, apk: File, fresh: Boolean = false): Result<Saved> =
        withContext(Dispatchers.IO) { runCatching { if (fresh) done.remove(key(apk)); save(context, apk) } }

    /** [save] that reports a problem instead of throwing (the caller says what happened in the chat). */
    fun trySave(context: Context, apk: File, appName: String? = null): Result<Saved> = runCatching { save(context, apk, appName) }

    /**
     * Saves [apk] to the public Download folder as <app_name>_<YYYYMMDD_HHMMSS>.apk and checks the copy. Blocking: call
     * it from a background thread. Throws with a plain reason when Android refuses or the copy is empty.
     */
    @Synchronized
    fun save(context: Context, apk: File, appName: String? = null, fileName: String? = null): Saved {
        if (!apk.isFile || apk.length() <= 0L) throw IOException("The APK is missing or empty (${apk.absolutePath}).")
        done[key(apk)]?.let { prev -> if (exists(context, prev)) return prev }
        // [fileName]: exactly the name the chat showed for this APK; otherwise <app_name>_<YYYYMMDD_HHMMSS>.apk.
        val name = fileName?.let { n -> safe(n.removeSuffix(".apk")).ifEmpty { "app" } + ".apk" }
            ?: (safe(appName ?: nameOf(context, apk)).ifEmpty { "app" } + "_" + stamp() + ".apk")
        val saved = if (Build.VERSION.SDK_INT >= 29) viaMediaStore(context, apk, name) else legacy(context, apk, name)
        if (saved.size <= 0L) throw IOException("Android saved ${saved.name} in Downloads, but the copy is empty.")
        // Shows it at once in file managers (My Files) and in other apps' file pickers (Virtual Master → Import → Files).
        runCatching { MediaScannerConnection.scanFile(context.applicationContext, arrayOf(saved.path), arrayOf(APK_MIME), null) }
        done[key(apk)] = saved
        return saved
    }

    @androidx.annotation.RequiresApi(29)
    private fun viaMediaStore(context: Context, apk: File, name: String): Saved {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android didn't let Arin create $name in Downloads.")
        try {
            val out = resolver.openOutputStream(uri, "w") ?: throw IOException("Android didn't open $name in Downloads for writing.")
            out.use { o -> apk.inputStream().use { it.copyTo(o, 1 shl 16) } }
            // Finished: visible to every app from now on.
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw if (e is IOException) e else IOException(e.message ?: "couldn't write $name", e)
        }
        // The real name (Android adds " (1)" when the name is taken) and the real size of the finished copy.
        val shown = runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: name
        val size = runCatching { resolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: -1L
        val path = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), shown).absolutePath
        return Saved(shown, size, uri, path)
    }

    @Suppress("DEPRECATION")
    private fun legacy(context: Context, apk: File, name: String): Saved {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        val out = File(dir, name)
        try {
            apk.inputStream().use { input -> out.outputStream().use { input.copyTo(it, 1 shl 16) } }
        } catch (e: Throwable) {
            runCatching { out.delete() }
            throw IOException("Android 9 and older need the storage permission to write to Downloads (${e.message}).", e)
        }
        return Saved(out.name, out.length(), Uri.fromFile(out), out.absolutePath)
    }

    private fun exists(context: Context, s: Saved): Boolean = runCatching {
        val u = s.uri
        if (u != null && u.scheme == "content") context.contentResolver.openFileDescriptor(u, "r")?.use { it.statSize > 0 } == true
        else File(s.path).length() > 0
    }.getOrDefault(false)

    // ---- Which Downloads copy belongs to which APK in the chat (kept across restarts, so its card shows the saved name) ----

    private const val PREFS = "arin-apk-saves"

    /** Goes up whenever a save is recorded, so every APK card showing that APK refreshes at once. */
    var recordedVersion by androidx.compose.runtime.mutableIntStateOf(0)

    /** Remembers that [apk] (the copy a chat card shows) was saved to Downloads as [s]. */
    fun record(c: Context, apk: File, s: Saved) {
        recordedVersion++
        runCatching {
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(apk.absolutePath, listOf(s.name, s.path, s.uri?.toString().orEmpty(), s.size.toString()).joinToString("\u0000"))
                .apply()
        }
    }

    /** The Downloads copy recorded for [apk], if any. */
    fun recorded(c: Context, apk: File): Saved? = runCatching {
        val v = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(apk.absolutePath, null) ?: return null
        val p = v.split('\u0000')
        Saved(p[0], p.getOrElse(3) { "-1" }.toLongOrNull() ?: -1L, p.getOrElse(2) { "" }.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }, p[1])
    }.getOrNull()

    /** "name (12.3 MB)". */
    fun describe(f: File): String = f.name + " (" + String.format(Locale.US, "%.1f MB", f.length() / 1_048_576.0) + ")"

    /**
     * Ask web on, an attached APK rebuilt: it's staged in Arin until the owner taps "Save to Phone (Downloads)" on its
     * card — how to get it onto the phone and install it.
     */
    fun manualInstallStaged(): String =
        "Tap Save to Phone (Downloads) on the APK card in the chat, then install it: open My Files → Downloads → tap the " +
            "APK → Install (if asked, allow \"Install unknown apps\" for My Files). In Virtual Master: Import → Files → Downloads."

    /** How to install a saved APK by hand (used when adb or the phone terminal can't). */
    fun manualInstall(s: Saved?): String {
        val n = s?.name ?: "the APK"
        return "Install it by hand: open My Files → Downloads → tap $n → Install (if asked, allow \"Install unknown apps\" for " +
            "My Files). In Virtual Master: Import → Files → Downloads → $n."
    }
}
