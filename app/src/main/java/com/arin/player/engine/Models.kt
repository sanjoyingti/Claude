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

/** A speech model made of several files. */
abstract class ModelPack(private val repo: String, private val folder: String, private val files: List<Pair<String, Long>>) {
    val progress = MutableStateFlow<Float?>(null)
    val error = MutableStateFlow<String?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    fun dir(ctx: Context) = File(ctx.applicationContext.filesDir, "models/$folder").apply { mkdirs() }

    fun isReady(ctx: Context): Boolean = dir(ctx).let { d -> files.all { (name, size) -> File(d, name).length() > size * 4 / 5 } }

    fun download(ctx: Context) {
        if (job?.isActive == true) return
        val d = dir(ctx)
        job = scope.launch {
            error.value = null
            progress.value = 0f
            try {
                val total = files.sumOf { it.second }.toFloat()
                var before = 0L
                for ((name, size) in files) {
                    val f = File(d, name)
                    if (f.length() <= size * 4 / 5) {
                        val done = fetch("$repo/$name", f, size) { n, _ -> progress.value = ((before + n) / total).coerceAtMost(0.99f) }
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

/** Meta's 1,600+ language model (Omnilingual ASR). */
object WorldModel : ModelPack(
    "https://huggingface.co/csukuangfj/sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12/resolve/main",
    "omnilingual", listOf("model.int8.onnx" to 364_904_448L, "tokens.txt" to 60_000L),
)

/** SenseVoice: writes a whole part down in one go instead of word by word, so it is many times faster than Whisper. */
object FastModel : ModelPack(
    "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main",
    "fast", listOf("model.int8.onnx" to 239_233_841L, "tokens.txt" to 315_894L),
) {
    val LANGUAGES = setOf("JA", "ZH", "KO", "YUE", "EN")
}

/** ReazonSpeech: Japanese only, learned from television, so it writes down everyday talk word by word. */
object JapaneseModel : ModelPack(
    "https://huggingface.co/reazon-research/reazonspeech-k2-v2/resolve/main", "japanese",
    listOf(
        "encoder-epoch-99-avg-1.int8.onnx" to 154_670_139L, "decoder-epoch-99-avg-1.int8.onnx" to 2_959_337L,
        "joiner-epoch-99-avg-1.int8.onnx" to 2_696_970L, "tokens.txt" to 45_754L,
    ),
) {
    const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
    const val DECODER = "decoder-epoch-99-avg-1.int8.onnx"
    const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"
}
