package com.meera.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

/**
 * Ears: listens for the name "Meera" all the time (offline, on the phone), even while music plays,
 * then turns the music down and hears the command with the phone's speech recognizer.
 */
object Ears {
    private val main = Handler(Looper.getMainLooper())
    private var model: Model? = null
    private var loading = false
    @Volatile private var wakeRunning = false
    private var wakeThread: Thread? = null
    private var recognizer: SpeechRecognizer? = null
    private var focus: AudioFocusRequest? = null
    @Volatile var listeningForCommand = false
        private set
    var onCommand: ((String?) -> Unit)? = null
    var onWake: (() -> Unit)? = null
    private var lastWake = 0L

    private val WAKE = Regex("\\b(meera|mira|myra|meer|mera)\\b")

    fun hasMic(c: Context) = c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun loadModel(c: Context, then: () -> Unit) {
        if (model != null) { then(); return }
        if (loading) return
        loading = true
        StorageService.unpack(c.applicationContext, "model-en", "model",
            { m -> model = m; loading = false; then() },
            { e -> loading = false; Log.w("Meera", "wake model failed", e); Bus.toast("Wake word unavailable: ${e.message}") })
    }

    fun startWake(c: Context) {
        if (!Prefs.wakeEnabled || !hasMic(c) || wakeRunning || listeningForCommand) return
        loadModel(c) { runWake(c) }
    }

    @SuppressLint("MissingPermission")
    private fun runWake(c: Context) {
        if (wakeRunning || listeningForCommand) return
        val m = model ?: return
        wakeRunning = true
        Bus.state("wake")
        wakeThread = Thread {
            val rate = 16000
            val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // VOICE_COMMUNICATION turns on the phone's echo cancelling, so the music playing from the
            // speaker is removed and "Meera" can still be heard over it
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate))
            } catch (e: Exception) { null }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) { wakeRunning = false; rec?.release(); return@Thread }
            val aec = if (AcousticEchoCanceler.isAvailable()) try { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } } catch (_: Exception) { null } else null
            val ns = if (NoiseSuppressor.isAvailable()) try { NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } } catch (_: Exception) { null } else null
            val grammar = JSONArray(listOf("meera", "mira", "myra", "meer", "mera", "hey meera", "[unk]")).toString()
            val r = Recognizer(m, rate.toFloat(), grammar)
            r.setWords(true)
            val buf = ShortArray(1600)
            try {
                rec.startRecording()
                while (wakeRunning) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val final = r.acceptWaveForm(buf, n)
                    val text = if (final) JSONObject(r.result).optString("text") else JSONObject(r.partialResult).optString("partial")
                    if (text.isNotBlank() && WAKE.containsMatchIn(text)) {
                        val conf = if (final) confidence(r.result) else 1.0
                        if (conf >= 0.6 && System.currentTimeMillis() - lastWake > 2500) {
                            lastWake = System.currentTimeMillis()
                            r.reset()
                            wakeRunning = false
                            main.post { woke(c) }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("Meera", "wake loop", e)
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                rec.release(); aec?.release(); ns?.release(); r.close()
                wakeRunning = false
            }
        }.apply { name = "meera-wake"; start() }
    }

    private fun confidence(result: String): Double = try {
        val arr = JSONObject(result).optJSONArray("result")
        var best = 0.0
        if (arr != null) for (i in 0 until arr.length()) {
            val w = arr.getJSONObject(i)
            if (WAKE.containsMatchIn(w.optString("word"))) best = maxOf(best, w.optDouble("conf", 1.0))
        }
        if (arr == null) 1.0 else best
    } catch (_: Exception) { 1.0 }

    fun stopWake() {
        wakeRunning = false
        try { wakeThread?.join(400) } catch (_: Exception) {}
        wakeThread = null
    }

    private fun woke(c: Context) {
        Voice.stop() // she stops talking when you call her
        onWake?.invoke()
        try { ToneGenerator(AudioManager.STREAM_MUSIC, 60).startTone(ToneGenerator.TONE_PROP_BEEP2, 120) } catch (_: Exception) {}
        main.postDelayed({ listenCommand(c) }, 180)
    }

    /** Hears one command (also used by the mic button). */
    fun listenCommand(c: Context) {
        stopWake()
        if (!hasMic(c)) { Bus.toast("Allow the microphone in Settings ⚙ → Set up permissions"); return }
        if (!SpeechRecognizer.isRecognitionAvailable(c)) { Bus.toast("No speech recognizer on this phone (install Google app)"); return }
        listeningForCommand = true
        duck(c, true)
        Bus.state("listening")
        val sr = recognizer ?: SpeechRecognizer.createSpeechRecognizer(c.applicationContext).also { recognizer = it }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.language)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, c.packageName)
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {
                b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { if (it.isNotBlank()) Bus.userSaid(it) }
            }
            override fun onEvent(t: Int, p: Bundle?) {}
            override fun onResults(b: Bundle?) {
                val text = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                done(c, text)
            }
            override fun onError(e: Int) { done(c, null) }
        })
        try { sr.startListening(intent) } catch (e: Exception) { done(c, null) }
    }

    private fun done(c: Context, text: String?) {
        listeningForCommand = false
        duck(c, false)
        onCommand?.invoke(text?.trim()?.takeIf { it.isNotEmpty() })
    }

    /** Turns other audio (YouTube, music) down while she listens. */
    private fun duck(c: Context, on: Boolean) {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (on) {
            val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build()
            focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build()
            am.requestAudioFocus(focus!!)
        } else focus?.let { am.abandonAudioFocusRequest(it); focus = null }
    }

    fun release() {
        stopWake()
        recognizer?.destroy(); recognizer = null
    }
}
