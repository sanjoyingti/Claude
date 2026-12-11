package com.arin.voice

import android.media.MediaPlayer
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * ChatGPT-style expressive neural voice with zero-gap pipelined prefetching and Custom API
 * Whisper STT (`/audio/transcriptions`) support.
 *
 * Supports three TTS engines:
 * - [Engine.Custom]: User's own Custom API `/audio/speech` (or a dedicated Custom TTS endpoint/model)
 *   with expressive female style instructions, speed modulation, and instant fallback to free neural
 *   female voice if the Custom API is LLM-only (caches 404/405/501 per endpoint).
 * - [Engine.OpenAI]: Direct OpenAI `gpt-4o-mini-tts` with per-utterance emotional delivery steering.
 * - [Engine.Free]: Keyless Pollinations `openai-audio` neural voices.
 *
 * When offline, calls [onFallback] so [VoiceController] speaks with expressive female Android TTS.
 */
class NeuralVoice(private val cacheDir: File) {
    enum class Engine { Free, OpenAI, Custom }

    /** Expressive human voices; defaults to warm female voice "nova". */
    @Volatile var voice = DEFAULT_FEMALE_VOICE
    /** Free = keyless neural; OpenAI = direct ChatGPT TTS; Custom = user's Custom API / Custom TTS with neural fallback. */
    @Volatile var engine = Engine.Custom
    @Volatile var apiKey = ""
    @Volatile var customBaseUrl = ""
    @Volatile var customApiKey = ""
    /** Optional dedicated Custom TTS URL (e.g. Kokoro, Orpheus, ElevenLabs-compat, or custom /audio/speech). */
    @Volatile var customTtsUrl = ""
    /** Optional dedicated Custom TTS API key (falls back to [customApiKey] when blank). */
    @Volatile var customTtsKey = ""
    /** Optional Custom TTS model id (blank tries gpt-4o-mini-tts then tts-1). */
    @Volatile var customTtsModel = ""
    /** Play as call audio (Bluetooth car kit / headset in hands-free mode) instead of media. */
    @Volatile var callAudio = false
    /** Base playback speed from Settings (0.6..1.8). */
    @Volatile var rate = 1.0f

    private data class QueuedClip(val gen: Int, val utterance: ExpressiveUtterance)
    private data class ReadyClip(val gen: Int, val utterance: ExpressiveUtterance, val bytes: ByteArray?, val fromRemoteSpeed: Boolean)

    private val http = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val fetchQueue = Channel<QueuedClip>(Channel.UNLIMITED)
    // Prefetch up to 3 synthesized clips ahead so sentence N+1 starts with zero gap after sentence N.
    private val playQueue = Channel<ReadyClip>(capacity = 3)
    private var player: MediaPlayer? = null
    @Volatile private var gen = 0
    private var fetchWorker: Job? = null
    private var playWorker: Job? = null
    private var onClipDone: () -> Unit = {}
    private var onFallback: (ExpressiveUtterance) -> Unit = {}
    // Short phrases (thinking fillers) are cached as audio so they replay with zero latency.
    private val cache = ConcurrentHashMap<String, ByteArray>()

    /** Warm up the audio cache with short thinking fillers so they play immediately on demand. */
    fun preload(phrases: List<String>) {
        scope.launch(Dispatchers.IO) {
            phrases.take(6).forEach { phrase ->
                val utt = ExpressiveSpeech.parse(phrase, expressive = true)
                fetch(utt)
            }
        }
    }

    fun start(onClipDone: () -> Unit, onFallback: (String) -> Unit) {
        startExpressive(onClipDone = onClipDone, onFallback = { utt -> onFallback(utt.spokenText) })
    }

    fun startExpressive(onClipDone: () -> Unit, onFallback: (ExpressiveUtterance) -> Unit) {
        this.onClipDone = onClipDone
        this.onFallback = onFallback
        fetchWorker?.cancel()
        playWorker?.cancel()

        fetchWorker = scope.launch(Dispatchers.IO) {
            for (item in fetchQueue) {
                if (item.gen != gen) continue
                val (bytes, remoteSpeed) = fetch(item.utterance)
                if (item.gen != gen) continue
                playQueue.send(ReadyClip(item.gen, item.utterance, bytes, remoteSpeed))
            }
        }

        playWorker = scope.launch(Dispatchers.Main) {
            for (clip in playQueue) {
                if (clip.gen != gen) continue
                if (clip.bytes == null) {
                    onFallback(clip.utterance)
                    continue
                }
                val localSpeed = if (clip.fromRemoteSpeed) 1.0f else (rate * clip.utterance.speedMultiplier).coerceIn(0.70f, 1.65f)
                playAndWait(clip.bytes, localSpeed)
                if (clip.gen == gen) onClipDone()
            }
        }
    }

    fun speak(text: String) {
        speak(ExpressiveSpeech.parse(text, expressive = true))
    }

    fun speak(utterance: ExpressiveUtterance) {
        if (utterance.spokenText.isBlank()) return
        fetchQueue.trySend(QueuedClip(gen, utterance))
    }

    /** Stop immediately and drop anything queued or prefetched (barge-in, or a new turn). */
    fun stop() {
        gen++
        while (fetchQueue.tryReceive().isSuccess) { /* drain stale items */ }
        while (playQueue.tryReceive().isSuccess) { /* drain prefetched audio */ }
        runCatching { player?.stop(); player?.release() }
        player = null
    }

    fun close() {
        stop()
        fetchWorker?.cancel()
        playWorker?.cancel()
        scope.cancel()
    }

    /**
     * True if a Whisper-compatible `/audio/transcriptions` endpoint is configured and has not
     * returned 404/405/501 (enabling 100% chime-free Custom API STT).
     */
    fun canUseRemoteStt(): Boolean {
        val (url, key) = resolveSttConfig() ?: return false
        return key.isNotBlank() && !unsupportedSttEndpoints.containsKey(url)
    }

    /**
     * Transcribes a 16 kHz mono WAV clip via the user's Custom API (or OpenAI) `/audio/transcriptions`
     * endpoint. Returns null if the endpoint is unsupported or unreachable (and caches 404/405/501
     * so LLM-only Custom APIs fall back immediately on future turns).
     */
    suspend fun transcribeWhisper(wavBytes: ByteArray): String? = withContext(Dispatchers.IO) {
        val (url, key) = resolveSttConfig() ?: return@withContext null
        if (key.isBlank() || unsupportedSttEndpoints.containsKey(url)) return@withContext null

        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "speech.wav",
                wavBytes.toRequestBody("audio/wav".toMediaType()),
            )
            .addFormDataPart("model", "whisper-1")
            .addFormDataPart("response_format", "json")
            .build()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .post(body)
            .build()

        // A service that fails speech-to-text once (any error or no answer within 12 s) is not used again; the phone's own
        // speech recognition takes over, so a question is never left waiting (fix 2026-12-08).
        val sttHttp = http.newBuilder().readTimeout(12, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
        runCatching {
            sttHttp.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    unsupportedSttEndpoints[url] = true
                    return@use null
                }
                val raw = r.body?.string().orEmpty()
                if (raw.isBlank()) return@use null
                runCatching { org.json.JSONObject(raw).optString("text", "") }
                    .getOrElse { raw }
                    .trim()
                    .takeIf { it.isNotEmpty() }
            }
        }.getOrElse { unsupportedSttEndpoints[url] = true; null }
    }

    /** Sends half a second of silence to the speech-to-text service; a failure marks it as not usable (see transcribeWhisper). */
    suspend fun probeStt() {
        if (!canUseRemoteStt()) return
        val samples = 8000
        val data = 44 + samples * 2
        val wav = java.nio.ByteBuffer.allocate(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(data - 8); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(16000); putInt(32000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples * 2)
        }.array()
        transcribeWhisper(wav)
    }

    private fun resolveSttConfig(): Pair<String, String>? {
        val customBase = customBaseUrl.trim()
        if (customBase.isNotBlank() && customApiKey.isNotBlank()) {
            val base = customBase.trimEnd('/')
                .removeSuffix("/chat/completions")
                .removeSuffix("/messages")
                .removeSuffix("/completions")
                .trimEnd('/')
            return "$base/audio/transcriptions" to customApiKey.trim()
        }
        if (apiKey.isNotBlank()) {
            return "https://api.openai.com/v1/audio/transcriptions" to apiKey.trim()
        }
        return null
    }

    private data class AudioResult(val bytes: ByteArray?, val notSupported: Boolean = false)

    private fun executeAudio(req: Request): AudioResult = runCatching {
        http.newCall(req).execute().use { r ->
            if (r.code == 404 || r.code == 405 || r.code == 501) {
                return AudioResult(null, notSupported = true)
            }
            val body = r.body ?: return AudioResult(null)
            val bytes = body.bytes()
            val type = r.header("Content-Type").orEmpty()
            val ok = r.isSuccessful && (type.startsWith("audio") || type.contains("octet-stream") || bytes.size >= 2_000)
            AudioResult(if (ok) bytes else null)
        }
    }.getOrDefault(AudioResult(null))

    /** Returns Pair(audioBytes, speedAlreadyAppliedByServer). */
    private fun fetch(utterance: ExpressiveUtterance): Pair<ByteArray?, Boolean> {
        val text = utterance.spokenText
        val key = "$engine|$voice|${utterance.mood}|$text"
        cache[key]?.let { return it to (engine != Engine.Free) }
        // Arin's natural female voice on the phone (Kokoro), used first whenever it's downloaded (2026-12-08).
        KokoroVoice.synth(com.arin.ArinApp.instance, text, (rate * utterance.speedMultiplier).coerceIn(0.75f, 1.4f))?.let { wav ->
            if (text.length <= 90) cache[key] = wav
            return wav to true
        }

        var remoteSpeed = false
        val bytes: ByteArray? = when (engine) {
            Engine.Custom -> {
                val customBytes = tryCustomTts(utterance)
                if (customBytes != null) {
                    remoteSpeed = true
                    customBytes
                } else {
                    null // the old free online voice was shut down (it now answers 404): the phone's voice is used instead
                }
            }
            Engine.OpenAI -> {
                val openAiBytes = openAiRequest(utterance)?.let { executeAudio(it).bytes }
                if (openAiBytes != null) {
                    remoteSpeed = true
                    openAiBytes
                } else {
                    executeAudio(pollinationsRequest(text)).bytes
                }
            }
            Engine.Free -> executeAudio(pollinationsRequest(text)).bytes
        }

        if (bytes != null && text.length <= 64) {
            cache[key] = bytes
        }
        return bytes to remoteSpeed
    }

    private fun tryCustomTts(utterance: ExpressiveUtterance): ByteArray? {
        val rawUrl = customTtsUrl.trim().ifBlank { customBaseUrl.trim() }
        if (rawUrl.isBlank()) return null
        val endpoint = resolveSpeechEndpoint(rawUrl)
        if (unsupportedCustomTtsEndpoints.containsKey(endpoint)) return null

        val key = customTtsKey.trim().ifBlank { customApiKey.trim() }
        val modelsToTry = if (customTtsModel.isNotBlank()) {
            listOf(customTtsModel.trim())
        } else {
            listOf("gpt-4o-mini-tts", "tts-1")
        }

        for (model in modelsToTry) {
            val req = openAiRequest(
                utterance = utterance,
                url = endpoint,
                key = key,
                model = model,
                allowBlankKey = customTtsUrl.isNotBlank(),
            ) ?: continue
            val res = executeAudio(req)
            if (res.bytes != null) return res.bytes
            if (res.notSupported) {
                unsupportedCustomTtsEndpoints[endpoint] = true
                return null
            }
        }
        return null
    }

    private fun resolveSpeechEndpoint(raw: String): String {
        val trimmed = raw.trimEnd('/')
        if (trimmed.endsWith("/audio/speech") || trimmed.endsWith("/tts") || trimmed.endsWith("/speech")) {
            return trimmed
        }
        val base = trimmed
            .removeSuffix("/chat/completions")
            .removeSuffix("/messages")
            .removeSuffix("/completions")
            .trimEnd('/')
        return "$base/audio/speech"
    }

    private fun pollinationsRequest(text: String): Request {
        val t = text.take(900)
        // Keep female voice preferences strictly mapped to natural female neural voices on fallback.
        val polyVoice = mapToPollinationsVoice(voice)
        val url = "https://text.pollinations.ai/" + URLEncoder.encode(t, "UTF-8") + "?model=openai-audio&voice=" + polyVoice
        return Request.Builder().url(url)
            .header("User-Agent", "Arin-Android")
            .header("Referer", "https://arin.app")
            .build()
    }

    /** OpenAI-compatible expressive TTS request with dynamic mood steering and speed control. */
    private fun openAiRequest(
        utterance: ExpressiveUtterance,
        url: String = "https://api.openai.com/v1/audio/speech",
        key: String = apiKey,
        model: String = "gpt-4o-mini-tts",
        allowBlankKey: Boolean = false,
    ): Request? {
        if (key.isBlank() && !allowBlankKey) return null
        val speed = (rate * utterance.speedMultiplier).coerceIn(0.65f, 1.8f)
        val payload = org.json.JSONObject()
            .put("model", model)
            .put("input", utterance.spokenText.take(1500))
            .put("voice", voice.ifBlank { DEFAULT_FEMALE_VOICE })
            .put("instructions", utterance.styleInstruction)
            .put("speed", speed.toDouble())
            .put("response_format", "mp3")
            .toString()
        val builder = Request.Builder()
            .url(url)
            .post(payload.toRequestBody("application/json".toMediaType()))
        if (key.isNotBlank()) builder.header("Authorization", "Bearer $key")
        return builder.build()
    }

    private suspend fun playAndWait(bytes: ByteArray, playbackSpeed: Float) = withContext(Dispatchers.Main) {
        val isWav = bytes.size > 4 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte()
        val file = File.createTempFile("arin-tts", if (isWav) ".wav" else ".mp3", cacheDir)
        runCatching { file.writeBytes(bytes) }
        suspendCancellableCoroutine<Unit> { cont ->
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(if (callAudio) android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION else android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            player = mp
            fun finish() {
                runCatching { mp.release() }
                if (player === mp) player = null
                runCatching { file.delete() }
                if (cont.isActive) cont.resumeWith(Result.success(Unit))
            }
            try {
                mp.setDataSource(file.absolutePath)
                mp.setOnCompletionListener { finish() }
                mp.setOnErrorListener { _, _, _ -> finish(); true }
                mp.prepare()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && kotlin.math.abs(playbackSpeed - 1.0f) > 0.03f) {
                    runCatching {
                        mp.playbackParams = mp.playbackParams.setSpeed(playbackSpeed.coerceIn(0.65f, 1.8f))
                    }
                }
                mp.start()
                // Time limit (fix 2026-12-08): a clip that never reports "finished" can't freeze voice mode.
                val limitMs = (if (mp.duration > 0) mp.duration.toLong() else 15_000L) + 2_500L
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ finish() }, limitMs)
            } catch (_: Exception) {
                finish()
            }
            cont.invokeOnCancellation { runCatching { mp.release(); file.delete() } }
        }
    }

    companion object {
        const val DEFAULT_FEMALE_VOICE = "nova"
        val FEMALE_VOICES = listOf("nova", "coral", "shimmer", "sage")
        val VOICES = listOf("nova", "coral", "shimmer", "sage", "alloy", "echo", "fable", "onyx", "ash", "ballad", "verse")

        /** Maps any voice id to a Pollinations-supported voice, preserving female voices cleanly. */
        fun mapToPollinationsVoice(voiceId: String): String = when (voiceId.lowercase()) {
            "nova", "shimmer", "alloy", "echo", "fable", "onyx" -> voiceId.lowercase()
            "coral", "sage", "ballad" -> "nova"
            "ash", "verse" -> "echo"
            else -> DEFAULT_FEMALE_VOICE
        }

        /** Remembers LLM-only custom APIs that returned 404/405/501 on /audio/speech so we skip retrying them. */
        private val unsupportedCustomTtsEndpoints = ConcurrentHashMap<String, Boolean>()
        private val unsupportedSttEndpoints = ConcurrentHashMap<String, Boolean>()

        /** Clear cached unsupported endpoints (e.g., if the user updates their Custom API or TTS URL). */
        fun resetEndpointCache() {
            unsupportedCustomTtsEndpoints.clear()
            unsupportedSttEndpoints.clear()
        }

        /** Tone steering for expressive human-like female voice (ChatGPT / Gemini Live style). */
        const val OPENAI_STYLE = "Speak as a warm, expressive, natural-sounding female assistant like a perceptive friend on a live voice call: " +
            "lively and human with subtle breathing pauses, genuine laughter or soft chuckles when something is funny, " +
            "curious intonation, and thoughtful 'hmm' or 'oh!' reactions. Vary your pitch and rhythm naturally—never flat, stiff, or robotic."
    }
}
