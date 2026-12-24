package com.arin.player.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.arin.player.online.isNetworkUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

interface AudioSource : Closeable {
    /** 16 kHz mono audio of [startMs, endMs); null when this source can't read the video. */
    suspend fun read(startMs: Long, endMs: Long): FloatArray?
    override fun close() {}
}

/**
 * Reads audio with the phone's own decoders. Every sample is put at its own time stamp, so gaps in the sound track
 * can't make the subtitles drift.
 */
class MediaCodecAudioSource(
    private val context: Context,
    private val uri: Uri,
    private val headers: Map<String, String> = emptyMap(),
) : AudioSource {
    // Kept open so subtitles can still be made after the app that shared the file took its permission back.
    private val held: ParcelFileDescriptor? =
        if (isNetworkUri(uri)) null else runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
    private val heldLock = Mutex()
    @Volatile private var worked = false

    override fun close() {
        runCatching { held?.close() }
    }

    override suspend fun read(startMs: Long, endMs: Long): FloatArray? = withContext(Dispatchers.IO) {
        try {
            decode(startMs, endMs, useHeld = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val second = if (held == null) null else try {
                heldLock.withLock { decode(startMs, endMs, useHeld = true) }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            }
            // It has worked before, so this is a passing problem: try again later instead of switching decoder.
            if (second == null && worked) throw IOException("Couldn't read the sound: ${e.message}", e)
            second
        }
    }?.also { worked = true }

    private suspend fun decode(startMs: Long, endMs: Long, useHeld: Boolean): FloatArray? = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (useHeld) extractor.setDataSource(held!!.fileDescriptor)
            else extractor.setDataSource(context, uri, headers.ifEmpty { null })
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return@withContext null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0)
            codec.start()

            val startUs = startMs * 1000
            val endUs = endMs * 1000
            // start a little early: the first packets after a jump can be muffled
            extractor.seekTo(maxOf(0, startUs - 200_000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var isFloat = false
            var out = FloatArray(((endUs - startUs) * rate / 1_000_000).toInt())
            var next = Long.MIN_VALUE // where the next buffer continues, in samples from startUs
            var last = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var idleSince = System.nanoTime()
            while (true) {
                ensureActive()
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        val t = extractor.sampleTime
                        if (n < 0 || t > endUs + 500_000) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, t, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    val newRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    isFloat = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    if (newRate != rate) {
                        // mostly the very first message, when there is nothing to convert yet
                        val before = if (last > 0) resample(out.copyOf(last), rate, newRate) else null
                        out = FloatArray(0) // free it before the new one is made
                        out = FloatArray(((endUs - startUs) * newRate / 1_000_000).toInt())
                        before?.copyInto(out, 0, 0, minOf(before.size, out.size))
                        last = minOf(before?.size ?: 0, out.size)
                        rate = newRate
                        next = Long.MIN_VALUE
                    }
                } else if (o >= 0) {
                    idleSince = System.nanoTime()
                    if (info.size > 0) {
                        val b = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        b.position(info.offset).limit(info.offset + info.size)
                        val frames = info.size / ((if (isFloat) 4 else 2) * channels)
                        var at = (info.presentationTimeUs - startUs) * rate / 1_000_000
                        // small rounding differences are not gaps
                        if (next != Long.MIN_VALUE && kotlin.math.abs(at - next) < rate / 25) at = next
                        next = at + frames
                        for (k in 0 until frames) {
                            val v = mono(b, channels, isFloat)
                            val pos = at + k
                            if (pos >= 0 && pos < out.size) {
                                out[pos.toInt()] = v
                                if (pos >= last) last = pos.toInt() + 1
                            }
                        }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || info.presentationTimeUs > endUs) break
                } else if (System.nanoTime() - idleSince > 12_000_000_000L) {
                    if (inputDone) break
                    throw IOException("the decoder stopped answering")
                }
            }
            resample(if (last == out.size) out else out.copyOf(last), rate, SAMPLE_RATE)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    /** One mono sample. In surround sound the voices sit in the centre channel, so that one counts most. */
    private fun mono(b: ByteBuffer, channels: Int, isFloat: Boolean): Float {
        var sum = 0f
        for (c in 0 until channels) {
            val v = if (isFloat) b.float else b.short / 32768f
            sum += v * when {
                channels < 5 -> 1f / channels
                c == 2 -> 0.7f
                c < 2 -> 0.3f
                c == 3 && channels != 5 -> 0f // subwoofer
                else -> 0.1f
            }
        }
        return sum
    }
}

/** For formats Android can't decode: VLC converts the whole sound track to a WAV file in the background. */
class VlcAudioSource(
    private val context: Context,
    private val libVlc: LibVLC,
    private val uri: Uri,
    private val headers: Map<String, String> = emptyMap(),
) : AudioSource {
    private val wav = File(context.cacheDir, "vlc_audio_${System.nanoTime()}.wav")
    private val finished = CompletableDeferred<Boolean>()
    private var pfd: ParcelFileDescriptor? = null
    private var player: MediaPlayer? = null
    @Volatile private var dataOffset = -1L

    fun start() {
        context.cacheDir.listFiles { f -> f.name.startsWith("vlc_audio") }?.forEach { it.delete() }
        val media = if (isNetworkUri(uri)) {
            Media(libVlc, uri).apply {
                headers.forEach { (k, v) ->
                    when (k.lowercase(Locale.ROOT)) {
                        "user-agent" -> addOption(":http-user-agent=$v")
                        "referer" -> addOption(":http-referrer=$v")
                    }
                }
            }
        } else {
            val fd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            if (fd == null) {
                finished.complete(false)
                return
            }
            pfd = fd
            Media(libVlc, fd.fileDescriptor)
        }
        media.addOption(
            ":sout=#transcode{vcodec=none,scodec=none,acodec=s16l,channels=1,samplerate=$SAMPLE_RATE}" +
                ":std{access=file,mux=wav,dst=${wav.absolutePath}}",
        )
        media.addOption(":no-sout-video")
        media.addOption(":no-sout-spu")
        media.addOption(":sout-keep")
        val p = MediaPlayer(media)
        media.release()
        p.setEventListener { e ->
            when (e.type) {
                MediaPlayer.Event.EndReached -> finished.complete(true)
                MediaPlayer.Event.EncounteredError -> finished.complete(false)
            }
        }
        player = p
        p.play()
    }

    override suspend fun read(startMs: Long, endMs: Long): FloatArray? = withContext(Dispatchers.IO) {
        val bytesPerMs = SAMPLES_PER_MS * 2L
        var size = -1L
        var grew = System.nanoTime()
        while (true) {
            ensureActive()
            val at = findDataOffset()
            if (finished.isCompleted || (at > 0 && wav.length() >= at + endMs * bytesPerMs)) break
            if (wav.length() != size) {
                size = wav.length()
                grew = System.nanoTime()
            } else if (System.nanoTime() - grew > 90_000_000_000L) {
                throw IOException("Reading the sound took too long — trying again")
            }
            delay(300)
        }
        val at = findDataOffset()
        if (at <= 0) return@withContext null
        RandomAccessFile(wav, "r").use { f ->
            val from = at + startMs * bytesPerMs
            val to = minOf(at + endMs * bytesPerMs, f.length())
            if (to <= from) return@withContext FloatArray(0)
            val raw = ByteArray(((to - from) / 2 * 2).toInt())
            f.seek(from)
            f.readFully(raw)
            val s = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            FloatArray(s.remaining()) { s.get(it) / 32768f }
        }
    }

    private fun findDataOffset(): Long {
        if (dataOffset > 0) return dataOffset
        if (!wav.exists() || wav.length() < 44) return -1
        RandomAccessFile(wav, "r").use { f ->
            val head = ByteArray(minOf(4096L, f.length()).toInt())
            f.readFully(head)
            val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            if (String(head, 0, 4) != "RIFF" || String(head, 8, 4) != "WAVE") return -1
            var p = 12
            while (p + 8 <= head.size) {
                if (String(head, p, 4) == "data") {
                    dataOffset = p + 8L
                    return dataOffset
                }
                val size = b.getInt(p + 4)
                if (size < 0) return -1
                p += 8 + size + (size and 1)
            }
        }
        return -1
    }

    override fun close() {
        player?.run {
            setEventListener(null)
            stop()
            release()
        }
        player = null
        runCatching { pfd?.close() }
        wav.delete()
    }
}
