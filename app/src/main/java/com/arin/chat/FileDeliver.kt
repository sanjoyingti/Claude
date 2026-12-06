package com.arin.chat

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException

/**
 * Hands a file the model made (any format: .glb, .png, .mp4, .pdf…) to the person: copies it to the phone's
 * Download/Arin folder (owner's rule, 2026-12-06: make what was asked, in the format asked).
 */
object FileDeliver {
    /** Copies [path] (a path in Arin's Linux, or a phone path) to Download/Arin. Returns the saved name. Blocking. */
    fun save(c: Context, path: String): Result<String> = runCatching {
        val f = locate(c, path) ?: throw IOException("the file isn't there ($path)")
        if (f.length() <= 0L) throw IOException("the file is empty")
        val name = f.name
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Arin")
            }
            val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Android refused to create the file in Downloads")
            c.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
                ?: throw IOException("Android refused to write the file in Downloads")
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Arin").apply { mkdirs() }
            val out = File(dir, name)
            f.copyTo(out, overwrite = true)
            runCatching { MediaScannerConnection.scanFile(c, arrayOf(out.path), arrayOf(mime), null) }
        }
        name
    }

    /** A Linux path (/root/…, ~/…) inside Arin's Linux, or a phone path as it is. */
    private fun locate(c: Context, path: String): File? {
        val p = path.trim().trim('"', '\'').let { if (it.startsWith("~/")) "/root/" + it.removePrefix("~/") else it }
        val candidates = buildList {
            if (com.arin.terminal.Linux.installed(c)) add(File(com.arin.terminal.Linux.rootfs(c), p.removePrefix("/")))
            add(File(p))
        }
        return candidates.firstOrNull { it.isFile }
    }
}
