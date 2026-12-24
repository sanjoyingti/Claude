package com.arin.player.engine

import android.content.Context
import com.arin.player.data.LocalModel
import com.arin.player.data.Word
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** whisper.cpp, see app/src/main/cpp. */
object WhisperLib {
    init {
        System.loadLibrary("arinwhisper")
    }

    /** Finds the fastest version of the maths code for this phone's processor. */
    external fun loadBackends(libraryDir: String)
    external fun initContext(path: String, aheadsPreset: Int): Long
    external fun freeContext(ptr: Long)
    external fun transcribe(ptr: Long, samples: FloatArray, translate: Boolean, lang: String, attempt: Int): ByteArray?
}

/** Whisper on the phone. */
class LocalTranscriber(context: Context, private val modelFile: File, private val model: LocalModel) : Transcriber {
    override val id = "local"
    override val label = "offline"
    // Whisper listens in windows of 30 s; long silences inside one make it lose track of the time
    override val windowMs = 27_000L
    private val libraryDir = context.applicationInfo.nativeLibraryDir

    private suspend fun run(pcm: FloatArray, translate: Boolean, lang: String, attempt: Int): String =
        withContext(Dispatchers.Default) {
            lock.withLock {
                if (loadedPath != modelFile.path || ctx == 0L) {
                    if (ctx != 0L) WhisperLib.freeContext(ctx)
                    WhisperLib.loadBackends(libraryDir)
                    ctx = WhisperLib.initContext(modelFile.path, model.aheads)
                    loadedPath = modelFile.path
                    if (ctx == 0L) throw IOException("Couldn't load the offline model — try downloading it again")
                }
                val out = WhisperLib.transcribe(ctx, pcm, translate, lang, attempt)
                    ?: throw IOException("The offline model failed on this part")
                String(out, Charsets.UTF_8)
            }
        }

    override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult {
        val raw = run(atLeast(pcm), false, how.forceLang?.lowercase(Locale.ROOT) ?: "auto", how.attempt)
        val r = parseWhisper(raw, english = false)
        return if (how.forceLang != null) r.copy(lang = how.forceLang) else r
    }

    /** The Turbo model can't translate. */
    override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? =
        if (model == LocalModel.LARGE_TURBO) null else parseWhisper(run(atLeast(pcm), true, "auto", 0), english = true)

    companion object {
        private val lock = Mutex()
        private var ctx = 0L
        private var loadedPath: String? = null

        suspend fun release() = lock.withLock {
            if (ctx != 0L) WhisperLib.freeContext(ctx)
            ctx = 0L
            loadedPath = null
        }
    }
}

/** Whisper ignores audio that is shorter than a moment, so short pieces get silence behind them. */
private fun atLeast(pcm: FloatArray): FloatArray = if (pcm.size >= 2 * SAMPLE_RATE) pcm else pcm.copyOf(2 * SAMPLE_RATE)

/**
 * Reads the text the native code returns: the language, then per sentence
 * "S start end no_speech log_prob text" followed by its tokens "T time text" (tab separated).
 */
internal fun parseWhisper(raw: String, english: Boolean): ChunkResult {
    val rows = raw.split('\n')
    val lang = langCode(rows.firstOrNull().orEmpty())
    val textLang = if (english) "EN" else lang

    class Seg(val t0: Long, val t1: Long, val noSpeech: Float, val logProb: Float, val text: String) {
        val tokens = ArrayList<Pair<Long, String>>()
    }

    val segs = ArrayList<Seg>()
    for (row in rows.drop(1)) {
        val p = row.split('\t')
        if (p[0] == "S" && p.size >= 6) {
            segs += Seg(p[1].toLong(), p[2].toLong(), p[3].toFloatOrNull() ?: 0f, p[4].toFloatOrNull() ?: 0f, p.drop(5).joinToString("\t"))
        } else if (p[0] == "T" && p.size >= 3) {
            segs.lastOrNull()?.tokens?.add(p[1].toLong() to p.drop(2).joinToString("\t"))
        }
    }
    val noSpace = LineBuilder.isNoSpace(textLang)
    val lines = segs.flatMap { s ->
        val words = ArrayList<Word>()
        val cur = StringBuilder()
        var start = -1L
        fun flush(end: Long) {
            val t = cur.toString().trim()
            if (t.isNotEmpty()) words += Word(start, end.coerceIn(start + 80, start + 600 + 130L * t.length), t)
            cur.clear()
            start = -1
        }
        // the word times are exact, the sentence times can be seconds off
        var at = 0L
        for ((time, text) in s.tokens) {
            at = maxOf(at, time)
            if (cur.isNotEmpty() && (noSpace || text.startsWith(" "))) flush(at)
            if (start < 0) start = at
            cur.append(text)
        }
        flush(at + 250 + 60L * cur.length)
        LineBuilder.fromSegment(s.t0, s.t1, s.text, words, textLang, s.logProb, s.noSpeech)
            .map { if (english) it.copy(words = emptyList()) else it }
    }
    val conf = if (segs.isEmpty()) 0f else segs.map { it.logProb }.average().toFloat()
    return ChunkResult(lang, lines, conf)
}

/** 1,600+ languages on the phone; writes down the sounds in the language's own spelling. */
class WorldTranscriber(private val ctx: Context, private val languageCode: String?) : Transcriber {
    override val id = "world"
    override val label = "world languages"

    override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult = withContext(Dispatchers.Default) {
        lock.withLock {
            val r = recognizer ?: WorldModel.dir(ctx).let { d ->
                OfflineRecognizer(
                    config = OfflineRecognizerConfig(
                        modelConfig = OfflineModelConfig(
                            omnilingual = OfflineOmnilingualAsrCtcModelConfig(File(d, "model.int8.onnx").absolutePath),
                            tokens = File(d, "tokens.txt").absolutePath,
                            numThreads = 4,
                            provider = "cpu",
                        ),
                        decodingMethod = "greedy_search",
                    ),
                )
            }.also { recognizer = it }
            val stream = r.createStream()
            try {
                stream.acceptWaveform(pcm, SAMPLE_RATE)
                r.decode(stream)
                val result = r.getResult(stream)
                val lang = how.forceLang ?: languageCode ?: ""
                val end = pcm.durationMs()
                val words = toWords(result.tokens, result.timestamps, end)
                val lines = if (words.isNotEmpty()) LineBuilder.fromWords(words, lang)
                else listOfNotNull(result.text.trim().takeIf { it.isNotEmpty() }?.let { Line(0, end, it) })
                ChunkResult(lang, lines)
            } finally {
                stream.release()
            }
        }
    }

    override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? = null

    companion object {
        private val lock = Mutex()
        private var recognizer: OfflineRecognizer? = null

        internal fun toWords(tokens: Array<String>, times: FloatArray, endMs: Long): List<Word> {
            val out = ArrayList<Word>()
            val cur = StringBuilder()
            var start = -1L
            var last = 0L
            fun flush(end: Long) {
                val t = cur.toString().trim()
                if (t.isNotEmpty() && start >= 0) out += Word(start, maxOf(start + 80, end), t)
                cur.clear()
                start = -1
            }
            tokens.forEachIndexed { i, tok ->
                val at = ((times.getOrNull(i) ?: 0f) * 1000).toLong()
                if (tok == "|" || tok.startsWith("▁") || tok.startsWith(" ")) {
                    flush(minOf(at, last + 600))
                    val rest = tok.trimStart('▁', ' ', '|')
                    if (rest.isNotEmpty()) {
                        start = at
                        cur.append(rest)
                    }
                } else {
                    if (start < 0) start = at
                    cur.append(tok)
                }
                last = at
            }
            flush(maxOf(last + 300, minOf(endMs, last + 800)))
            return out
        }
    }
}

/** Google's free offline translator; each language's pack downloads once. */
class MlKitTranslator(private val langCode: String) : LineTranslator {
    override suspend fun toEnglish(lines: List<String>, language: String): List<String> {
        val tag = when (langCode.uppercase(Locale.ROOT)) {
            "YUE" -> "zh"
            "NN" -> "no"
            else -> langCode.lowercase(Locale.ROOT)
        }
        val source = TranslateLanguage.fromLanguageTag(tag) ?: throw IOException("No offline translator for $language")
        val client = lock.withLock {
            clients.getOrPut(source) {
                Translation.getClient(
                    TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(TranslateLanguage.ENGLISH).build(),
                )
            }
        }
        // Without a connection this would wait for ever
        if ((notNow[source] ?: 0) > System.currentTimeMillis()) throw IOException("The language pack isn't there yet")
        val ready = withTimeoutOrNull(if (source in ready) 10_000L else 40_000L) {
            client.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            true
        }
        if (ready == null) {
            notNow[source] = System.currentTimeMillis() + 60_000
            throw IOException("The language pack isn't there yet")
        }
        Companion.ready += source
        return lines.map { client.translate(it).await().trim() }
    }

    private companion object {
        val lock = Mutex()
        val clients = HashMap<String, Translator>()
        val ready: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val notNow = ConcurrentHashMap<String, Long>()
    }
}

/** Finds speech with the small Silero model that ships inside the app. */
class SileroDetector(context: Context) : SpeechDetector {
    private val assets = context.applicationContext.assets
    private var vad: Vad? = null
    private var broken = false

    @Synchronized
    override fun probabilities(pcm: FloatArray): FloatArray? {
        if (broken) return null
        return runCatching {
            val v = vad ?: Vad(
                assets,
                VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = "silero_vad.onnx"), sampleRate = SAMPLE_RATE),
            ).also { vad = it }
            v.reset()
            val window = 512
            FloatArray(pcm.size / window) { v.compute(pcm.copyOfRange(it * window, (it + 1) * window)) }
        }.onFailure { broken = true }.getOrNull()
    }

    @Synchronized
    fun release() {
        runCatching { vad?.release() }
        vad = null
    }
}
