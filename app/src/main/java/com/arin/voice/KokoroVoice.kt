package com.arin.voice

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Arin's natural female voice (owner's request, 2026-12-08): Kokoro (af_heart), a human-sounding neural voice that runs on
 * the phone itself with sherpa-onnx — free, no key, no internet needed once downloaded, and no robotic phone voice.
 * The voice model (~130 MB) downloads once the first time voice mode opens; until then the phone's voice is used.
 */
object KokoroVoice {
    private const val NAME = "kokoro-int8-multi-lang-v1_0"
    private const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$NAME.tar.bz2"
    /** af_heart: Kokoro's warmest, most natural female voice. */
    private const val FEMALE_SPEAKER = 3

    /** What the voice download is doing, shown on the voice screen ("" when ready or idle). */
    var status by mutableStateOf("")
        private set

    /** Download progress 0..1 while downloading, -1 otherwise (for the Settings progress bar). */
    var progress by mutableStateOf(-1f)
        private set
    /** True while the voice is downloading or unpacking. */
    var busy by mutableStateOf(false)
        private set

    private val lock = Any()
    private var tts: OfflineTts? = null
    @Volatile private var downloading = false

    private fun root(ctx: Context) = File(ctx.filesDir, "voices")
    private fun dir(ctx: Context) = File(root(ctx), NAME)
    private fun marker(ctx: Context) = File(dir(ctx), ".ready")

    fun isReady(ctx: Context): Boolean = marker(ctx).exists()

    /** Starts the one-time download (in the background) if the voice isn't on the phone yet, and warms the voice up. */
    fun ensure(ctx: Context) {
        val app = ctx.applicationContext
        if (isReady(app)) {
            Thread { runCatching { engine(app) } }.apply { name = "arin-voice-warm" }.start()
            return
        }
        if (downloading) return
        downloading = true
        busy = true
        progress = 0f
        Thread {
            try {
                download(app)
                runCatching { engine(app) }
                status = ""
            } catch (e: Exception) {
                status = "Natural voice download failed (${e.message ?: "network"}). It will retry next time."
            } finally {
                downloading = false
                busy = false
                progress = -1f
            }
        }.apply { name = "arin-voice-download" }.start()
    }

    private fun download(ctx: Context) {
        val root = root(ctx).apply { mkdirs() }
        val tmp = File(root, "$NAME.tar.bz2.part")
        status = "Downloading natural voice…"
        val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
        http.newCall(Request.Builder().url(URL).build()).execute().use { r ->
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
            val body = r.body ?: throw IllegalStateException("empty download")
            val total = body.contentLength()
            var done = 0L
            var lastPct = -1
            tmp.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt()
                            if (pct != lastPct) { lastPct = pct; progress = pct / 100f; status = "Downloading natural voice… $pct%" }
                        }
                    }
                }
            }
        }
        progress = 1f
        status = "Unpacking natural voice…"
        val target = dir(ctx)
        target.deleteRecursively()
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(tmp.inputStream(), 256 * 1024))).use { tar ->
            val rootPath = root.canonicalPath + File.separator
            while (true) {
                val e = tar.nextEntry ?: break
                val f = File(root, e.name)
                if (!f.canonicalPath.startsWith(rootPath)) continue // never outside the voices folder
                if (e.isDirectory) { f.mkdirs(); continue }
                f.parentFile?.mkdirs()
                f.outputStream().use { tar.copyTo(it) }
            }
        }
        tmp.delete()
        if (!File(target, "model.int8.onnx").exists()) throw IllegalStateException("voice files missing")
        marker(ctx).writeText("ok")
    }

    private fun engine(ctx: Context): OfflineTts? = synchronized(lock) {
        tts?.let { return it }
        if (!isReady(ctx)) return null
        val d = dir(ctx).absolutePath
        val kokoro = OfflineTtsKokoroModelConfig().apply {
            model = "$d/model.int8.onnx"
            voices = "$d/voices.bin"
            tokens = "$d/tokens.txt"
            dataDir = "$d/espeak-ng-data"
            lexicon = "$d/lexicon-us-en.txt,$d/lexicon-zh.txt"
            dictDir = "$d/dict"
        }
        val model = OfflineTtsModelConfig().apply {
            this.kokoro = kokoro
            numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
            debug = false
            provider = "cpu"
        }
        val cfg = OfflineTtsConfig().apply { this.model = model }
        OfflineTts(null, cfg).also { tts = it }
    }

    /** Speaks [text] in the female voice and returns it as WAV audio, or null when the voice isn't ready yet. */
    fun synth(ctx: Context, text: String, speed: Float): ByteArray? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        val engine = runCatching { engine(ctx.applicationContext) }.getOrNull() ?: return null
        val audio = synchronized(lock) { runCatching { engine.generate(clean, FEMALE_SPEAKER, speed.coerceIn(0.7f, 1.5f)) }.getOrNull() } ?: return null
        if (audio.samples.isEmpty()) return null
        return wav(audio.samples, audio.sampleRate)
    }

    private fun wav(samples: FloatArray, rate: Int): ByteArray {
        val dataLen = samples.size * 2
        val out = ByteArrayOutputStream(44 + dataLen)
        fun i32(v: Int) { out.write(v and 0xFF); out.write(v shr 8 and 0xFF); out.write(v shr 16 and 0xFF); out.write(v shr 24 and 0xFF) }
        fun i16(v: Int) { out.write(v and 0xFF); out.write(v shr 8 and 0xFF) }
        out.write("RIFF".toByteArray()); i32(36 + dataLen); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(dataLen)
        for (s in samples) i16((s.coerceIn(-1f, 1f) * 32767f).toInt())
        return out.toByteArray()
    }
}
