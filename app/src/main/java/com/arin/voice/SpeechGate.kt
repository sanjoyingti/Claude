package com.arin.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor

/**
 * Low-latency barge-in detector (~180–220 ms trigger time) that listens while Arin is speaking so
 * the user can interrupt naturally by talking without tapping.
 *
 * Uses 20 ms frames (`VOICE_COMMUNICATION` + hardware `AcousticEchoCanceler` + `NoiseSuppressor`),
 * an adaptive echo floor, and a 320 ms circular pre-roll PCM buffer so the user's opening syllable
 * is preserved and handed directly into the listening pipeline on interruption.
 */
class SpeechGate(private val onSpeech: (preRollPcm: ShortArray) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "arin-bargein-vad").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        thread = null
    }

    private fun loop() {
        val rate = SilentAudioCapture.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) return
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, FRAME_SAMPLES * 8),
            )
        } catch (_: SecurityException) {
            return
        } catch (_: Exception) {
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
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

        val buf = ShortArray(FRAME_SAMPLES) // 20 ms at 16 kHz
        val preRollRing = ShortArray(SilentAudioCapture.PRE_ROLL_SAMPLES)
        var ringPos = 0
        var ringFilled = false

        var voiced = 0
        var echoFloor = 0.0
        var calib = 0
        try {
            rec.startRecording()
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue

                // Continuously capture 320 ms pre-roll so interruption never clips the first word.
                for (i in 0 until n) {
                    preRollRing[ringPos] = buf[i]
                    ringPos++
                    if (ringPos >= preRollRing.size) {
                        ringPos = 0
                        ringFilled = true
                    }
                }

                val rms = SilentAudioCapture.computeRms(buf, n)
                val zcr = SilentAudioCapture.computeZcr(buf, n)

                // Fast initial calibration (~120 ms) to learn Arin's speaker echo level.
                if (calib < CALIB_FRAMES) {
                    echoFloor = maxOf(echoFloor, rms)
                    calib++
                    continue
                }

                val threshold = maxOf(THRESHOLD, echoFloor * MARGIN)
                if (SilentAudioCapture.isSpeechEnergy(rms, zcr, threshold)) {
                    voiced++
                    if (voiced >= FRAMES_TO_TRIGGER) {
                        val preRoll = snapshotRing(preRollRing, ringPos, ringFilled)
                        running = false
                        main.post { onSpeech(preRoll) }
                        break
                    }
                } else {
                    voiced = 0
                    // Gently adapt echo floor as Arin's playback loudness varies.
                    echoFloor = (echoFloor * 0.90 + rms * 0.10).coerceIn(200.0, 5000.0)
                }
            }
        } catch (_: Exception) {
            // Mic unavailable or reclaimed by capture: stop gating cleanly.
        } finally {
            runCatching { rec.stop() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { rec.release() }
        }
    }

    private fun snapshotRing(ring: ShortArray, pos: Int, filled: Boolean): ShortArray {
        if (!filled) return ring.copyOfRange(0, pos)
        val out = ShortArray(ring.size)
        val firstPart = ring.size - pos
        System.arraycopy(ring, pos, out, 0, firstPart)
        System.arraycopy(ring, 0, out, firstPart, pos)
        return out
    }

    companion object {
        private const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
        // Absolute floor for 16-bit PCM RMS so a quiet room never false-triggers.
        private const val THRESHOLD = 1850.0
        // User's voice must clearly exceed the learned speaker echo floor.
        private const val MARGIN = 1.65
        // ~120 ms fast calibration (6 x 20 ms).
        private const val CALIB_FRAMES = 6
        // ~160 ms of sustained speech energy (8 x 20 ms) -> instant, natural barge-in.
        private const val FRAMES_TO_TRIGGER = 8
    }
}
