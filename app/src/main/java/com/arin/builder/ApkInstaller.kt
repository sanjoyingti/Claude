package com.arin.builder

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

/** Downloads a built APK inside the app, checks it's a real APK, keeps a copy in Downloads, and opens the installer. */
object ApkInstaller {

    /** Size in bytes if [url] really serves a file, else null. */
    suspend fun check(url: String): Long? = withContext(Dispatchers.IO) {
        runCatching {
            Http.client.newCall(Request.Builder().url(url).head().build()).execute().use { r ->
                if (!r.isSuccessful) null else (r.header("Content-Length")?.toLongOrNull() ?: 0L).takeIf { it > 0 }
            }
        }.getOrNull()
    }

    suspend fun download(context: Context, url: String, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "apks").apply { mkdirs() }
        val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "app.apk" }
        val out = File(dir, name)
        Http.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("Download failed (HTTP ${r.code}). The build may still be publishing — try again in a minute.")
            val body = r.body ?: throw IllegalStateException("Download failed (empty).")
            val total = body.contentLength()
            body.byteStream().use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(1 shl 16)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        if (total > 0) onProgress(done.toFloat() / total)
                        com.arin.selffix.InstallProgress.bytes(name, done, total)
                    }
                }
            }
        }
        // A real APK is a zip file starting with "PK" and containing AndroidManifest.xml.
        val ok = out.length() > 1000 && out.inputStream().use { val h = ByteArray(2); it.read(h) == 2 && h[0] == 'P'.code.toByte() && h[1] == 'K'.code.toByte() } &&
            runCatching { java.util.zip.ZipFile(out).use { z -> z.getEntry("AndroidManifest.xml") != null } }.getOrDefault(false)
        if (!ok) {
            out.delete()
            throw IllegalStateException("The downloaded file isn't a valid APK. Try again, or open the link in the browser.")
        }
        saveCopy(context, out)
        out
    }

    /**
     * Keeps a copy in the public Download folder (<app_name>_<YYYYMMDD_HHMMSS>.apk, MediaStore, media-scanned) so you can
     * install, share or import it later (My Files → Downloads, Virtual Master → Import → Files).
     */
    private fun saveCopy(context: Context, apk: File) {
        saveResults[apk.absolutePath] = DownloadsExport.trySave(context, apk)
    }

    /** How saving each downloaded APK to Downloads went (by its path here): the saved copy, or the exact error. */
    val saveResults = java.util.concurrent.ConcurrentHashMap<String, Result<DownloadsExport.Saved>>()

    /** Opens Android's install screen for [apk]. */
    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** Opens Android's install screen for an APK saved in the Download folder (its MediaStore address). */
    fun install(context: Context, uri: android.net.Uri) {
        context.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Shares an APK saved in the Download folder (its MediaStore address). */
    fun share(context: Context, uri: android.net.Uri) {
        val intent = Intent(Intent.ACTION_SEND)
            .setType("application/vnd.android.package-archive")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "Share APK").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Share the APK to another app (WhatsApp, Drive, a file manager…), so the owner can send it or save it anywhere. */
    fun share(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", apk)
        val intent = Intent(Intent.ACTION_SEND)
            .setType("application/vnd.android.package-archive")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "Share APK").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Copy an APK into the app's shareable cache (so FileProvider can serve it) and return that copy. */
    fun toShareable(context: Context, apk: File): File = runCatching {
        // Persistent (files dir, not cache) so the chat's Install/Share keeps working later, even if the pop-up was missed
        // or Android cleared the cache.
        val dir = File(context.filesDir, "shared-apks").apply { mkdirs() }
        val out = File(dir, apk.name)
        if (apk.absolutePath != out.absolutePath) apk.copyTo(out, overwrite = true)
        out
    }.getOrDefault(apk)
}
