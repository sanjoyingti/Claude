package com.arin.player.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.arin.player.data.Cue
import com.arin.player.data.EngineMode
import com.arin.player.data.Session
import com.arin.player.data.Settings
import com.arin.player.data.SpokenLanguage
import com.arin.player.data.SubtitleCache
import com.arin.player.online.PlaybackSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.videolan.libvlc.LibVLC
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * Makes the subtitles of one video, piece by piece, starting where the user is watching. It lives in [SubtitleHub],
 * not in the screen, so it goes on when the app is minimised.
 */
class SubtitleEngine(context: Context, val source: PlaybackSource, val language: SpokenLanguage) : PipelineHost {
    private val ctx = context.applicationContext
    private val settings = Settings(ctx)
    private val models = ModelManager(ctx)
    private val cache = SubtitleCache(ctx.filesDir)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + Session.survive(ctx))
    private val detector = SileroDetector()
    private val sounds = SoundCaptions(
        SoundCaptions.readKinds(ctx.assets.open("sounds.txt").bufferedReader().use { it.readText() }), Speech::tag, detector,
    )
    private val pipeline = Pipeline(this, detector, language, sounds = sounds)
    private val fastLanguages: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Where somebody talks, per piece, as the sound model hears it. */
    private val talk = ConcurrentHashMap<Int, List<LongRange>>()
    private val refused = ConcurrentHashMap<String, Int>()
    private val soundWake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var soundsBroken = false

    val cues = MutableStateFlow<List<Cue>>(emptyList())
    val status = MutableStateFlow("Waiting for video…")
    val languages = MutableStateFlow<List<String>>(emptyList())
    val progress = MutableStateFlow(0f)
    val coverage = MutableStateFlow(BooleanArray(0))
    val eta = MutableStateFlow("")
    /** What Undo would take back, or null. */
    val undoLabel = MutableStateFlow<String?>(null)
    /** Stretches that are being made again right now. */
    val remaking = MutableStateFlow<List<LongRange>>(emptyList())
    /** True while there is work left; keeps the background service alive. */
    val busy = MutableStateFlow(false)

    private class RangeJob(val range: LongRange, val attempt: Int) {
        @Volatile var cancelled = false
    }

    private var store: SubtitleStore? = null
    private var key = ""
    private var durationMs = 0L
    private var pieces = 0
    @Volatile private var positionMs = 0L
    @Volatile private var paused = false
    /** Set by the player screen; without anyone watching, the engine gives up after a while when nothing works. */
    @Volatile var watched = true
    /** True as long as the player screen exists, also while the app is minimised. */
    @Volatile var attached = true
    @Volatile private var lastSuccess = 0L

    private val inFlight = HashSet<Int>()
    private val failedAt = HashMap<Int, Long>()
    private val redo = HashSet<Int>()
    private val jobs = ArrayList<RangeJob>()
    private val running = HashSet<RangeJob>()
    private val attempts = HashMap<Long, Int>()
    private val edges = ConcurrentHashMap<Int, Long>()
    private val pieceLang = ConcurrentHashMap<Int, String>()
    private val pieceLines = ConcurrentHashMap<Int, Int>()
    private val finishTimes = ArrayDeque<Long>()
    private val pausedUntil = ConcurrentHashMap<String, Long>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val saveLock = Mutex()

    private val audioUri = source.audioUri ?: source.uri
    private val primary = MediaCodecAudioSource(ctx, audioUri, source.headers)
    private val vlcLock = Mutex()
    private var libVlc: LibVLC? = null
    private var vlc: VlcAudioSource? = null
    @Volatile private var useVlc = false

    @Synchronized
    fun start(lengthMs: Long) {
        if (pieces > 0 || lengthMs <= 0) return
        durationMs = lengthMs
        pieces = ((lengthMs + PIECE_MS - 1) / PIECE_MS).toInt()
        key = cache.key("${source.cacheId}|${language.code}", lengthMs)
        store = SubtitleStore(pieces, cache.load(key))
        lastSuccess = System.currentTimeMillis()
        publish()
        status.value = "Getting ready…"
        updateBusy()
        repeat(WORKERS) { scope.launch { work() } }
        scope.launch { nameSounds() }
        scope.launch { translateWaiting() }
    }

    fun onPosition(ms: Long) {
        val jumped = kotlin.math.abs(ms - positionMs) > PIECE_MS
        positionMs = ms
        if (jumped) wake.trySend(Unit)
    }

    /** "Stop" in the notification. Opening the video again goes on from there. */
    fun pause() {
        paused = true
        status.value = "Paused — open the video to go on"
        updateBusy()
    }

    fun resume() {
        if (!paused) return
        paused = false
        lastSuccess = System.currentTimeMillis()
        updateBusy()
        repeat(WORKERS) { wake.trySend(Unit) }
        soundWake.trySend(Unit)
    }

    fun stop() {
        busy.value = false
        scope.cancel()
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        kotlinx.coroutines.GlobalScope.launch(Dispatchers.IO) {
            primary.close()
            withContext(Dispatchers.Main) {
                vlc?.close()
                libVlc?.release()
            }
            // not when the next video already uses the models
            if (SubtitleHub.current.value == null) Speech.release()
        }
    }

    // ---- what the user can change ----

    /** Deletes the lines in [range] and leaves it empty. */
    fun delete(range: LongRange) = edit {
        cancelJobs(range)
        it.clear(range, "Deleted ${times(range)}")
    }

    /** Deletes the lines in [range] and listens to it again, in another way than last time. */
    fun remake(range: LongRange) = edit { s ->
        cancelJobs(range)
        s.clear(range, "Made ${times(range)} again")
        val slot = (range.first + range.last) / 2 / 5000
        val attempt = (attempts[slot] ?: 0) + 1
        attempts[slot] = attempt
        jobs += RangeJob(range, attempt)
        showJobs()
    }

    /** Throws all lines away and makes the whole video again. */
    fun startOver() = edit { s ->
        jobs.forEach { it.cancelled = true }
        jobs.clear()
        s.startOver("Started all over")
        forgetPieces()
        status.value = "Starting over…"
        showJobs()
    }

    /** Takes back the last delete, remake or start-over. */
    fun undo() = edit { s ->
        val step = s.undo() ?: return@edit
        cancelJobs(step.startMs..step.endMs)
        if (step.done != null) forgetPieces()
        showJobs()
    }

    private fun forgetPieces() {
        failedAt.clear()
        talk.clear()
        redo.clear()
        pieceLang.clear()
        pieceLines.clear()
        synchronized(finishTimes) { finishTimes.clear() }
        eta.value = ""
    }

    private fun edit(change: (SubtitleStore) -> Unit) {
        synchronized(this) { change(store ?: return) }
        resume()
        publish()
        save()
        updateBusy()
        repeat(WORKERS) { wake.trySend(Unit) }
        soundWake.trySend(Unit)
    }

    private fun cancelJobs(range: LongRange) {
        jobs.filter { it.range.first <= range.last && it.range.last >= range.first }.forEach { it.cancelled = true }
        jobs.removeAll { it.cancelled }
    }

    private fun showJobs() {
        remaking.value = jobs.map { it.range }
    }

    private fun times(r: LongRange) = "${Pipeline.clock(r.first)}–${Pipeline.clock(r.last)}"

    // ---- working through the video ----

    private suspend fun work() {
        while (true) {
            val job = synchronized(this) { if (paused) null else jobs.firstOrNull { it !in running }?.also { running += it } }
            if (job != null) {
                runJob(job)
                continue
            }
            val next = nextPiece()
            if (next == null) {
                idleStatus()
                updateBusy()
                withTimeoutOrNull(5000) { wake.receive() }
                continue
            }
            val (unit, generation) = next
            try {
                makePieces(unit, generation)
                lastSuccess = System.currentTimeMillis()
                synchronized(this) { failedAt -= unit.toSet() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                synchronized(this) { unit.forEach { failedAt[it] = System.currentTimeMillis() } }
                status.value = "⚠ ${e.message ?: e.javaClass.simpleName}"
                if (!watched && System.currentTimeMillis() - lastSuccess > GIVE_UP_MS) pause()
                delay(3000)
            } finally {
                synchronized(this) { inFlight -= unit.toSet() }
                updateBusy()
            }
        }
    }

    /**
     * The first unfinished piece from the playback position on, then those before it. Over the internet a few
     * neighbours go together, because the free limits count requests; the one being watched goes alone, to be quick.
     */
    private fun nextPiece(): Pair<IntRange, Int>? = synchronized(this) {
        val s = store ?: return null
        if (paused) return null
        val now = System.currentTimeMillis()
        val here = (positionMs / PIECE_MS).toInt().coerceIn(0, pieces - 1)
        fun open(k: Int) = !s.done[k] && k !in inFlight && now - (failedAt[k] ?: 0) > RETRY_MS
        val i = ((here until pieces) + (0 until here)).firstOrNull(::open) ?: return null
        var j = i
        if (i != here && remoteFirst()) while (j + 1 < pieces && j - i + 1 < TOGETHER && j + 1 != here && open(j + 1) && (j + 1 in redo) == (i in redo)) j++
        inFlight += i..j
        (i..j) to s.generation
    }

    private suspend fun makePieces(unit: IntRange, generation: Int) {
        val again = synchronized(this) { unit.first in redo }
        val start = edge(unit.first)
        val end = edge(unit.last + 1)
        val last = unit.last == pieces - 1
        val from = maxOf(0, start - OVERLAP_MS)
        val pcm = readAudio(from, if (last) durationMs + 10_000 else end + OVERLAP_MS)
        if (pcm == null) {
            status.value = "No audio track found"
            for (i in unit) commit(i, edge(i), edge(i + 1), emptyList(), "", generation, again)
            return
        }
        val r = pipeline.run(pcm, from, start, if (last) durationMs + 10_000 else end)
        val made = toCues(r.lines, r.lang)
        if (unit.first == unit.last) {
            commit(unit.first, start, if (last) Long.MAX_VALUE else end, made, r.lang, generation, again)
            return
        }
        for (i in unit) {
            val a = if (i == unit.first) Long.MIN_VALUE else edge(i)
            val b = if (i == unit.last) Long.MAX_VALUE else edge(i + 1)
            commit(i, edge(i), if (i == pieces - 1) Long.MAX_VALUE else edge(i + 1), made.filter { it.midMs in a until b }, r.lang, generation, again)
        }
    }

    private fun commit(i: Int, start: Long, end: Long, made: List<Cue>, lang: String, generation: Int, again: Boolean) {
        val s = store ?: return
        if (s.generation != generation) return
        s.commitPiece(i, start, end, made, generation, again)
        if (lang.isNotEmpty()) pieceLang[i] = lang
        pieceLines[i] = made.count { it.midMs in start until end }
        checkMisheard(s)
        updateEta(s)
        publish()
        save()
        translateWake.trySend(Unit)
        soundWake.trySend(Unit)
    }

    // ---- sounds ----

    /** Runs beside the listening, so the words never wait for it. */
    private suspend fun nameSounds() {
        var failures = 0
        while (true) {
            if (lookForMissed()) continue
            val next = synchronized(this) {
                val s = store
                val here = (positionMs / PIECE_MS).toInt().coerceIn(0, pieces - 1)
                if (paused || s == null) null
                else ((here until pieces) + (0 until here)).firstOrNull { !s.sounds[it] }?.let { it to s.generation }
            }
            if (next == null) {
                updateBusy()
                withTimeoutOrNull(5000) { soundWake.receive() }
                continue
            }
            val (i, generation) = next
            try {
                val start = edge(i)
                val end = if (i == pieces - 1) durationMs + 10_000 else edge(i + 1)
                // an engine on the phone needs the whole processor: take turns instead of slowing each other down
                val pcm = readAudio(maxOf(0, start - 1500), end + 1500)
                val made = if (remoteFirst()) soundsIn(pcm, start, end, i) else phoneTurn.withLock { soundsIn(pcm, start, end, i) }
                failures = 0
                synchronized(this) { store?.commitSounds(i, start, if (i == pieces - 1) Long.MAX_VALUE else end, made, generation) }
                publish()
                save()
                idleStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // without the sound model the words still come
                if (++failures >= 5) {
                    soundsBroken = true
                    updateBusy()
                    return
                }
                delay(5000)
            }
        }
    }

    /**
     * The second pair of ears: where the sound model hears somebody talk but no line was made, that place is listened
     * to again on its own. True when there was something to do.
     */
    private suspend fun lookForMissed(): Boolean {
        val s = store ?: return false
        val i = synchronized(this) { if (paused) null else talk.keys.firstOrNull { s.done[it] } } ?: return false
        val ranges = talk.remove(i) ?: return false
        val generation = s.generation
        val words = s.cues.filter { !it.isSound }
        for (r in ranges) {
            // what is left of the talking when all lines around it are taken away
            var open = listOf(r)
            for (c in words) if (c.startMs < r.last && c.endMs > r.first) open = open.flatMap { o ->
                listOf(o.first..minOf(o.last, c.startMs - 200), maxOf(o.first, c.endMs + 200)..o.last).filter { it.last - it.first > 0 }
            }
            for (o in open.filter { it.last - it.first >= MISSED_MS }) {
                try {
                    val from = maxOf(0, o.first - 1000)
                    val pcm = readAudio(from, o.last + 1000) ?: continue
                    val res = pipeline.run(pcm, from, o.first - 300, o.last + 300, 1)
                    synchronized(this) { s.addMissed(toCues(res.lines, res.lang), generation) }
                    publish()
                    save()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // only a second look
                }
            }
        }
        idleStatus()
        return true
    }

    /** Lines that no translator could do at first are never shown in the original; they are tried until it works. */
    private suspend fun translateWaiting() {
        while (true) {
            val s = store
            val waiting = if (paused || s == null) emptyList() else s.cues.filter { it.pending }
            if (waiting.isEmpty()) {
                withTimeoutOrNull(3000) { translateWake.receive() }
                continue
            }
            // those next to the place that is being watched first
            val near = waiting.minByOrNull { kotlin.math.abs(it.midMs - positionMs) }!!
            val at = waiting.indexOf(near)
            val group = waiting.subList(maxOf(0, at - 5), minOf(waiting.size, at + 35)).filter { it.lang == near.lang }
            val from = near.lang.drop(1)
            try {
                val lines = group.map { Line(it.startMs, it.endMs, it.text) }
                val r = pipeline.toEnglish(lines, lines.indices.toList(), from)
                var made = 0
                synchronized(this) {
                    val ready = group.indices.filter { it !in r.missing }
                    if (ready.isNotEmpty()) s!!.replace(ready.map { group[it] }, r.lines.map { Cue(it.startMs, it.endMs, it.text, from) })
                    made += ready.size
                    for (i in r.missing.filter { it in r.refused }) {
                        // the translator works but doesn't know this one: after two tries it is spelled in our letters
                        if (refused.merge(group[i].text, 1, Int::plus)!! < 2) continue
                        val spelled = English.spell(group[i].text)
                        s!!.replace(listOf(group[i]), listOfNotNull(spelled?.let { group[i].copy(text = it, lang = from) }))
                        made++
                    }
                }
                if (made > 0) {
                    publish()
                    save()
                    updateBusy()
                    idleStatus()
                } else {
                    status.value = "⚠ ${waiting.size} lines wait for the translator" + if (online) "" else " — connect to the internet once"
                    delay(8000)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                delay(8000)
            }
        }
    }

    private val translateWake = Channel<Unit>(Channel.CONFLATED)

    private suspend fun soundsIn(start: Long, end: Long) = soundsIn(readAudio(maxOf(0, start - 1500), end + 1500), start, end)

    private fun soundsIn(pcm: FloatArray?, start: Long, end: Long, piece: Int? = null): List<Cue> {
        if (pcm == null) return emptyList()
        val from = maxOf(0, start - 1500)
        val found = sounds.listen(pcm)
        if (piece != null) talk[piece] = found.talk.map { maxOf(start, from + it.first)..minOf(end, from + it.last) }
        return found.voices.map { Cue(from + it.startMs, from + it.endMs, it.text, Cue.VOICE) }.filter { it.midMs in start until end }
    }

    private suspend fun runJob(job: RangeJob) {
        try {
            val r = job.range
            var made = 0
            // long parts are done in portions, cut where nobody speaks
            var a = r.first
            while (a < r.last && !job.cancelled) {
                val b = if (r.last - a <= PIECE_MS + 5000) r.last else {
                    val probe = readAudio(a + PIECE_MS - 5000, a + PIECE_MS + 5000)
                    if (probe == null) a + PIECE_MS
                    else a + PIECE_MS - 5000 + SpeechMap(probe, detector).quietestCut(5000, 4000)
                }
                // a different cut-out each time, so the model really hears it anew
                val around = 1000L + 700L * (job.attempt % 4)
                val from = maxOf(0, a - around)
                val pcm = readAudio(from, b + around)
                if (pcm != null) {
                    val res = pipeline.run(pcm, from, a, b, job.attempt)
                    val words = toCues(res.lines, res.lang).filter { it.midMs in a..b }
                    made += words.size
                    val cues = words + if (soundsBroken) emptyList() else soundsIn(a, b)
                    synchronized(this) { if (!job.cancelled) store?.commitRange(a..b, cues) }
                    publish()
                }
                a = b
            }
            synchronized(this) {
                if (!job.cancelled) {
                    status.value = if (made == 0) "No speech heard at ${times(r)}" else "✓ Made ${times(r)} again"
                }
            }
            lastSuccess = System.currentTimeMillis()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            status.value = "⚠ ${e.message ?: e.javaClass.simpleName}"
            if (!job.cancelled) {
                delay(5000)
                synchronized(this) { running -= job } // stays in the list: it is tried again
                if (!watched && System.currentTimeMillis() - lastSuccess > GIVE_UP_MS) pause()
                return
            }
        }
        synchronized(this) {
            running -= job
            jobs -= job
            showJobs()
        }
        publish()
        save()
        updateBusy()
    }

    /** Where piece [k] begins: in a pause of speech close to the full minute, so no sentence is cut in two. */
    private suspend fun edge(k: Int): Long {
        if (k <= 0) return 0
        if (k >= pieces) return durationMs
        edges[k]?.let { return it }
        val center = k * PIECE_MS
        val from = center - EDGE_SEARCH_MS - 500
        val pcm = readAudio(from, center + EDGE_SEARCH_MS + 500)
        val at = if (pcm == null || pcm.size < SAMPLE_RATE) center
        else from + SpeechMap(levelled(pcm), detector).quietestCut(center - from, EDGE_SEARCH_MS)
        return edges.putIfAbsent(k, at) ?: at
    }

    /** Decoders and network streams can hang; then the part is tried again instead of blocking everything. */
    private suspend fun readAudio(from: Long, to: Long): FloatArray? {
        if (to - from <= READ_MS + 10_000) return readPart(from, to)
        // minute by minute, so a long part never needs much memory at once
        val out = FloatArray(((to - from) * SAMPLES_PER_MS).toInt())
        var end = 0
        var a = from
        while (a < to) {
            val b = minOf(a + READ_MS, to)
            val lead = if (a == from) 0 else 100L // hides the seam
            val part = readPart(a - lead, b) ?: return null
            val skip = (lead * SAMPLES_PER_MS).toInt()
            if (part.size > skip) {
                val at = ((a - from) * SAMPLES_PER_MS).toInt()
                val n = minOf(part.size - skip, out.size - at)
                part.copyInto(out, at, skip, skip + n)
                end = at + n
            }
            if (part.size < skip + (b - a - 500) * SAMPLES_PER_MS) {
                // the sound ends here, or has a hole; look on only when more should follow
                if (b >= to || a >= durationMs) break
            }
            a = b
        }
        return out.copyOf(end)
    }

    private val readLock = Semaphore(2)

    private suspend fun readPart(from: Long, to: Long): FloatArray? = readLock.withPermit { readTimed(from, to) }

    private suspend fun readTimed(from: Long, to: Long): FloatArray? {
        val work = scope.async(Dispatchers.IO) { runCatching { readNow(from, to) } }
        if (useVlc) return work.await().getOrThrow() // has its own limit
        val r = withTimeoutOrNull(if (source.isLocal) 45_000L else 90_000L) { work.await() }
        if (r == null) {
            work.cancel()
            if (useVlc) return readNow(from, to)
            throw java.io.IOException("Reading the sound took too long — trying again")
        }
        return r.getOrThrow()
    }

    private suspend fun readNow(from: Long, to: Long): FloatArray? {
        if (!useVlc) {
            primary.read(from, to)?.let { return it }
            useVlc = true
        }
        val src = vlcLock.withLock {
            vlc ?: withContext(Dispatchers.Main) {
                status.value = "Using VLC decoder for this format…"
                val lib = LibVLC(ctx, arrayListOf("--avcodec-skiploopfilter=0")).also { libVlc = it }
                VlcAudioSource(ctx, lib, audioUri, source.headers).also { it.start() }
            }.also { vlc = it }
        }
        return src.read(from, to)
    }

    // ---- which engine ----

    private val online: Boolean
        get() {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
            return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }

    private fun usable(id: String) = (pausedUntil[id] ?: 0) < System.currentTimeMillis()

    override fun candidates(): List<Transcriber> {
        val mode = settings.mode
        val online = online
        val model = settings.localModel
        val local = if (models.isReady(model)) LocalTranscriber(models.file(model), model) else null
        val all = buildList {
            if (mode != EngineMode.OFFLINE && online) {
                settings.apiKey().takeIf { it.isNotBlank() }?.let { add(CloudTranscriber(settings.provider, it)) }
                if (settings.cfAccountId.isNotBlank() && settings.cfToken.isNotBlank()) {
                    add(CloudflareTranscriber(settings.cfAccountId, settings.cfToken))
                }
            }
            if (mode != EngineMode.CLOUD) {
                val known = language.whisper?.uppercase()
                val many: ((FloatArray) -> Tokens)? = if (FastModel.isReady(ctx)) { pcm -> Speech.fast(FastModel.dir(ctx), pcm) } else null
                val japanese: ((FloatArray) -> Tokens)? = if (JapaneseModel.isReady(ctx)) { pcm -> Speech.japanese(JapaneseModel.dir(ctx), pcm) } else null
                val fits = if (many != null) known == null || known in FastModel.LANGUAGES else japanese != null && known == "JA"
                if (fits) add(FastTranscriber(local, fastLanguages, many, japanese))
                if (local != null) add(local)
            }
        }
        check(all.isNotEmpty()) {
            when {
                mode == EngineMode.OFFLINE -> "Download an offline model in Settings"
                online || local != null -> "Add a free Groq API key (or download an offline model) in Settings"
                else -> "No internet — download an offline model in Settings"
            }
        }
        return all.filter { usable(it.id) }.ifEmpty {
            val wait = all.minOf { pausedUntil[it.id] ?: 0 } - System.currentTimeMillis()
            val time = if (wait > 90_000) "${wait / 60_000 + 1} min" else "${wait / 1000 + 1} s"
            val tip = if (local == null) " Download an offline model in Settings to go on without waiting." else ""
            error("Free limit used up — goes on in $time.$tip")
        }
    }

    private fun remoteFirst() = runCatching { candidates().first().remote }.getOrDefault(false)

    private val phoneTurn = Mutex()

    override suspend fun <T> listening(work: suspend () -> T): T =
        if (language.usesWorldModel || !remoteFirst()) phoneTurn.withLock { work() } else work()

    override fun world(): Transcriber? =
        if (WorldModel.isReady(ctx)) WorldTranscriber(ctx, language.code.takeIf { language.usesWorldModel }) else null

    override fun translators(lang: String): List<LineTranslator> = buildList {
        val key = settings.apiKey()
        if (settings.mode != EngineMode.OFFLINE && key.isNotBlank() && online && usable("chat")) add(ChatTranslator(settings.provider, key))
        if (lang.isNotEmpty()) add(MlKitTranslator(lang))
    }

    override fun limitReached(engineId: String, waitMs: Long) {
        pausedUntil[engineId] = System.currentTimeMillis() + waitMs.coerceIn(1000, 15 * 60_000)
    }

    override fun status(text: String) {
        status.value = text
    }

    override fun mainLanguage(): String? {
        val lines = HashMap<String, Int>()
        pieceLang.forEach { (i, l) -> lines.merge(l, pieceLines[i] ?: 0, Int::plus) }
        val (lang, count) = lines.maxByOrNull { it.value } ?: return null
        val total = lines.values.sum()
        val enough = pieceLang.values.count { it == lang } >= 4
        return lang.takeIf { enough && total > 0 && count >= total * 0.6 }
    }

    /** Pieces heard in another language than the rest of the video, with only a few lines, get one more look. */
    private fun checkMisheard(s: SubtitleStore) {
        val main = mainLanguage() ?: return
        synchronized(this) {
            for ((i, l) in pieceLang) {
                if (l != main && (pieceLines[i] ?: 0) < Pipeline.FEW_LINES && i !in inFlight && redo.add(i)) s.done[i] = false
            }
        }
    }

    // ---- telling the screen ----

    private fun publish() {
        val s = store ?: return
        val done: BooleanArray
        synchronized(this) {
            cues.value = s.cues.filter { !it.pending }
            done = s.doneCopy()
            undoLabel.value = s.undoLabel
        }
        val count = cues.value.filter { it.lang.isNotBlank() && !it.isSound }.groupingBy { it.lang }.eachCount()
        val total = count.values.sum().coerceAtLeast(1)
        languages.value = count.entries.filter { it.value >= 3 && it.value * 20 >= total }
            .sortedByDescending { it.value }.map { it.key }.take(4)
        progress.value = if (done.isEmpty()) 0f else done.count { it }.toFloat() / done.size
        coverage.value = done
    }

    private fun save() {
        scope.launch(Dispatchers.IO + NonCancellable) {
            saveLock.withLock { store?.let { s -> runCatching { cache.save(key, s.snapshot()) } } }
        }
    }

    private fun updateBusy() {
        val s = store
        busy.value = s != null && !paused && synchronized(this) { jobs.isNotEmpty() || s.doneCopy().any { !it } || (!soundsBroken && s.sounds.any { !it }) || talk.isNotEmpty() || s.cues.any { it.pending } }
    }

    private fun updateEta(s: SubtitleStore) {
        val left = s.doneCopy().count { !it }
        synchronized(finishTimes) {
            finishTimes.addLast(System.currentTimeMillis())
            while (finishTimes.size > 12) finishTimes.removeFirst()
            eta.value = when {
                left == 0 -> ""
                finishTimes.size < 3 -> "estimating time…"
                else -> {
                    val each = (finishTimes.last() - finishTimes.first()) / (finishTimes.size - 1)
                    "about ${ceil(each * left / 60_000.0).toInt().coerceAtLeast(1)} min left"
                }
            }
        }
    }

    private fun idleStatus() {
        val s = store ?: return
        if (paused) return
        val (all, failed) = synchronized(this) { s.doneCopy().all { it } to failedAt.size }
        if (status.value.startsWith("⚠") && failed > 0) return
        if (jobs.isNotEmpty()) return
        val waiting = synchronized(this) { s.cues.count { it.pending } }
        when {
            all && waiting > 0 -> if (!status.value.startsWith("⚠")) status.value = "Translating the last $waiting lines…"
            all && !soundsBroken && synchronized(this) { s.sounds.any { !it } } -> status.value = "✓ Words ready · adding voices…"
            all -> if (!status.value.startsWith("✓ Made") && !status.value.startsWith("No speech")) status.value = READY
            failed > 0 -> status.value = "Retrying $failed part(s) shortly…"
        }
    }

    companion object {
        const val READY = "✓ Subtitles ready for the whole video"
        private const val PIECE_MS = 60_000L
        private const val EDGE_SEARCH_MS = 4_000L
        private const val OVERLAP_MS = 2_000L
        private const val MISSED_MS = 1500L
        private const val RETRY_MS = 10_000L
        private const val GIVE_UP_MS = 3 * 60 * 60_000L
        private const val WORKERS = 3
        private const val TOGETHER = 3
        private const val READ_MS = 60_000L
    }
}
