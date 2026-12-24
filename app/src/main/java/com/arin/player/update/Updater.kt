package com.arin.player.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.arin.player.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class UpdateInfo(val versionCode: Int, val name: String, val notes: String, val apkUrl: String, val sizeBytes: Long)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val progress: Float, val doneBytes: Long) : UpdateState
    data class ReadyToInstall(val info: UpdateInfo, val file: File) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Looks at one fixed GitHub release ([BuildConfig.UPDATE_TAG]) that always holds the newest Arin player, because the
 * repository also holds releases of other apps. The release title ends with the version code, e.g. "Arin player 1.15 · 15".
 */
object Updater {
    private const val RELEASE_API =
        "https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/tags/${BuildConfig.UPDATE_TAG}"
    val state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val currentName: String get() = BuildConfig.VERSION_NAME
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).build()
    private var job: Job? = null
    private var dismissedVersion = -1

    fun check(silent: Boolean) {
        if (job?.isActive == true) return
        job = scope.launch {
            if (!silent) state.value = UpdateState.Checking
            try {
                val request = Request.Builder().url(RELEASE_API).header("Accept", "application/vnd.github+json").build()
                val info = http.newCall(request).execute().use { r ->
                    check(r.isSuccessful) { "GitHub returned ${r.code}" }
                    parse(r.body!!.string())
                }
                state.value = when {
                    info == null || info.versionCode <= BuildConfig.VERSION_CODE ->
                        if (silent) UpdateState.Idle else UpdateState.UpToDate
                    silent && info.versionCode == dismissedVersion -> UpdateState.Idle
                    else -> UpdateState.Available(info)
                }
            } catch (e: Exception) {
                state.value = if (silent) UpdateState.Idle
                else UpdateState.Failed("Couldn't check for updates: ${e.message ?: "no connection"}")
            }
        }
    }

    fun download(context: Context, info: UpdateInfo) {
        if (job?.isActive == true && state.value is UpdateState.Downloading) return
        val app = context.applicationContext
        val dir = File(app.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "ArinPlayer-${info.versionCode}.apk")
        job = scope.launch {
            dir.listFiles()?.filter { it != target }?.forEach { it.delete() }
            if (target.exists() && info.sizeBytes > 0 && target.length() == info.sizeBytes) {
                state.value = UpdateState.ReadyToInstall(info, target)
                return@launch
            }
            val part = File(dir, "${target.name}.part")
            try {
                state.value = UpdateState.Downloading(info, 0f, 0)
                http.newCall(Request.Builder().url(info.apkUrl).build()).execute().use { r ->
                    check(r.isSuccessful) { "HTTP ${r.code}" }
                    val body = r.body!!
                    val total = body.contentLength().takeIf { it > 0 } ?: info.sizeBytes
                    body.byteStream().use { input ->
                        FileOutputStream(part).use { out ->
                            val buf = ByteArray(131072)
                            var done = 0L
                            var shown = 0L
                            while (isActive) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (done - shown > 262144 || done == total) {
                                    shown = done
                                    val p = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                                    state.value = UpdateState.Downloading(info, p, done)
                                }
                            }
                        }
                    }
                }
                if (!isActive) {
                    part.delete()
                    return@launch
                }
                target.delete()
                part.renameTo(target)
                state.value = UpdateState.ReadyToInstall(info, target)
                install(app, target)
            } catch (e: Exception) {
                part.delete()
                state.value = if (isActive) UpdateState.Failed("Download failed: ${e.message ?: "connection lost"}")
                else UpdateState.Available(info)
            }
        }
    }

    fun cancel(info: UpdateInfo) {
        job?.cancel()
        state.value = UpdateState.Available(info)
    }

    fun dismiss() {
        (state.value as? UpdateState.Available)?.let { dismissedVersion = it.info.versionCode }
        if (state.value !is UpdateState.Downloading) state.value = UpdateState.Idle
    }

    fun install(context: Context, file: File) {
        val app = context.applicationContext
        val intent = if (!app.packageManager.canRequestPackageInstalls()) {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
        } else {
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(
                    FileProvider.getUriForFile(app, "${app.packageName}.updates", file),
                    "application/vnd.android.package-archive",
                )
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun parse(json: String): UpdateInfo? {
        val o = JSONObject(json)
        val name = o.optString("name")
        val code = Regex("(\\d+)$").find(name.trim())?.value?.toIntOrNull() ?: return null
        val assets = o.optJSONArray("assets") ?: return null
        val apk = (0 until assets.length()).map(assets::getJSONObject)
            .firstOrNull { it.optString("name").endsWith(".apk") } ?: return null
        return UpdateInfo(
            code, name.substringBefore(" · ").ifBlank { "Build $code" }, o.optString("body").trim(),
            apk.getString("browser_download_url"), apk.optLong("size"),
        )
    }
}
