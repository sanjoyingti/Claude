package com.meera.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** Meera's voice: natural AI voices (Gemini, OpenAI, ElevenLabs, Custom) with the phone voice as offline backup. */
object Voice {
    private var player: MediaPlayer? = null
    private var viz: Visualizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    @Volatile var speaking = false
        private set
    private var focus: AudioFocusRequest? = null
    var onFinished: (() -> Unit)? = null

    fun init(c: Context) {
        if (tts != null) return
        tts = TextToSpeech(c.applicationContext) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            if (ttsReady) pickPhoneVoice()
        }
    }

    private fun pickPhoneVoice() {
        val t = tts ?: return
        val lang = Prefs.language
        val loc = Locale.forLanguageTag(lang)
        t.language = loc
        try {
            val v = t.voices?.filter { it.locale.language == loc.language && !it.isNetworkConnectionRequired }
                ?.sortedByDescending { (if (it.name.contains("female", true) || it.name.contains("#female")) 10 else 0) + it.quality / 100 }
                ?.firstOrNull()
            if (v != null) t.voice = v
        } catch (_: Exception) {}
        t.setPitch(1.08f); t.setSpeechRate(1.0f)
    }

    /** Synthesizes [text] to an audio file. Runs on a background thread. */
    fun synth(c: Context, text: String, emotion: String): File {
        val v = Prefs.obj("voice")
        val provider = v.optString("provider", "gemini").ifBlank { "gemini" }
        val cfg = v.optJSONObject(provider) ?: JSONObject()
        val dir = File(c.cacheDir, "voice").apply { mkdirs() }
        try {
            when (provider) {
                "gemini" -> {
                    val key = Prefs.obj("brain", "keys").optString("gemini").ifBlank {
                        if (Prefs.obj("brain", "custom").optString("format") == "gemini") Prefs.obj("brain", "custom").optString("key") else ""
                    }
                    if (key.isNotBlank()) return gemini(key, cfg, text, emotion, File(dir, "say.wav"))
                }
                "openai" -> if (cfg.optString("key").isNotBlank())
                    return openAiLike("https://api.openai.com/v1", cfg.optString("key"), cfg.optString("model").ifBlank { "gpt-4o-mini-tts" },
                        cfg.optString("voice").ifBlank { "shimmer" }, text, emotion, File(dir, "say.mp3"), true)
                "elevenlabs" -> if (cfg.optString("key").isNotBlank()) return eleven(cfg, text, File(dir, "say.mp3"))
                "custom" -> if (cfg.optString("baseUrl").isNotBlank())
                    return openAiLike(cfg.optString("baseUrl").trimEnd('/'), cfg.optString("key"), cfg.optString("model").ifBlank { "tts-1" },
                        cfg.optString("voice").ifBlank { "alloy" }, text, emotion, File(dir, "say.mp3"), false)
            }
        } catch (e: Exception) {
            Log.w("Meera", "voice service failed, using phone voice", e)
            Bus.toast("Voice service: ${e.message?.take(120)} — using the phone voice")
        }
        return phone(text, File(dir, "say_phone.wav"))
    }

    private fun style(emotion: String) = when (emotion) {
        "happy" -> "cheerful and bright, smiling as she talks"
        "sad" -> "soft and gentle, a little sad"
        "angry" -> "annoyed but still warm"
        "surprised" -> "surprised and excited"
        else -> "warm, relaxed and friendly"
    }

    private fun gemini(key: String, cfg: JSONObject, text: String, emotion: String, out: File): File {
        val model = cfg.optString("model").ifBlank { "gemini-2.5-flash-preview-tts" }
        val voice = cfg.optString("voice").ifBlank { "Aoede" }
        val prompt = "You are Meera, a young woman from India talking to a close friend. Speak naturally, " +
            "${style(emotion)}, with natural human rhythm; if the text has laughter like 'haha', really laugh. Say: $text"
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
        val r = Http.request("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent", body = body.toString(),
            headers = mapOf("x-goog-api-key" to key), timeoutMs = 90000)
        if (!r.ok) throw RuntimeException(errorText(r))
        val data = JSONObject(r.text).getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
            .getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData").getString("data")
        val pcm = Base64.decode(data, Base64.DEFAULT)
        writeWav(out, pcm, 24000)
        return out
    }

    private fun openAiLike(base: String, key: String, model: String, voice: String, text: String, emotion: String, out: File, instructions: Boolean): File {
        val body = JSONObject().put("model", model).put("voice", voice).put("input", text).put("response_format", "mp3")
        if (instructions) body.put("instructions", "Speak like a real young Indian woman chatting with a friend: ${style(emotion)}, natural pauses, laugh naturally at 'haha'.")
        val h = if (key.isNotBlank()) mapOf("Authorization" to "Bearer $key") else emptyMap()
        val r = Http.request("$base/audio/speech", body = body.toString(), headers = h, timeoutMs = 90000)
        if (!r.ok) throw RuntimeException(errorText(r))
        out.writeBytes(r.bytes); return out
    }

    private fun eleven(cfg: JSONObject, text: String, out: File): File {
        val voice = cfg.optString("voice").ifBlank { "21m00Tcm4TlvDq8ikWAM" }
        val body = JSONObject().put("text", text).put("model_id", cfg.optString("model").ifBlank { "eleven_multilingual_v2" })
            .put("voice_settings", JSONObject().put("stability", 0.4).put("similarity_boost", 0.8).put("style", 0.45))
        val r = Http.request("https://api.elevenlabs.io/v1/text-to-speech/$voice?output_format=mp3_44100_128", body = body.toString(),
            headers = mapOf("xi-api-key" to cfg.optString("key"), "Accept" to "audio/mpeg"), timeoutMs = 90000)
        if (!r.ok) throw RuntimeException(errorText(r))
        out.writeBytes(r.bytes); return out
    }

    private fun phone(text: String, out: File): File {
        val t = tts ?: throw IllegalStateException("Phone voice not ready")
        pickPhoneVoice()
        val latch = CountDownLatch(1)
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { latch.countDown() }
            @Deprecated("Deprecated in Java") override fun onError(id: String?) { latch.countDown() }
        })
        t.synthesizeToFile(text.replace(Regex("(?i)\\bha(ha)+\\b"), "ha ha"), null, out, "say")
        latch.await(20, TimeUnit.SECONDS)
        return out
    }

    private fun writeWav(f: File, pcm: ByteArray, rate: Int) {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(pcm.size)
        FileOutputStream(f).use { it.write(h.array()); it.write(pcm) }
    }

    /** Plays the file with lip sync; music ducks while she talks. */
    fun play(c: Context, f: File, done: () -> Unit) {
        stop()
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
        am.requestAudioFocus(focus!!)
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(attrs)
            mp.setDataSource(f.absolutePath)
            mp.setOnCompletionListener { finish(c); done() }
            mp.setOnErrorListener { _, _, _ -> finish(c); done(); true }
            mp.prepare()
            speaking = true
            Bus.speaking(true)
            startLipSync(mp.audioSessionId)
            mp.start()
        } catch (e: Exception) {
            Log.w("Meera", "play failed", e); finish(c); done()
        }
    }

    private fun startLipSync(session: Int) {
        try {
            val v = Visualizer(session)
            v.captureSize = Visualizer.getCaptureSizeRange()[0].coerceAtLeast(256)
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(vis: Visualizer?, wave: ByteArray?, rate: Int) {
                    if (wave == null) return
                    var sum = 0.0
                    for (b in wave) { val s = (b.toInt() and 0xff) - 128; sum += s * s }
                    val rms = sqrt(sum / wave.size) / 128.0
                    Bus.mouth((rms * 4.0).coerceIn(0.0, 1.0).toFloat())
                }
                override fun onFftDataCapture(vis: Visualizer?, fft: ByteArray?, rate: Int) {}
            }, (Visualizer.getMaxCaptureRate() / 2).coerceAtMost(20000), true, false)
            v.enabled = true
            viz = v
        } catch (e: Exception) { viz = null } // the page then animates the mouth by itself
    }

    private fun finish(c: Context) {
        speaking = false
        Bus.speaking(false)
        try { viz?.release() } catch (_: Exception) {}
        viz = null
        try { player?.release() } catch (_: Exception) {}
        player = null
        focus?.let { (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(it) }
        focus = null
        onFinished?.invoke()
    }

    fun stop() {
        val p = player ?: return
        try { p.stop() } catch (_: Exception) {}
        finish(MeeraApp.app)
    }
}
