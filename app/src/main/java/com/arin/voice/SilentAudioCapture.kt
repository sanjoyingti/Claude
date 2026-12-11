package com.arin.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/**
 * Completely silent, continuous Voice Activity Detection (VAD) audio capture using Android's
 * [AudioRecord] with hardware echo cancellation and noise suppression.
 *
 * Because it never invokes Android's `SpeechRecognizer` while waiting in silence, there are
 * **zero** system chimes, beeps, or clinking sounds during listening, thinking, or replying.
 *
 * Supports two silent modes:
 * - **Utterance capture (`captureFullUtterance = true`)**: Keeps a 320 ms circular pre-roll buffer,
 *   detects speech start and end via adaptive VAD, and delivers a complete 16 kHz mono WAV byte
 *   array directly to a Custom API / OpenAI `/audio/transcriptions` Whisper endpoint.
 * - **Wake-on-speech trigger (`captureFullUtterance = false`)**: Waits in total silence until the
 *   user actually starts speaking, then fires [onSpeechDetected] with the 320 ms pre-roll PCM so
 *   on-device / fallback recognition only runs when speech is present (never looping in silence).
 */
class SilentAudioCapture(
    private val captureFullUtterance: Boolean,
    private val initialPreRoll: ShortArray? = null,
    private val onLevel: (Float) -> Unit,
    private val onSpeechDetected: (preRollPcm: ShortArray) -> Unit,
    private val onUtteranceWav: (wavBytes: ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "arin-silent-vad").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread = null
    }

    private fun loop() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            main.post { onError("Audio capture unavailable on this device.") }
            return
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, FRAME_SAMPLES * 8),
            )
        } catch (e: SecurityException) {
            main.post { onError("Arin needs microphone permission for voice mode.") }
            return
        } catch (e: Exception) {
            main.post { onError("Could not start microphone: ${e.message ?: "unknown error"}") }
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            main.post { onError("Microphone failed to initialize.") }
            return
        }

        val aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
            } else null
        }.getOrNull()
        val ns = runCatching {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
            } else null
        }.getOrNull()
        val agc = runCatching {
            if (AutomaticGainControl.isAvailable()) {
                AutomaticGainControl.create(rec.audioSessionId)?.apply { enabled = true }
            } else null
        }.getOrNull()

        val frame = ShortArray(FRAME_SAMPLES) // 20 ms at 16 kHz
        val preRollRing = ShortArray(PRE_ROLL_SAMPLES)
        var preRollPos = 0
        var preRollFilled = false

        // Seed the pre-roll if we just transitioned from a barge-in interruption.
        val utterancePcm = ByteArrayOutputStream(SAMPLE_RATE * 4)
        var inSpeech = false
        if (initialPreRoll != null && initialPreRoll.isNotEmpty()) {
            appendShorts(utterancePcm, initialPreRoll, initialPreRoll.size)
            inSpeech = true
        }

        var noiseFloor = BASE_NOISE_FLOOR
        var voicedFrames = if (inSpeech) START_FRAMES else 0
        var silenceFrames = 0
        var totalSpeechFrames = if (inSpeech) initialPreRoll!!.size / FRAME_SAMPLES else 0

        try {
            rec.startRecording()
            while (running) {
                val read = rec.read(frame, 0, frame.size)
                if (read <= 0) continue

                val rms = computeRms(frame, read)
                val zcr = computeZcr(frame, read)
                val normLevel = ((rms - 120.0) / 3800.0).toFloat().coerceIn(0f, 1f)
                main.post { if (running) onLevel(normLevel) }

                val threshold = maxOf(MIN_SPEECH_RMS, noiseFloor * SPEECH_MARGIN)
                val isVoiceFrame = isSpeechEnergy(rms, zcr, threshold)

                if (!inSpeech) {
                    // Track ambient noise floor gently when quiet.
                    if (!isVoiceFrame) {
                        noiseFloor = (noiseFloor * 0.94 + rms * 0.06).coerceIn(150.0, 2600.0)
                    }
                    // Write into circular 320 ms pre-roll buffer.
                    for (i in 0 until read) {
                        preRollRing[preRollPos] = frame[i]
                        preRollPos++
                        if (preRollPos >= preRollRing.size) {
                            preRollPos = 0
                            preRollFilled = true
                        }
                    }

                    if (isVoiceFrame) {
                        voicedFrames++
                        if (voicedFrames >= START_FRAMES) {
                            val preRoll = snapshotRing(preRollRing, preRollPos, preRollFilled)
                            if (!captureFullUtterance) {
                                // Hand off silently to on-device/fallback speech recognizer with pre-roll.
                                running = false
                                main.post { onSpeechDetected(preRoll) }
                                break
                            }
                            inSpeech = true
                            silenceFrames = 0
                            totalSpeechFrames = preRoll.size / FRAME_SAMPLES
                            utterancePcm.reset()
                            appendShorts(utterancePcm, preRoll, preRoll.size)
                            main.post { if (running) onSpeechDetected(preRoll) }
                        }
                    } else {
                        voicedFrames = 0
                    }
                } else {
                    // Actively recording an utterance for Custom API / Whisper STT.
                    appendShorts(utterancePcm, frame, read)
                    totalSpeechFrames++

                    if (isVoiceFrame) {
                        silenceFrames = 0
                    } else {
                        silenceFrames++
                    }

                    val reachedSilenceEnd = silenceFrames >= END_SILENCE_FRAMES && totalSpeechFrames >= MIN_UTTERANCE_FRAMES
                    val reachedMaxLength = totalSpeechFrames >= MAX_UTTERANCE_FRAMES
                    if (reachedSilenceEnd || reachedMaxLength) {
                        val wav = pcm16ToWav(utterancePcm.toByteArray(), SAMPLE_RATE)
                        running = false
                        main.post {
                            onLevel(0f)
                            onUtteranceWav(wav)
                        }
                        break
                    }
                }
            }
        } catch (_: Exception) {
            // Stopped cleanly or mic reclaimed.
        } finally {
            runCatching { rec.stop() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { agc?.release() }
            runCatching { rec.release() }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = 320 // 20 ms
        const val PRE_ROLL_SAMPLES = 5_120 // 320 ms pre-roll so first syllable is never clipped

        private const val BASE_NOISE_FLOOR = 350.0
        private const val MIN_SPEECH_RMS = 650.0
        private const val SPEECH_MARGIN = 2.1
        private const val START_FRAMES = 5 // 100 ms sustained speech to trigger
        private const val MIN_UTTERANCE_FRAMES = 18 // 360 ms minimum utterance
        private const val END_SILENCE_FRAMES = 42 // 840 ms natural pause ends turn
        private const val MAX_UTTERANCE_FRAMES = 1_500 // 30 s safety cap

        fun computeRms(samples: ShortArray, count: Int = samples.size): Double {
            if (count <= 0) return 0.0
            var sum = 0.0
            for (i in 0 until count) {
                val s = samples[i].toDouble()
                sum += s * s
            }
            return sqrt(sum / count)
        }

        /** Zero-crossing rate helps separate real human speech from low-frequency bumps or hiss. */
        fun computeZcr(samples: ShortArray, count: Int = samples.size): Double {
            if (count <= 1) return 0.0
            var crossings = 0
            for (i in 1 until count) {
                if ((samples[i] >= 0 && samples[i - 1] < 0) || (samples[i] < 0 && samples[i - 1] >= 0)) {
                    crossings++
                }
            }
            return crossings.toDouble() / (count - 1)
        }

        /** True when energy exceeds [threshold] and zero-crossing rate sits in the human vocal band. */
        fun isSpeechEnergy(rms: Double, zcr: Double, threshold: Double): Boolean =
            rms > threshold && zcr in 0.01..0.48

        private fun snapshotRing(ring: ShortArray, pos: Int, filled: Boolean): ShortArray {
            if (!filled) return ring.copyOfRange(0, pos)
            val out = ShortArray(ring.size)
            val firstPart = ring.size - pos
            System.arraycopy(ring, pos, out, 0, firstPart)
            System.arraycopy(ring, 0, out, firstPart, pos)
            return out
        }

        private fun appendShorts(out: ByteArrayOutputStream, samples: ShortArray, count: Int) {
            for (i in 0 until count) {
                val v = samples[i].toInt()
                out.write(v and 0xFF)
                out.write((v ushr 8) and 0xFF)
            }
        }

        /** Wraps raw 16-bit signed little-endian mono PCM into a standard RIFF/WAVE byte array. */
        fun pcm16ToWav(pcmBytes: ByteArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
            val dataSize = pcmBytes.size
            val chunkSize = 36 + dataSize
            val byteRate = sampleRate * 2 // mono * 16-bit
            val header = ByteArray(44)
            fun putAscii(offset: Int, s: String) {
                for (i in s.indices) header[offset + i] = s[i].code.toByte()
            }
            fun putIntLE(offset: Int, v: Int) {
                header[offset] = (v and 0xFF).toByte()
                header[offset + 1] = ((v ushr 8) and 0xFF).toByte()
                header[offset + 2] = ((v ushr 16) and 0xFF).toByte()
                header[offset + 3] = ((v ushr 24) and 0xFF).toByte()
            }
            fun putShortLE(offset: Int, v: Int) {
                header[offset] = (v and 0xFF).toByte()
                header[offset + 1] = ((v ushr 8) and 0xFF).toByte()
            }

            putAscii(0, "RIFF")
            putIntLE(4, chunkSize)
            putAscii(8, "WAVE")
            putAscii(12, "fmt ")
            putIntLE(16, 16) // PCM fmt chunk size
            putShortLE(20, 1) // PCM format
            putShortLE(22, 1) // Mono
            putIntLE(24, sampleRate)
            putIntLE(28, byteRate)
            putShortLE(32, 2) // Block align
            putShortLE(34, 16) // Bits per sample
            putAscii(36, "data")
            putIntLE(40, dataSize)

            return ByteArray(44 + dataSize).also { wav ->
                System.arraycopy(header, 0, wav, 0, 44)
                System.arraycopy(pcmBytes, 0, wav, 44, dataSize)
            }
        }
    }
}
