package com.arin.player.engine

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import com.k2fsa.sherpa.onnx.AudioTagging
import com.k2fsa.sherpa.onnx.AudioTaggingConfig
import com.k2fsa.sherpa.onnx.AudioTaggingModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What one of the sherpa engines heard: pieces of words and the second at which each one starts. */
class Tokens(val lang: String, val text: String, val tokens: Array<String>, val times: FloatArray)

private const val VAD = 1
private const val TAG = 2
private const val FAST = 3
private const val JAPANESE = 4
private const val WORLD = 5
private const val WHISPER = 6
private const val WHISPER_LANGUAGE = 7
private const val RELEASE = 8
private const val PID = 9

/**
 * All speech and sound models run here, in a process of their own. They are big native libraries: when one of them
 * breaks down or needs too much memory, Android ends this process only. The video plays on, and [Speech] starts it again.
 */
class SpeechService : Service() {
    private var vad: Vad? = null
    private var tagger: AudioTagging? = null
    private var fast: OfflineRecognizer? = null
    private var japanese: OfflineRecognizer? = null
    private var world: OfflineRecognizer? = null
    private var whisper = 0L
    private var whisperPath = ""
    private val vadLock = Any()
    private val tagLock = Any()
    private val listenLock = Any()

    override fun onBind(intent: Intent?): IBinder = binder

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code !in VAD..PID || reply == null) return super.onTransact(code, data, reply, flags)
            try {
                reply.writeInt(1)
                answer(code, data, reply)
            } catch (e: Throwable) {
                reply.setDataPosition(0)
                reply.setDataSize(0)
                reply.writeInt(0)
                reply.writeString(e.message ?: e.javaClass.simpleName)
            }
            return true
        }
    }

    private fun answer(code: Int, data: Parcel, reply: Parcel) {
        when (code) {
            VAD -> reply.writeFloatArray(probabilities(readPcm(data)))
            TAG -> {
                val pcm = readPcm(data)
                val events = synchronized(tagLock) {
                    val t = tagger ?: AudioTagging(
                        assets,
                        AudioTaggingConfig(AudioTaggingModelConfig(ced = "sounds.int8.onnx", numThreads = 1), "sound_labels.csv", 20),
                    ).also { tagger = it }
                    val s = t.createStream()
                    try {
                        // the model can't take less than a moment
                        s.acceptWaveform(if (pcm.size < SAMPLE_RATE / 2) pcm.copyOf(SAMPLE_RATE / 2) else pcm, SAMPLE_RATE)
                        t.compute(s, 20)
                    } finally {
                        s.release()
                    }
                }
                reply.writeIntArray(IntArray(events.size) { events[it].index })
                reply.writeFloatArray(FloatArray(events.size) { events[it].prob })
            }
            FAST -> {
                val dir = File(data.readString()!!)
                write(reply, listen(readPcm(data)) {
                    fast ?: recognizer(
                        OfflineModelConfig(
                            senseVoice = OfflineSenseVoiceModelConfig(File(dir, "model.int8.onnx").path, "auto", true),
                            tokens = File(dir, "tokens.txt").path, numThreads = 4, provider = "cpu",
                        ),
                    ).also { fast = it }
                })
            }
            JAPANESE -> {
                val dir = File(data.readString()!!)
                write(reply, listen(readPcm(data)) {
                    japanese ?: recognizer(
                        OfflineModelConfig(
                            transducer = OfflineTransducerModelConfig(
                                File(dir, JapaneseModel.ENCODER).path, File(dir, JapaneseModel.DECODER).path, File(dir, JapaneseModel.JOINER).path,
                            ),
                            tokens = File(dir, "tokens.txt").path, numThreads = 4, provider = "cpu",
                        ),
                    ).also { japanese = it }
                })
            }
            WORLD -> {
                val dir = File(data.readString()!!)
                write(reply, listen(readPcm(data)) {
                    world ?: recognizer(
                        OfflineModelConfig(
                            omnilingual = OfflineOmnilingualAsrCtcModelConfig(File(dir, "model.int8.onnx").path),
                            tokens = File(dir, "tokens.txt").path, numThreads = 4, provider = "cpu",
                        ),
                    ).also { world = it }
                })
            }
            WHISPER -> synchronized(listenLock) {
                val ctx = whisper(data)
                val translate = data.readInt() == 1
                val lang = data.readString()!!
                val attempt = data.readInt()
                reply.writeByteArray(WhisperLib.transcribe(ctx, readPcm(data), translate, lang, attempt) ?: throw IOException("The offline model failed on this part"))
            }
            WHISPER_LANGUAGE -> synchronized(listenLock) { reply.writeString(WhisperLib.language(whisper(data), readPcm(data))) }
            RELEASE -> {
                synchronized(vadLock) {
                    vad?.release()
                    vad = null
                }
                synchronized(tagLock) {
                    tagger?.release()
                    tagger = null
                }
                synchronized(listenLock) {
                    listOf(fast, japanese, world).forEach { it?.release() }
                    fast = null
                    japanese = null
                    world = null
                    if (whisper != 0L) WhisperLib.freeContext(whisper)
                    whisper = 0
                    whisperPath = ""
                }
            }
            PID -> reply.writeInt(Process.myPid())
        }
    }

    private fun probabilities(pcm: FloatArray): FloatArray = synchronized(vadLock) {
        val v = vad ?: Vad(
            assets, VadModelConfig(sileroVadModelConfig = SileroVadModelConfig(model = "silero_vad.onnx"), sampleRate = SAMPLE_RATE),
        ).also { vad = it }
        v.reset()
        val window = 512
        FloatArray(pcm.size / window) { v.compute(pcm.copyOfRange(it * window, (it + 1) * window)) }
    }

    private fun recognizer(model: OfflineModelConfig) =
        OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = model, decodingMethod = "greedy_search"))

    private fun listen(pcm: FloatArray, engine: () -> OfflineRecognizer): Tokens = synchronized(listenLock) {
        if (pcm.size < SAMPLE_RATE / 10) return Tokens("", "", emptyArray(), FloatArray(0))
        val r = engine()
        val s = r.createStream()
        try {
            s.acceptWaveform(pcm, SAMPLE_RATE)
            r.decode(s)
            val x = r.getResult(s)
            Tokens(x.lang, x.text, x.tokens, x.timestamps)
        } finally {
            s.release()
        }
    }

    private fun write(reply: Parcel, t: Tokens) {
        reply.writeString(t.lang)
        reply.writeString(t.text)
        reply.writeStringArray(t.tokens)
        reply.writeFloatArray(t.times)
    }

    private fun whisper(data: Parcel): Long {
        val path = data.readString()!!
        val aheads = data.readInt()
        if (whisper == 0L || whisperPath != path) {
            if (whisper != 0L) WhisperLib.freeContext(whisper)
            WhisperLib.loadBackends(applicationInfo.nativeLibraryDir)
            whisper = WhisperLib.initContext(path, aheads)
            whisperPath = path
            if (whisper == 0L) throw IOException("Couldn't load the offline model — try downloading it again")
        }
        return whisper
    }

    private fun readPcm(data: Parcel): FloatArray {
        val b = File(data.readString()!!).readBytes()
        return FloatArray(b.size / 4).also { ByteBuffer.wrap(b).order(ByteOrder.nativeOrder()).asFloatBuffer().get(it) }
    }
}

/** The app's side of [SpeechService]. All calls wait for the answer; never call them on the main thread. */
object Speech {
    private lateinit var app: Context
    @Volatile private var binder: IBinder? = null
    @Volatile private var ready = CountDownLatch(1)
    private var bound = false
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "speech-watchdog").apply { isDaemon = true } }

    /** Audio on which the service broke down, and how often. */
    private val broken = ConcurrentHashMap<Int, Int>()

    fun init(context: Context) {
        if (!::app.isInitialized) app = context.applicationContext
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binder = service
            ready.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName?) = lost()

        override fun onBindingDied(name: ComponentName?) {
            rebind()
        }
    }

    @Synchronized
    private fun lost() {
        if (binder != null || ready.count == 0L) {
            binder = null
            ready = CountDownLatch(1)
        }
    }

    @Synchronized
    private fun rebind() {
        lost()
        if (bound) runCatching { app.unbindService(connection) }
        bound = false
    }

    @Synchronized
    private fun bind() {
        if (bound) return
        bound = app.bindService(Intent(app, SpeechService::class.java), connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
    }

    private fun service(): IBinder {
        repeat(3) {
            binder?.takeIf { it.isBinderAlive }?.let { return it }
            bind()
            ready.await(15, TimeUnit.SECONDS)
            binder?.takeIf { it.isBinderAlive }?.let { return it }
            rebind()
        }
        throw IOException("The speech engine is starting again")
    }

    /**
     * One question to the service. When it breaks down on the same audio twice, that audio is skipped ([skipped]),
     * so one bad moment can't stop the whole video.
     */
    private fun <T> ask(code: Int, pcm: FloatArray, skipped: T, fill: (Parcel) -> Unit = {}, read: (Parcel) -> T): T {
        val id = pcm.contentHashCode() * 31 + code
        if ((broken[id] ?: 0) >= 2) return skipped
        val s = service()
        val dir = File(app.cacheDir, "speech").apply { mkdirs() }
        val file = File.createTempFile("pcm", ".f32", dir)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var guard: java.util.concurrent.ScheduledFuture<*>? = null
        try {
            val b = ByteBuffer.allocate(pcm.size * 4).order(ByteOrder.nativeOrder())
            b.asFloatBuffer().put(pcm)
            file.writeBytes(b.array())
            fill(data)
            data.writeString(file.path)
            // nothing may hang for ever: a service that doesn't answer is ended and started again
            val pid = pidOf(s)
            guard = watchdog.schedule({ if (pid > 0) Process.killProcess(pid) }, TIME_LIMIT_S, TimeUnit.SECONDS)
            s.transact(code, data, reply, 0)
            if (reply.readInt() != 1) throw IOException(reply.readString() ?: "The speech engine failed")
            return read(reply)
        } catch (e: DeadObjectException) {
            broken.merge(id, 1, Int::plus)
            lost()
            throw IOException("The speech engine was started again")
        } finally {
            guard?.cancel(false)
            data.recycle()
            reply.recycle()
            file.delete()
        }
    }

    private fun pidOf(s: IBinder): Int {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            s.transact(PID, data, reply, 0)
            return if (reply.readInt() == 1) reply.readInt() else 0
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun tokens(p: Parcel) = Tokens(p.readString().orEmpty(), p.readString().orEmpty(), p.createStringArray() ?: emptyArray(), p.createFloatArray() ?: FloatArray(0))

    private val NOTHING = Tokens("", "", emptyArray(), FloatArray(0))

    fun voice(pcm: FloatArray): FloatArray? = ask(VAD, pcm, null) { it.createFloatArray() }

    fun tag(pcm: FloatArray): List<Pair<Int, Float>> = ask(TAG, pcm, emptyList()) {
        val i = it.createIntArray() ?: IntArray(0)
        val p = it.createFloatArray() ?: FloatArray(0)
        i.zip(p.toList())
    }

    fun fast(dir: File, pcm: FloatArray): Tokens = ask(FAST, pcm, NOTHING, { it.writeString(dir.path) }, ::tokens)

    fun japanese(dir: File, pcm: FloatArray): Tokens = ask(JAPANESE, pcm, NOTHING, { it.writeString(dir.path) }, ::tokens)

    fun world(dir: File, pcm: FloatArray): Tokens = ask(WORLD, pcm, NOTHING, { it.writeString(dir.path) }, ::tokens)

    fun whisper(model: File, aheads: Int, pcm: FloatArray, translate: Boolean, lang: String, attempt: Int): String =
        ask(WHISPER, pcm, "$lang\n", {
            it.writeString(model.path)
            it.writeInt(aheads)
            it.writeInt(if (translate) 1 else 0)
            it.writeString(lang)
            it.writeInt(attempt)
        }) { String(it.createByteArray() ?: ByteArray(0), Charsets.UTF_8) }

    fun whisperLanguage(model: File, aheads: Int, pcm: FloatArray): String? = ask(WHISPER_LANGUAGE, pcm, null, {
        it.writeString(model.path)
        it.writeInt(aheads)
    }) { it.readString() }

    /** Frees the memory of all models by ending the service. */
    @Synchronized
    fun release() {
        if (!::app.isInitialized || !bound) return
        val s = binder
        if (s != null) runCatching {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            s.transact(RELEASE, data, reply, 0)
            data.recycle()
            reply.recycle()
        }
        rebind()
        runCatching { File(app.cacheDir, "speech").listFiles()?.forEach { it.delete() } }
    }

    private const val TIME_LIMIT_S = 240L
}
