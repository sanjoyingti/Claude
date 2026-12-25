package com.arin.player.engine

import com.arin.player.data.CloudProvider
import com.arin.player.data.Word
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * How to listen this time. [attempt] 0 is the normal way; higher numbers are used when a part is made again, so the
 * model doesn't simply repeat its mistake.
 */
data class Listen(val forceLang: String? = null, val attempt: Int = 0, val speech: List<LongRange> = emptyList())

interface Transcriber {
    val id: String
    val label: String

    /** Longest audio this engine hears in one go; it then gets only the parts with voices. 0 = takes whole pieces. */
    val windowMs: Long get() = 0

    /** Finds out the language of every sentence by itself; it need not be told. */
    val mixed: Boolean get() = false

    /** Works over the internet, where every request counts against a limit. */
    val remote: Boolean get() = id.startsWith("cloud")

    suspend fun transcribe(pcm: FloatArray, how: Listen = Listen()): ChunkResult

    /** Speech straight to English text, or null when this engine can't. */
    suspend fun audioToEnglish(pcm: FloatArray): ChunkResult?
}

interface LineTranslator {
    /** Translates every text on its own, so it needs whole sentences instead of single lines. */
    val wholeSentences: Boolean get() = false

    /** Knows this language at all, even if it can't work right now. */
    fun canDo(lang: String): Boolean = true

    /** One English line per input line; an empty string where the translation is missing. */
    suspend fun toEnglish(lines: List<String>, language: String): List<String>
}

/** [waitMs]: after a used-up limit (429), how long until it can be used again. */
class CloudException(val code: Int, message: String, val waitMs: Long = 60_000) : IOException(message)

internal var http: OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(20, TimeUnit.SECONDS)
    .readTimeout(60, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .callTimeout(150, TimeUnit.SECONDS)
    .build()

/** Tries again after short hiccups only. A used-up limit is reported at once, so another engine can go on. */
suspend fun postWithRetry(url: String, auth: String, body: RequestBody): String = withContext(Dispatchers.IO) {
    var attempt = 0
    while (true) {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $auth").post(body).build()
        val wait = http.newCall(request).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (r.isSuccessful) return@withContext text
            if (r.code == 401 || r.code == 403) throw CloudException(r.code, "API key rejected — check it in Settings")
            val after = r.header("retry-after")?.toDoubleOrNull()?.let { (it * 1000).toLong() }
            if (r.code == 429) {
                if (after == null || after > SHORT_WAIT_MS || attempt >= 2) throw CloudException(429, "Free limit reached", after ?: 60_000)
                after
            } else if (r.code >= 500 && attempt < 2) {
                minOf(after ?: (1500L shl attempt), SHORT_WAIT_MS)
            } else {
                throw CloudException(r.code, "Cloud error ${r.code}: ${errorMessage(text)}")
            }
        }
        attempt++
        delay(wait.coerceIn(300, SHORT_WAIT_MS))
    }
    @Suppress("UNREACHABLE_CODE") ""
}

private const val SHORT_WAIT_MS = 4000L

private fun errorMessage(body: String): String = runCatching {
    val o = JSONObject(body)
    o.optJSONObject("error")?.optString("message")
        ?: o.optJSONArray("errors")?.optJSONObject(0)?.optString("message")
}.getOrNull() ?: body.take(120)

private val FILLERS = Regex(
    "^(thank you\\.?|thanks for watching.*|thank you for watching.*|please subscribe.*|subscribe.*|like and subscribe.*|subtitles by.*|.*amara\\.org.*|you|bye\\.?)$",
    RegexOption.IGNORE_CASE,
)
private val NON_SPEECH = Regex("^(\\.+|\\[[^\\[\\]]*]|\\([^()]*\\)|[♪♫🎵🎶\\s]+|\\*[^*]*\\*)$")

/** "[Music]", "(laughs)", "♪": a sound, not words. */
fun isNonSpeech(text: String) = NON_SPEECH.matches(text.trim())

/** Phrases Whisper likes to make up when nobody speaks. */
fun isFiller(text: String) = FILLERS.matches(text.trim())

private val LANG_NAMES = mapOf(
    "english" to "EN", "japanese" to "JA", "chinese" to "ZH", "korean" to "KO", "hindi" to "HI", "bengali" to "BN",
    "assamese" to "AS", "spanish" to "ES", "french" to "FR", "german" to "DE", "russian" to "RU", "portuguese" to "PT",
    "italian" to "IT", "arabic" to "AR", "tamil" to "TA", "telugu" to "TE", "urdu" to "UR", "marathi" to "MR",
    "gujarati" to "GU", "kannada" to "KN", "malayalam" to "ML", "punjabi" to "PA", "nepali" to "NE", "indonesian" to "ID",
    "thai" to "TH", "vietnamese" to "VI", "turkish" to "TR", "persian" to "FA", "dutch" to "NL", "polish" to "PL",
    "ukrainian" to "UK", "tagalog" to "TL", "malay" to "MS", "cantonese" to "YUE", "hebrew" to "HE",
)

/** "hindi" or "hi" → "HI". */
fun langCode(s: String): String {
    val t = s.trim().lowercase(Locale.ROOT)
    return when {
        t.isEmpty() -> ""
        t.length <= 3 -> t.uppercase(Locale.ROOT)
        else -> LANG_NAMES[t]
            ?: com.arin.player.data.Languages.all.firstOrNull { it.name.equals(t, ignoreCase = true) }?.code
            ?: t.take(2).uppercase(Locale.ROOT)
    }
}

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else List(length()) { getJSONObject(it) }

private fun JSONObject.ms(key: String) = (getDouble(key) * 1000).toLong()

private fun JSONObject.word() = Word(ms("start"), ms("end"), optString("word").trim())

/**
 * Whisper's answer as lines. Each sentence keeps its own words; words are never used without their sentence or the
 * other way round, because the two lists don't always hold the same text.
 */
fun whisperLines(segments: List<JSONObject>, looseWords: List<Word>, lang: String): List<Line> {
    if (segments.isEmpty()) return LineBuilder.fromWords(looseWords, lang)
    var used = 0
    return segments.flatMap { s ->
        val a = s.ms("start")
        val b = s.ms("end")
        val text = s.optString("text").trim()
        val words = s.optJSONArray("words")?.objects()?.map { it.word() }?.filter { it.text.isNotEmpty() } ?: run {
            // words come in the same order as the text: take as many as this sentence needs
            val want = text.count { !it.isWhitespace() }
            val mine = ArrayList<Word>()
            var have = 0
            var i = used
            while (i < looseWords.size && have < want) {
                mine += looseWords[i]
                have += looseWords[i].text.count { !it.isWhitespace() }
                i++
            }
            if (have == want) {
                used = i
                mine
            } else {
                // the lists differ here; go on with the first word after this sentence
                while (used < looseWords.size && looseWords[used].startMs < b - 50) used++
                emptyList()
            }
        }
        LineBuilder.fromSegment(
            a, b, text, words, lang,
            s.optDouble("avg_logprob", 0.0).toFloat(), s.optDouble("no_speech_prob", 0.0).toFloat(),
        )
    }
}

private fun confidence(segments: List<JSONObject>): Float =
    segments.filter { it.has("avg_logprob") }.map { it.optDouble("avg_logprob") }.average().let { if (it.isNaN()) 0f else it.toFloat() }

/** Groq or OpenAI. */
class CloudTranscriber(private val provider: CloudProvider, private val apiKey: String) : Transcriber {
    override val id = "cloud-${provider.name}"
    override val label = provider.label.substringBefore(" (")
    // long pauses are cut out: less to send, and less of the free limit is used
    override val windowMs = 600_000L

    private fun form(pcm: FloatArray, model: String) = MultipartBody.Builder().setType(MultipartBody.FORM)
        .addFormDataPart("model", model)
        .addFormDataPart("file", "chunk.flac", Flac.encode(pcm).toRequestBody("audio/flac".toMediaType()))

    override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult {
        if (provider == CloudProvider.OPENAI && whisperRetired) return byStretches(pcm, how)
        // every model has a limit of its own: when the first is used up, the next one goes on
        val now = System.currentTimeMillis()
        val open = provider.models.filter { (usedUp["$provider $it"] ?: 0) < now }
        if (open.isEmpty()) {
            throw CloudException(429, "Free limit reached", provider.models.minOf { usedUp["$provider $it"] ?: 0 } - now)
        }
        var limit: CloudException? = null
        for (model in open) {
            try {
                return ask(pcm, how, model)
            } catch (e: CloudException) {
                if (e.code != 429 && !(e.code in listOf(400, 404) && model != provider.model)) throw e
                usedUp["$provider $model"] = System.currentTimeMillis() + e.waitMs
                if (limit == null || e.waitMs < limit.waitMs) limit = CloudException(429, "Free limit reached", e.waitMs)
            }
        }
        throw limit!!
    }

    private suspend fun ask(pcm: FloatArray, how: Listen, model: String): ChunkResult {
        val form = form(pcm, model)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("timestamp_granularities[]", "word")
            .addFormDataPart("timestamp_granularities[]", "segment")
            .addFormDataPart("temperature", temperature(how.attempt))
        how.forceLang?.let { form.addFormDataPart("language", it.lowercase(Locale.ROOT)) }
        val reply = try {
            postWithRetry(provider.transcribeUrl, apiKey, form.build())
        } catch (e: CloudException) {
            // OpenAI switches whisper-1 off on 26 February 2027
            if (provider != CloudProvider.OPENAI || e.code !in listOf(400, 404) || "model" !in e.message.orEmpty()) throw e
            whisperRetired = true
            return byStretches(pcm, how)
        }
        val o = JSONObject(reply)
        val lang = how.forceLang ?: langCode(o.optString("language"))
        val segments = o.optJSONArray("segments").objects()
        val words = o.optJSONArray("words").objects().map { it.word() }.filter { it.text.isNotEmpty() }
        return ChunkResult(lang, whisperLines(segments, words, lang), confidence(segments))
    }

    /** OpenAI's newer model gives no times, so each stretch of speech is sent on its own and takes its time from there. */
    private suspend fun byStretches(pcm: FloatArray, how: Listen): ChunkResult {
        var lang = how.forceLang.orEmpty()
        val spans = how.speech.ifEmpty { listOf(0L..pcm.durationMs()) }
        val gate = Semaphore(4)
        val replies = coroutineScope {
            spans.map { s ->
                async { gate.withPermit { stretch(pcm, s, how) } }
            }.awaitAll()
        }
        lang = lang.ifEmpty { replies.map { it.first }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty() }
        val lines = spans.flatMapIndexed { i, s -> LineBuilder.fromSegment(s.first, s.last, replies[i].second, emptyList(), lang, 0f, 0f) }
        return ChunkResult(lang, lines)
    }

    private suspend fun stretch(pcm: FloatArray, s: LongRange, how: Listen): Pair<String, String> {
        val form = form(pcm.slice(s.first - 200, s.last + 200), "gpt-transcribe")
        how.forceLang?.let { form.addFormDataPart("languages[]", it.lowercase(Locale.ROOT)) }
        val o = JSONObject(postWithRetry(provider.transcribeUrl, apiKey, form.build()))
        return langCode(o.optJSONArray("languages")?.optString(0).orEmpty()) to o.optString("text")
    }

    override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? {
        if (provider == CloudProvider.OPENAI && whisperRetired) return null
        val form = form(pcm, provider.model)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("temperature", "0")
        val o = JSONObject(postWithRetry(provider.translateUrl, apiKey, form.build()))
        val segments = o.optJSONArray("segments").objects()
        return ChunkResult(langCode(o.optString("language")), whisperLines(segments, emptyList(), "EN"))
    }

    companion object {
        @Volatile private var whisperRetired = false
        private val usedUp = ConcurrentHashMap<String, Long>()
    }
}

private fun temperature(attempt: Int) = String.format(Locale.US, "%.1f", (attempt * 0.2).coerceAtMost(0.6))

/** Free backup cloud. */
class CloudflareTranscriber(private val accountId: String, private val token: String) : Transcriber {
    override val id = "cloud-CF"
    override val label = "Cloudflare"
    override val windowMs = 600_000L
    private val url get() = "https://api.cloudflare.com/client/v4/accounts/$accountId/ai/run/@cf/openai/whisper-large-v3-turbo"

    private suspend fun run(pcm: FloatArray, task: String, lang: String?): JSONObject {
        val body = JSONObject()
            .put("audio", Base64.getEncoder().encodeToString(Wav.encode(pcm)))
            .put("task", task)
            .put("condition_on_previous_text", false)
            .put("vad_filter", false)
        if (lang != null) body.put("language", lang.lowercase(Locale.ROOT))
        val o = JSONObject(postWithRetry(url, token, body.toString().toRequestBody("application/json".toMediaType())))
        if (o.has("success") && !o.optBoolean("success")) {
            val m = errorMessage(o.toString())
            val low = m.lowercase(Locale.ROOT)
            if ("neuron" in low || "limit" in low) throw CloudException(429, "Free limit reached")
            throw CloudException(500, "Cloudflare: $m")
        }
        return o.optJSONObject("result") ?: o
    }

    override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult =
        parse(run(pcm, "transcribe", how.forceLang), how.forceLang)

    override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? = parse(run(pcm, "translate", null), null, english = true)

    private fun parse(r: JSONObject, forced: String?, english: Boolean = false): ChunkResult {
        val lang = forced ?: langCode(r.optJSONObject("transcription_info")?.optString("language").orEmpty())
        val segments = r.optJSONArray("segments").objects()
        if (english) segments.forEach { it.put("words", JSONArray()) }
        val lines = whisperLines(segments, emptyList(), if (english) "EN" else lang)
        return ChunkResult(lang, lines, confidence(segments))
    }
}

/** Good translations that know the neighbouring lines, made by the cloud's chat model. */
class ChatTranslator(private val provider: CloudProvider, private val apiKey: String) : LineTranslator {
    override suspend fun toEnglish(lines: List<String>, language: String): List<String> {
        if (lines.isEmpty()) return emptyList()
        if (lines.size > MAX_LINES) return lines.chunked(MAX_LINES).flatMap { toEnglish(it, language) }
        val en = ask(lines, language)
        if (en.size == lines.size) return en
        // Lines were merged or skipped. Smaller portions put every line back in its place.
        if (lines.size == 1) return listOf(en.joinToString(" "))
        val half = lines.size / 2
        return toEnglish(lines.take(half), language) + toEnglish(lines.drop(half), language)
    }

    private suspend fun ask(lines: List<String>, language: String): List<String> {
        val system = "You translate movie subtitles into English, faithfully and completely: every word the character says must be there, " +
            "with the same meaning, tone and strength. Never shorten, soften, censor, explain or leave anything out. Repeat " +
            "what is repeated, keep names, and keep unfinished sentences unfinished. Use natural spoken English. The input is JSON {\"lines\": [...]}: " +
            "a transcript of speech in $language (lines may mix languages; the transcript may be phonetic or contain " +
            "recognition errors — infer the most likely meaning). Reply with ONLY JSON {\"en\": [...]} containing exactly " +
            "${lines.size} strings: the English for each input line, same order, one-to-one. Never merge, split, skip or add " +
            "lines. Lines already in English stay as they are. Use the neighbouring lines as context."
        var last: CloudException? = null
        val now = System.currentTimeMillis()
        val open = provider.chatModels.filter { (usedUp[it] ?: 0) < now }
        if (open.isEmpty()) throw CloudException(429, "Free limit reached", provider.chatModels.minOf { usedUp[it] ?: 0 } - now)
        for (model in open) {
            val body = JSONObject()
                .put("model", model)
                .put("temperature", 0.2)
                .put("response_format", JSONObject().put("type", "json_object"))
                .put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", JSONObject().put("lines", JSONArray(lines)).toString())),
                )
            if (provider == CloudProvider.GROQ) body.put("reasoning_effort", "low")
            if (model.startsWith("gpt-6")) body.put("reasoning_effort", "none")
            try {
                val o = JSONObject(postWithRetry(provider.chatUrl, apiKey, body.toString().toRequestBody("application/json".toMediaType())))
                val text = o.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
                val en = JSONObject(text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1)).getJSONArray("en")
                return List(en.length()) { en.optString(it).trim() }
            } catch (e: CloudException) {
                when {
                    e.code == 429 -> usedUp[model] = System.currentTimeMillis() + e.waitMs
                    e.code != 404 && !(e.code == 400 && "model" in e.message.orEmpty()) -> throw e
                }
                if (last == null || last.code != 429 || (e.code == 429 && e.waitMs < last.waitMs)) last = e
            }
        }
        throw last!!
    }

    private companion object {
        const val MAX_LINES = 50
        val usedUp = ConcurrentHashMap<String, Long>()
    }
}
