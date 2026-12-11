package com.arin.builder

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException

/**
 * The owner's rule for a modified APK: FIRST it's saved to the phone's Download folder; only when that fails, it's
 * uploaded to a free file-hosting website and the owner gets the download link. Tries catbox.moe (kept), then
 * tmpfiles.org (kept about an hour). Anyone with the link can download the file.
 */
object ApkUpload {
    private val apkType = DownloadsExport.APK_MIME.toMediaType()

    /** Uploads [apk]; the download link, or every site's error. */
    suspend fun upload(apk: File): Result<String> = withContext(Dispatchers.IO) {
        if (!apk.isFile || apk.length() <= 0L) return@withContext Result.failure(IOException("The APK is missing or empty."))
        val errors = mutableListOf<String>()
        catbox(apk).onSuccess { return@withContext Result.success(it) }.onFailure { errors += "catbox.moe: ${it.message}" }
        tmpfiles(apk).onSuccess { return@withContext Result.success(it) }.onFailure { errors += "tmpfiles.org: ${it.message}" }
        Result.failure(IOException(errors.joinToString("; ")))
    }

    private fun catbox(apk: File): Result<String> = runCatching {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("reqtype", "fileupload")
            .addFormDataPart("fileToUpload", apk.name, apk.asRequestBody(apkType))
            .build()
        Http.client.newCall(Request.Builder().url("https://catbox.moe/user/api.php").post(body).build()).execute().use { r ->
            val text = r.body?.string().orEmpty().trim()
            if (!r.isSuccessful || !text.startsWith("https://")) throw IOException("HTTP ${r.code} ${text.take(120)}")
            text
        }
    }

    private fun tmpfiles(apk: File): Result<String> = runCatching {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", apk.name, apk.asRequestBody(apkType))
            .build()
        Http.client.newCall(Request.Builder().url("https://tmpfiles.org/api/v1/upload").post(body).build()).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val url = Regex(""""url"\s*:\s*"(https?:[^"]+)"""").find(text)?.groupValues?.get(1)?.replace("\\/", "/")
            if (!r.isSuccessful || url == null) throw IOException("HTTP ${r.code} ${text.take(120)}")
            // The page link → the direct download link.
            url.replace("://tmpfiles.org/", "://tmpfiles.org/dl/").replaceFirst("http://", "https://")
        }
    }

    /**
     * Second option after a failed save: uploads [apk] and returns the chat text — the download link, or (if every site
     * failed too) both errors. [saveError] is Android's exact reason the save failed.
     */
    suspend fun fallbackText(apk: File, saveError: String): String {
        val up = upload(apk)
        return up.getOrNull()?.let { url ->
            "⚠️ **Couldn't save ${apk.name} to your Download folder:** $saveError\n\n🔗 **Uploaded instead — download it here:** $url\n" +
                "(Anyone with this link can download the APK.)"
        } ?: ("⚠️ **Couldn't save ${apk.name} to your Download folder:** $saveError\n\n" +
            "⚠️ **Uploading it failed too:** ${up.exceptionOrNull()?.message}. Tap **Save to Phone (Downloads)** or **Share** on its card.")
    }
}
