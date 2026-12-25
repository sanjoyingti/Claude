package com.arin.player.engine

import android.content.Context
import com.arin.player.data.LocalModel
import com.arin.player.data.Word
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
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
    /** "ja\t0.97", or null. */
    external fun language(ptr: Long, samples: FloatArray): String?
    external fun freeContext(ptr: Long)
    external fun transcribe(ptr: Long, samples: FloatArray, translate: Boolean, lang: String, attempt: Int): ByteArray?
}

/** Whisper on the phone. */
class LocalTranscriber(private val modelFile: File, private val model: LocalModel) : Transcriber {
    override val id = "local"
    override val label = "offline"
    // Whisper listens in windows of 30 s; long silences inside one make it lose track of the time
    override val windowMs = 27_000L

    private suspend fun run(pcm: FloatArray, translate: Boolean, lang: String, attempt: Int): String =
        withContext(Dispatchers.IO) { Speech.whisper(modelFile, model.aheads, pcm, translate, lang, attempt) }

    /** Which language is spoken, and how sure that is. */
    suspend fun language(pcm: FloatArray): Pair<String, Float>? =
        withContext(Dispatchers.IO) { Speech.whisperLanguage(modelFile, model.aheads, atLeast(pcm)) }
            ?.split('\t')?.let { langCode(it[0]) to (it.getOrNull(1)?.toFloatOrNull() ?: 0f) }

    override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult {
        val raw = run(atLeast(pcm), false, how.forceLang?.lowercase(Locale.ROOT) ?: "auto", how.attempt)
        val r = parseWhisper(raw, english = false)
        return if (how.forceLang != null) r.copy(lang = how.forceLang) else r
    }

    /** The Turbo model can't translate. */
    override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? =
        if (model == LocalModel.LARGE_TURBO) null else parseWhisper(run(atLeast(pcm), true, "auto", 0), english = true)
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

    override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult = withContext(Dispatchers.IO) {
        val result = Speech.world(WorldModel.dir(ctx), pcm)
        val lang = how.forceLang ?: languageCode ?: ""
        val end = pcm.durationMs()
        val words = toWords(result.tokens, result.times, end)
        val lines = if (words.isNotEmpty()) LineBuilder.fromWords(words, lang)
        else listOfNotNull(result.text.trim().takeIf { it.isNotEmpty() }?.let { Line(0, end, it) })
        ChunkResult(lang, lines)
    }

    override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? = null

    companion object {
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

/**
 * The fast offline engines, sentence by sentence. SenseVoice hears which of its five languages it is; Japanese is
 * written down by the model that only knows Japanese, when it is there. SenseVoice takes everything for one of its
 * languages, so [whisper] is asked once per video whether that is right; [confirmed] keeps the answer.
 */
class FastTranscriber(
    private val whisper: LocalTranscriber?, private val confirmed: MutableSet<String>,
    private val many: ((FloatArray) -> Tokens)?, private val japanese: ((FloatArray) -> Tokens)?,
) : Transcriber {
    override val id = "fast"
    override val label = "fast offline"
    override val windowMs = 27_000L
    override val mixed = true

    private class Heard(val part: LongRange, val pcm: FloatArray, val lang: String, var lines: List<Line>)

    override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult = withContext(Dispatchers.IO) {
        how.forceLang?.let { if (it !in FastModel.LANGUAGES) notMine(it) }
        if (many == null) {
            // only the Japanese model is there
            val lines = FastParts.of(how.speech, pcm.durationMs()).flatMap { p ->
                val clip = pcm.slice(p.first, p.last)
                japaneseLines(clip).map { it.shifted(p.first).copy(lang = "JA") }
            }
            return@withContext ChunkResult("JA", lines)
        }
        // sentence by sentence: exact borders, and each one may be in another language
        val heard = FastParts.of(how.speech, pcm.durationMs()).map { p ->
            val clip = pcm.slice(p.first, p.last)
            val t = many.invoke(clip)
            val lang = t.lang.filter { it.isLetter() }.uppercase(Locale.ROOT).ifEmpty { "EN" }
            Heard(p, clip, lang, LineBuilder.fromWords(words(t.tokens, t.times, lang, clip.durationMs()), lang))
        }
        var lang = how.forceLang ?: heard.groupBy { it.lang }
            .maxByOrNull { (_, l) -> l.sumOf { if (it.lines.isEmpty()) 0 else it.part.last - it.part.first } }?.key.orEmpty()
        if (how.forceLang == null && whisper != null && lang !in confirmed && heard.any { it.lines.isNotEmpty() }) {
            val (real, sure) = whisper.language(pcm) ?: (lang to 0f)
            if (real !in FastModel.LANGUAGES && sure > 0.5f) notMine(real)
            if (real in FastModel.LANGUAGES && sure > 0.6f) lang = real
            if (sure > 0.5f) confirmed += lang
        }
        val lines = heard.flatMap { h ->
            val english = h.lang == "EN" && h.lines.sumOf { it.text.length } >= 8 // hardly ever a mistake
            // the language of a word or two is easily mistaken
            val short = h.part.last - h.part.first < 2500
            val isJapanese = h.lang == "JA" || (lang == "JA" && !english && short)
            var mine = h.lines
            var spoken = h.lang
            if (isJapanese && japanese != null) {
                val better = japaneseLines(h.pcm)
                fun size(l: List<Line>) = l.sumOf { x -> x.text.count { it.isLetterOrDigit() } }
                // it sometimes skips a sentence: then what the other one heard counts
                if (size(better) >= size(mine) * 0.6 && better.isNotEmpty()) {
                    mine = better
                    spoken = "JA"
                }
            }
            mine.map { it.shifted(h.part.first).copy(lang = spoken) }
        }
        // one single letter is a noise, not a word, unless it is an "ah"
        ChunkResult(lang, lines.filter { l -> l.text.count { it.isLetterOrDigit() } > 1 || Voices.spoken(l.text, 500) != null })
    }

    /** The model wants a moment of silence around the voice. */
    private fun japaneseLines(clip: FloatArray): List<Line> {
        val lead = SAMPLE_RATE / 10
        val room = FloatArray(clip.size + lead + SAMPLE_RATE * 2 / 5)
        clip.copyInto(room, lead)
        val t = japanese!!.invoke(room)
        val times = FloatArray(t.times.size) { maxOf(0f, t.times[it] - 0.1f) }
        return LineBuilder.fromWords(words(t.tokens, times, "JA", clip.durationMs()), "JA")
    }

    private fun notMine(lang: String): Nothing =
        error("${com.arin.player.data.Languages.nameOf(lang)} needs one of the Whisper offline models — download it in Settings")

    override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? = whisper?.audioToEnglish(pcm)

    companion object {
        private fun isLatin(c: Char) = c.isLetter() && c.code < 0x250

        /** Every token has its own time. In languages without spaces each one is a "word", else a space starts a new one. */
        internal fun words(tokens: Array<String>, times: FloatArray, lang: String, endMs: Long): List<Word> {
            val single = LineBuilder.isNoSpace(lang)
            val out = ArrayList<Word>()
            tokens.forEachIndexed { i, raw ->
                val at = ((times.getOrNull(i) ?: 0f) * 1000).toLong()
                val starts = raw.startsWith(" ") || raw.startsWith("▁")
                val tok = raw.trim(' ', '▁')
                val mark = tok.isNotEmpty() && tok.none { it.isLetterOrDigit() }
                val before = out.lastOrNull()
                // English words inside Japanese or Chinese keep their spaces
                val latin = single && before != null && tok.isNotEmpty() && isLatin(tok[0]) && isLatin(before.text.last())
                val number = before != null && tok.isNotEmpty() && tok[0].isDigit() && before.text.last().isLetter()
                when {
                    tok.isEmpty() -> Unit
                    latin -> out[out.size - 1] = before!!.copy(endMs = at + 150, text = before.text + (if (starts) " " else "") + tok)
                    before != null && (mark || (!single && !starts && !number)) -> out[out.size - 1] = before.copy(endMs = maxOf(before.endMs, if (mark) before.endMs else at + 150), text = before.text + tok)
                    else -> out += Word(at, at + 200, tok)
                }
            }
            // a word lasts until the next one, but not over a pause
            return out.mapIndexed { i, w ->
                val next = out.getOrNull(i + 1)?.startMs ?: endMs
                w.copy(endMs = minOf(maxOf(w.endMs, w.startMs + 100), maxOf(next, w.startMs + 60)).let { e -> if (next - e in 1..400) next else e })
            }
        }
    }
}

internal object FastParts {
    /** Stretches of speech with a little room; close ones together, none much longer than 12 s when there is a pause. */
    fun of(speech: List<LongRange>, end: Long): List<LongRange> {
        val out = ArrayList<LongRange>()
        for (s in speech.ifEmpty { listOf(0L..end) }) {
            val r = maxOf(0, s.first - 250)..minOf(end, s.last + 300)
            val p = out.lastOrNull()
            if (p != null && (r.first <= p.last || r.first - p.last < 150 && r.last - p.first < 12_000)) out[out.size - 1] = p.first..maxOf(p.last, r.last) else out += r
        }
        return out
    }
}

/** Google's free offline translator; each language's pack downloads once. */
class MlKitTranslator(private val langCode: String) : LineTranslator {
    override val wholeSentences = true

    override fun canDo(lang: String) = source() != null

    private fun source(): String? {
        val tag = when (langCode.uppercase(Locale.ROOT)) {
            "YUE" -> "zh"
            "NN" -> "no"
            // no translator of their own: the closest related language
            "AS", "SYL", "CTG", "RKT" -> "bn"
            "NE", "SA", "BHO", "MAI", "MAG", "AWA", "BFY", "HNE", "BGC", "GBM", "XNR", "DGO", "SCK" -> "hi"
            else -> langCode.lowercase(Locale.ROOT)
        }
        return TranslateLanguage.fromLanguageTag(tag)
    }

    override suspend fun toEnglish(lines: List<String>, language: String): List<String> {
        val source = source() ?: throw IOException("No offline translator for $language")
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
class SileroDetector : SpeechDetector {
    override fun probabilities(pcm: FloatArray): FloatArray? = Speech.voice(pcm)
}
