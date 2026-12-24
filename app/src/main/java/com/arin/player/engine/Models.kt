package com.arin.player.engine

import android.content.Context
import com.arin.player.data.LocalModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/** Downloads to "<name>.part" first, so a half file is never taken for a finished one. False = cancelled. */
private fun CoroutineScope.fetch(url: String, target: File, sizeGuess: Long, onProgress: (done: Long, total: Long) -> Unit): Boolean {
    val part = File(target.parentFile, "${target.name}.part")
    try {
        val client = http.newBuilder().callTimeout(0, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            check(r.isSuccessful) { "HTTP ${r.code}" }
            val body = r.body!!
            val total = body.contentLength().takeIf { it > 0 }
            var done = 0L
            body.byteStream().use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(262144)
                    while (isActive) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        onProgress(done, total ?: sizeGuess)
                    }
                }
            }
            if (!isActive) return false
            check(total == null || done == total) { "the download was cut off" }
        }
        target.delete()
        return part.renameTo(target)
    } finally {
        part.delete()
    }
}

/** The offline Whisper models. */
class ModelManager(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "models").apply { mkdirs() }

    fun file(m: LocalModel) = File(dir, m.file)
    fun isReady(m: LocalModel) = file(m).length() > 10_000_000

    fun download(m: LocalModel) {
        if (jobs[m]?.isActive == true) return
        jobs[m] = scope.launch {
            errors.update { it - m }
            progress.update { it + (m to 0f) }
            try {
                fetch(m.url, file(m), m.sizeMb * 1_048_576L) { done, total ->
                    progress.update { it + (m to (done.toFloat() / total).coerceAtMost(0.99f)) }
                }
            } catch (e: Exception) {
                if (isActive) errors.update { it + (m to (e.message ?: "Download failed")) }
            } finally {
                progress.update { it - m }
            }
        }
    }

    fun cancel(m: LocalModel) {
        jobs[m]?.cancel()
    }

    fun delete(m: LocalModel) {
        cancel(m)
        file(m).delete()
    }

    companion object {
        val progress = MutableStateFlow<Map<LocalModel, Float>>(emptyMap())
        val errors = MutableStateFlow<Map<LocalModel, String>>(emptyMap())
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val jobs = HashMap<LocalModel, Job>()
    }
}

/** Meta's 1,600+ language model (Omnilingual ASR). */
object WorldModel {
    private const val REPO =
        "https://huggingface.co/csukuangfj/sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12/resolve/main"
    private val FILES = listOf("model.int8.onnx" to 364_904_448L, "tokens.txt" to 200_000L)
    val progress = MutableStateFlow<Float?>(null)
    val error = MutableStateFlow<String?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    fun dir(ctx: Context) = File(ctx.applicationContext.filesDir, "models/omnilingual").apply { mkdirs() }

    fun isReady(ctx: Context): Boolean {
        val d = dir(ctx)
        return File(d, "model.int8.onnx").length() > 300_000_000 && File(d, "tokens.txt").length() > 1000
    }

    fun download(ctx: Context) {
        if (job?.isActive == true) return
        val d = dir(ctx)
        job = scope.launch {
            error.value = null
            progress.value = 0f
            try {
                val total = FILES.sumOf { it.second }.toFloat()
                var before = 0L
                for ((name, size) in FILES) {
                    val f = File(d, name)
                    if (f.length() <= size / 2) {
                        val done = fetch("$REPO/$name", f, size) { n, _ -> progress.value = ((before + n) / total).coerceAtMost(0.99f) }
                        if (!done) return@launch
                    }
                    before += size
                }
            } catch (e: Exception) {
                if (isActive) error.value = e.message ?: "Download failed"
            } finally {
                progress.value = null
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    fun delete(ctx: Context) {
        cancel()
        dir(ctx).listFiles()?.forEach { it.delete() }
    }
}
