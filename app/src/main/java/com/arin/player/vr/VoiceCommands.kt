package com.arin.player.vr

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

sealed interface VoiceCommand {
    data class Seek(val deltaMs: Long) : VoiceCommand
    data object Play : VoiceCommand
    data object Pause : VoiceCommand
    data object Exit : VoiceCommand
    data object Recenter : VoiceCommand
    data object Subtitles : VoiceCommand
}

/** Listens for "forward", "back 1 minute", "pause"… while in VR. */
class VoiceCommands(context: Context, private val onCommand: (VoiceCommand) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val recognizer: SpeechRecognizer? =
        if (SpeechRecognizer.isRecognitionAvailable(context)) SpeechRecognizer.createSpeechRecognizer(context) else null
    private var running = false
    private val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
    }

    private fun restart(delayMs: Long) {
        if (!running) return
        main.postDelayed({
            if (running) runCatching {
                recognizer?.cancel()
                recognizer?.startListening(intent)
            }
        }, delayMs)
    }

    fun start() {
        val r = recognizer ?: return
        running = true
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                val heard = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                heard.firstNotNullOfOrNull(::parse)?.let(onCommand)
                restart(150)
            }

            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) running = false
                else restart(if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 800 else 250)
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        runCatching { r.startListening(intent) }
    }

    fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
    }

    companion object {
        private val NUMBERS = mapOf(
            "one" to 1, "a" to 1, "an" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "ten" to 10,
            "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40, "sixty" to 60,
        )
        private val AMOUNT =
            Regex("(\\d+|one|an?|two|three|four|five|ten|fifteen|twenty|thirty|forty|sixty)\\s*(second|sec|minute|min)")

        fun parse(raw: String): VoiceCommand? {
            val s = raw.lowercase(Locale.ROOT)
            val amount = AMOUNT.find(s)?.let { m ->
                val n = m.groupValues[1].toIntOrNull() ?: NUMBERS[m.groupValues[1]] ?: 1
                n * if (m.groupValues[2].startsWith("min")) 60_000L else 1000L
            } ?: 10_000L
            fun has(pattern: String) = Regex(pattern).containsMatchIn(s)
            return when {
                has("\\b(exit|close|quit)\\b") -> VoiceCommand.Exit
                has("\\b(pause|stop|wait)\\b") -> VoiceCommand.Pause
                has("\\b(back|rewind|previous|before|backward)") -> VoiceCommand.Seek(-amount)
                has("\\b(forward|skip|ahead|next|fast)") -> VoiceCommand.Seek(amount)
                has("\\b(play|resume|continue|start)\\b") -> VoiceCommand.Play
                has("\\b(cent(er|re)|recenter|recentre|reset)\\b") -> VoiceCommand.Recenter
                has("\\b(subtitle|caption)") -> VoiceCommand.Subtitles
                else -> null
            }
        }
    }
}
