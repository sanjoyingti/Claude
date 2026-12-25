package com.arin.player.engine

import com.arin.player.data.Languages
import com.arin.player.data.SpokenLanguage
import kotlinx.coroutines.CancellationException

/** What the pipeline needs from the app: which engines may be used right now, and where to show what it does. */
interface PipelineHost {
    /** Engines in the order they should be tried; throws with a message for the user when there is none. */
    fun candidates(): List<Transcriber>
    fun world(): Transcriber?
    fun translators(lang: String): List<LineTranslator>
    /** The free limit of this engine is used up for now. */
    fun limitReached(engineId: String, waitMs: Long)
    /** Runs the listening of one part. An engine on the phone does one part at a time, in order. */
    suspend fun <T> listening(work: suspend () -> T): T = work()
    /** The language most of this video is in, once that is clear. */
    fun mainLanguage(): String?
    fun status(text: String)
}

data class PieceResult(val lang: String, val lines: List<Line>)

/**
 * Makes the subtitles for one piece of audio:
 * listen → throw out made-up lines → compare with where people really speak → listen again to every stretch of
 * speech that got no line → translate, never dropping a line.
 */
class Pipeline(
    private val host: PipelineHost,
    private val detector: SpeechDetector?,
    private val language: SpokenLanguage,
    private val auto: Boolean = language.code == Languages.AUTO.code,
    private val sounds: SoundCaptions? = null,
) {
    /** [offsetMs] is the video time at which [pcm] starts; [from]..[to] is the part that must be complete. */
    suspend fun run(pcm: FloatArray, offsetMs: Long, from: Long, to: Long, attempt: Int = 0): PieceResult {
        if (pcm.size < SAMPLE_RATE / 10) return PieceResult("", emptyList())
        val audio = levelled(pcm)
        if (SpeechMap(pcm, null).isSilent) return PieceResult("", emptyList())
        val map = SpeechMap(audio, detector)
        val a = from - offsetMs
        val b = minOf(to - offsetMs, audio.durationMs())
        val times = "${clock(from)}–${clock(to)}"

        val (engine, lang, heard) = host.listening { hearAll(audio, map, a, b, times, attempt) }
        // the same border for both neighbours: every word belongs to exactly one piece
        var lines = heard.sortedBy { it.startMs }.mapNotNull { onlyBetween(it, a, b, lang) }
        lines = LineBuilder.joinLeftovers(lines, lang).map(map::refine)
        val english = translate(lines, lang, engine, audio, map, times)
        return PieceResult(lang, english.map { it.shifted(offsetMs) }.sortedBy { it.startMs })
    }

    private suspend fun hearAll(
        audio: FloatArray, map: SpeechMap, a: Long, b: Long, times: String, attempt: Int,
    ): Triple<Transcriber, String, List<Line>> {
        val (engine, heard) = listen(audio, map, times, attempt)
        var lines = clean(heard.lines, map)
        val lang = heard.lang.ifEmpty { host.mainLanguage().orEmpty() }

        val gaps = map.uncovered(lines, a, b, MIN_GAP_MS)
        if (gaps.sumOf { it.last - it.first } >= if (engine.remote) 700 else 300) {
            host.status("Re-checking $times")
            lines = lines + recheck(audio, map, gaps, lines, engine, lang, attempt, together = true)
            // what is still open is heard once more, piece by piece and by another engine when there is one
            val rest = map.uncovered(lines, a, b, STUBBORN_GAP_MS).filter { map.sure(it) }.sortedByDescending { it.last - it.first }
            if (engine.mixed) {
                // Moaning and the like has no words to find. But where somebody really talks no line may be missing:
                // the fast engine listens to each place alone, then Whisper does, if it is there.
                val ears = sounds
                fun talking(l: List<LongRange>) = l.filter { r ->
                    ears != null && runCatching { ears.isTalk(audio.slice(maxOf(0, r.first - 300), r.last + 300)) }.getOrDefault(false)
                }
                val open = talking(rest)
                if (open.isNotEmpty()) {
                    lines = lines + recheck(audio, map, open.sortedBy { it.first }, lines, engine, lang, 0, together = false)
                    val still = talking(map.uncovered(lines, a, b, STUBBORN_GAP_MS).filter { r -> open.any { it.first <= r.last && it.last >= r.first } })
                    val other = others(engine).firstOrNull()
                    if (still.isNotEmpty() && other != null) {
                        lines = lines + recheck(audio, map, still.take(MAX_SINGLE).sortedBy { it.first }, lines, other, lang, 0, together = true)
                    }
                }
            } else if (rest.isNotEmpty()) {
                val other = others(engine).firstOrNull() ?: engine
                lines = lines + recheck(audio, map, rest.take(MAX_SINGLE).sortedBy { it.first }, lines, other, lang, attempt + 1, together = other.remote)
            }
        }
        val check = sounds ?: return Triple(engine, lang, lines)
        val said = lines.filter { l ->
            val tiny = l.endMs - l.startMs < 1500 && l.text.count { it.isLetter() } <= if (LineBuilder.isNoSpace(l.lang.ifEmpty { lang })) 3 else 6
            // when the sound model can't be used the line stays
            !tiny || runCatching {
                check.isSaid(audio.slice(maxOf(0, l.startMs - 400), maxOf(l.endMs, l.startMs + 700) + 400), Voices.spoken(l.text, 500) != null)
            }.getOrDefault(true)
        }
        return Triple(engine, lang, said)
    }

    private fun others(engine: Transcriber): List<Transcriber> =
        if (language.usesWorldModel) emptyList()
        else runCatching { host.candidates() }.getOrDefault(emptyList()).filter { it.id != engine.id }

    // ---- listening ----

    private suspend fun listen(audio: FloatArray, map: SpeechMap, times: String, attempt: Int): Pair<Transcriber, ChunkResult> {
        val how = Listen(language.whisper?.uppercase()?.takeIf { !auto }, attempt)
        if (language.usesWorldModel) {
            val world = host.world() ?: error("${language.name} needs the World languages model — download it in Settings")
            host.status("Listening $times (${world.label})")
            return world to hear(world, audio, map, Listen(language.code, attempt))
        }
        val candidates = host.candidates().let { c ->
            // when a part is made again, every try starts with a different engine
            val shift = if (attempt == 0) 0 else (attempt - 1) % c.size
            c.drop(shift) + c.take(shift)
        }
        var last: Exception? = null
        for (t in candidates) {
            try {
                host.status("Listening $times (${t.label})")
                // once the language of the video is known, finding it out again would only cost time
                val usual = host.mainLanguage()?.takeIf { auto && t.windowMs in 1..30_000 && !t.mixed }
                if (usual != null) {
                    val r = hear(t, audio, map, how.copy(forceLang = usual))
                    if (r.confidence > SURE) return t to r
                }
                val heard = hear(t, audio, map, how)
                if (!auto) return t to heard
                val main = host.mainLanguage()
                if (main != null && heard.lang != main && heard.lines.size < FEW_LINES) {
                    // a few lines "in another language" are usually misheard
                    val again = hear(t, audio, map, how.copy(forceLang = main))
                    if (covers(again, map) >= covers(heard, map) * 0.8f && again.lines.isNotEmpty()) return t to again
                } else if (heard.confidence < LOW_CONFIDENCE && heard.lines.isNotEmpty()) {
                    val world = host.world()
                    if (world != null) {
                        host.status("Listening $times (${world.label})")
                        val w = hear(world, audio, map, Listen())
                        if (covers(w, map) >= covers(heard, map) * 0.8f && w.lines.isNotEmpty()) {
                            return world to w.copy(lang = heard.lang)
                        }
                    }
                }
                return t to heard
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is CloudException && e.code == 429) host.limitReached(t.id, e.waitMs)
                last = e
            }
        }
        throw last ?: IllegalStateException("No subtitle engine available")
    }

    private suspend fun hear(t: Transcriber, audio: FloatArray, map: SpeechMap, how: Listen): ChunkResult {
        if (t.windowMs > 0) return hearWindows(t, audio, map, how)
        val r = t.transcribe(audio.padded(PAD_MS), how.copy(speech = map.spans(0, audio.durationMs(), 500).map { it.first + PAD_MS..it.last + PAD_MS }))
        return r.copy(lines = r.lines.map { it.shifted(-PAD_MS.toLong()) })
    }

    /** For engines with a short window: only the parts with voices, as many as fit into each window. */
    private suspend fun hearWindows(t: Transcriber, audio: FloatArray, map: SpeechMap, how: Listen): ChunkResult {
        // a part the user wants again is heard with all its pauses
        val all = how.attempt > 0 && audio.durationMs() <= t.windowMs
        val windows = if (all) listOf(0L..audio.durationMs()) else map.windows(t.windowMs - 1000)
        val batches = Splice.batches(windows, t.windowMs)
        suspend fun hearOnce(batch: List<LongRange>, how: Listen): ChunkResult {
            val splice = Splice(audio, batch)
            val speech = batch.flatMapIndexed { i, w -> map.spans(w.first, w.last, 500).map { splice.toSplice(i, it) } }
            val r = t.transcribe(splice.pcm, how.copy(speech = speech))
            return r.copy(lines = splice.back(r.lines, r.lang))
        }
        suspend fun hear(batch: List<LongRange>, how: Listen): ChunkResult {
            val r = hearOnce(batch, how)
            if (batch.size == 1 || t.remote || !LineBuilder.bunched(r.lines.flatMap { it.words })) return r
            // it mixed the parts up: one at a time then
            val each = batch.map { hearOnce(listOf(it), how.copy(forceLang = how.forceLang ?: r.lang)) }
            return r.copy(lines = each.flatMap { it.lines })
        }
        if (batches.isEmpty()) return ChunkResult("", emptyList())
        // finding out the language is slow, so it is done once per part
        val heard = ArrayList<ChunkResult>()
        for (batch in batches) {
            val known = heard.firstOrNull { it.lines.isNotEmpty() && it.confidence > -0.7f }?.lang?.takeIf { it.isNotEmpty() && !t.mixed }
            heard += hear(batch, how.copy(forceLang = how.forceLang ?: known))
        }
        // one piece is in one language: the one with the most surely recognised text
        val lang = heard.groupBy { it.lang }.maxByOrNull { (_, r) ->
            r.sumOf { x -> x.lines.sumOf { it.text.length } * maxOf(0.1, 1.2 + x.confidence) }
        }!!.key
        val same = heard.mapIndexed { i, r ->
            if (r.lang == lang || r.lines.isEmpty() || t.mixed) r else hear(batches[i], how.copy(forceLang = lang))
        }
        val weight = same.sumOf { it.lines.size }.coerceAtLeast(1)
        val confidence = same.sumOf { it.confidence.toDouble() * it.lines.size } / weight
        val lines = same.flatMap { it.lines }.flatMap { l ->
            if (LineBuilder.bunched(l.words)) LineBuilder.fromWords(LineBuilder.spread(l.words), lang, l.confidence, l.noSpeech) else listOf(l)
        }
        return ChunkResult(lang, lines.sortedBy { it.startMs }, confidence.toFloat())
    }

    /** More text than anyone can say in that time: the model lost track of the time. */
    private fun impossible(l: Line) = l.text.length > 12 && l.endMs - l.startMs < l.text.length * 20L

    private fun covers(r: ChunkResult, map: SpeechMap): Float =
        clean(r.lines, map).sumOf { ((it.endMs - it.startMs) * map.speechShare(it.startMs, it.endMs)).toDouble() }.toFloat()

    /** Takes out sounds in brackets and the sentences models make up during silence or music. */
    private fun clean(lines: List<Line>, map: SpeechMap): List<Line> {
        val real = lines.filter { l ->
            if (l.text.isBlank() || isNonSpeech(l.text)) return@filter false
            val doubtful = l.noSpeech > 0.6f || l.confidence < -1f
            if (map.exact) {
                val share = map.speechShare(l.startMs, l.endMs)
                share >= 0.1f || !(doubtful || isFiller(l.text))
            } else {
                val veryDoubtful = l.noSpeech > 0.6f && l.confidence < -1f
                !(doubtful && isFiller(l.text)) && !(veryDoubtful && l.text.split(Regex("\\s+")).size <= 3)
            }
        }
        // a sentence repeated over and over is the model stuck in a loop, unless a voice is really there
        return real.filterIndexed { i, l ->
            val sameBefore = (1..3).all { k -> real.getOrNull(i - k)?.text == l.text }
            !sameBefore || (map.exact && map.speechShare(l.startMs, l.endMs) > 0.5f)
        }
    }

    // ---- speech without a line ----

    private suspend fun recheck(
        audio: FloatArray, map: SpeechMap, gaps: List<LongRange>, known: List<Line>,
        engine: Transcriber, lang: String, attempt: Int, together: Boolean,
    ): List<Line> {
        val end = audio.durationMs()
        val windows = ArrayList<LongRange>()
        for (g in gaps) {
            val w = maxOf(0, g.first - CONTEXT_MS)..minOf(end, g.last + CONTEXT_MS)
            val last = windows.lastOrNull()
            if (last != null && w.first <= last.last && w.last - last.first <= MAX_SPLICE_MS) windows[windows.size - 1] = last.first..w.last
            else windows += w
        }
        val batches = if (together) Splice.batches(windows, MAX_SPLICE_MS) else windows.map { listOf(it) }
        val found = ArrayList<Line>()
        val how = Listen(if (engine.id == "world" || engine.mixed) null else lang.takeIf { it.isNotEmpty() }, attempt)
        for (batch in batches) {
            val splice = Splice(audio, batch)
            val speech = batch.flatMapIndexed { i, w -> map.spans(w.first, w.last, 500).map { splice.toSplice(i, it) } }
            val r = try {
                engine.transcribe(splice.pcm, how.copy(speech = speech))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is CloudException && e.code == 429) host.limitReached(engine.id, e.waitMs)
                // the first listening counts; a failed second look must not throw it away
                continue
            }
            for (l in clean(splice.back(r.lines, lang), map)) {
                val new = onlyIn(l, gaps, lang) ?: continue
                if (impossible(new)) continue
                if (isFiller(new.text) && (new.confidence < -0.7f || new.noSpeech > 0.6f)) continue
                val alreadyThere = (known + found).any { k ->
                    // engines with exact times: only at the same moment, people do say things twice
                    val near = if (engine.mixed) 0 else 1200
                    k.startMs < new.endMs + near && k.endMs > new.startMs - near && similarity(k.text, new.text) > 0.75f
                }
                if (!alreadyThere) found += new
            }
        }
        return found
    }

    /** The part of [l] that was spoken inside one of the gaps, or null. */
    private fun onlyIn(l: Line, gaps: List<LongRange>, lang: String): Line? {
        fun inside(t: Long) = gaps.any { t >= it.first - 200 && t <= it.last + 200 }
        if (l.words.isEmpty()) return l.takeIf { inside(l.midMs) }
        val mine = l.words.filter { inside((it.startMs + it.endMs) / 2) }
        if (mine.isEmpty()) return null
        if (mine.size == l.words.size) return l
        val text = mine.joinToString(if (LineBuilder.isNoSpace(l.lang.ifEmpty { lang })) "" else " ") { it.text }
        return l.copy(startMs = mine.first().startMs, endMs = mine.last().endMs, text = text, words = mine)
    }

    /** The words of [l] spoken in [a]..[b]. A line without word times stays whole; the store sorts that out. */
    private fun onlyBetween(l: Line, a: Long, b: Long, lang: String): Line? {
        if (l.words.isEmpty()) return l
        val mine = l.words.filter { w ->
            val spoken = w.startMs + minOf(w.endMs - w.startMs, 150 + 50L * w.text.length) / 2
            spoken >= a - 60 && spoken < b + 60
        }
        if (mine.isEmpty()) return null
        if (mine.size == l.words.size) return l
        val text = mine.joinToString(if (LineBuilder.isNoSpace(l.lang.ifEmpty { lang })) "" else " ") { it.text }
        return l.copy(startMs = mine.first().startMs, endMs = mine.last().endMs, text = text, words = mine)
    }

    // ---- English ----

    /** Everything in English. A line no translator could do now is marked with "?" and waits for [again]. */
    private suspend fun translate(
        heard: List<Line>, lang: String, engine: Transcriber, audio: FloatArray, map: SpeechMap, times: String,
    ): List<Line> {
        // "ああ" isn't translated but written as it sounds
        val lines = heard.map { l ->
            Voices.spoken(l.text, l.endMs - l.startMs)?.let { l.copy(text = it, words = emptyList(), lang = "EN") } ?: l
        }
        // the language of the whole part can be wrong for a line: its letters tell
        fun languageOf(l: Line) = if (l.lang.isNotEmpty()) l.lang else if (lang != "EN" && lang.isNotEmpty()) lang else English.languageOf(l.text) ?: lang
        val todo = lines.indices.filter { languageOf(lines[it]) != "EN" || English.foreignShare(lines[it].text) > 0.1f }
        if (todo.isEmpty()) return lines
        host.status("Translating $times")
        val done = ArrayList<Line>()
        val missing = ArrayList<Int>()
        for ((from, mine) in todo.groupBy { languageOf(lines[it]) }) {
            val r = toEnglish(lines, mine, from)
            done += r.lines
            missing += r.missing
        }
        var spoken = emptyList<Line>()
        if (missing.any { !hasTranslator(languageOf(lines[it])) }) {
            // a language without a translator: Whisper can say it in English itself
            val direct = try {
                directEnglish(engine, audio, map)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            spoken = direct.orEmpty().mapNotNull { l -> English.accept(l.text)?.let { l.copy(text = it, words = emptyList()) } }
                .let { clean(it, map) }.filter { s -> missing.any { lines[it].startMs < s.endMs && lines[it].endMs > s.startMs } }
        }
        val rest = missing.filter { i -> spoken.none { it.startMs < lines[i].endMs && it.endMs > lines[i].startMs } }
            .map { lines[it].copy(words = emptyList(), lang = "?" + languageOf(lines[it])) }
        val kept = lines.indices.filter { it !in todo }.map { lines[it] }
        return (kept + done + spoken + rest).sortedBy { it.startMs }
    }

    private fun hasTranslator(lang: String) = host.translators(lang).any { it.canDo(lang) }

    /** [missing]: indices without a translation; [refused]: a translator answered, but not in English. */
    class Translated(val lines: List<Line>, val missing: List<Int>, val refused: Set<Int>)

    /** Lines [mine] of [lines], all in the language [from], in English. */
    suspend fun toEnglish(lines: List<Line>, mine: List<Int>, from: String): Translated {
        val done = ArrayList<Line>()
        val gone = HashSet<Int>()
        val refused = HashSet<Int>()
        val name = if (from.isEmpty()) "the original language" else Languages.nameOf(from)
        val noSpace = LineBuilder.isNoSpace(from)
        for (t in host.translators(from)) {
            val open = mine.filter { it !in gone }
            if (open.isEmpty()) break
            val units = if (!t.wholeSentences) open.map { listOf(it) } else {
                // neighbours only: a finished line in between ends a sentence
                val blocks = ArrayList<ArrayList<Int>>()
                for (i in open) if (blocks.lastOrNull()?.last() == i - 1) blocks.last() += i else blocks += arrayListOf(i)
                blocks.flatMap { b -> English.sentences(b.map { lines[it] }, noSpace).map { r -> r.map { b[it] } } }
            }
            val texts = units.map { u -> u.joinToString(if (noSpace) "" else " ") { lines[it].text } }
            try {
                val out = t.toEnglish(texts, name)
                for ((k, u) in units.withIndex()) {
                    val en = English.accept(out.getOrNull(k)) ?: English.accept(t.toEnglish(listOf(texts[k]), name).firstOrNull())
                    if (en == null) {
                        // half of the sentence may still work
                        val each = if (u.size > 1) u.map { i -> i to English.accept(t.toEnglish(listOf(lines[i].text), name).firstOrNull()) } else emptyList()
                        for ((i, e) in each) if (e != null) {
                            done += lines[i].copy(text = e, words = emptyList())
                            gone += i
                        }
                        refused += u
                        continue
                    }
                    done += English.place(en, u.map { lines[it] })
                    gone += u
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is CloudException && e.code == 429) host.limitReached("chat", e.waitMs)
            }
        }
        return Translated(done, mine.filter { it !in gone }, refused - gone)
    }

    private suspend fun directEnglish(engine: Transcriber, audio: FloatArray, map: SpeechMap): List<Line>? {
        if (engine.windowMs == 0L) return engine.audioToEnglish(audio.padded(PAD_MS))?.lines?.map { it.shifted(-PAD_MS.toLong()) }
        return Splice.batches(map.windows(engine.windowMs - 1000), engine.windowMs).flatMap { batch ->
            val splice = Splice(audio, batch)
            splice.back((engine.audioToEnglish(splice.pcm) ?: return null).lines, "EN")
        }
    }

    companion object {
        const val PAD_MS = 700
        const val LOW_CONFIDENCE = -1.05f
        const val FEW_LINES = 6
        private const val SURE = -0.5f
        private const val MIN_GAP_MS = 300L
        private const val STUBBORN_GAP_MS = 900L
        private const val CONTEXT_MS = 1000L
        private const val MAX_SPLICE_MS = 27_000L
        private const val MAX_SINGLE = 2

        fun clock(ms: Long): String {
            val s = maxOf(ms / 1000, 0)
            return if (s >= 3600) "%d:%02d:%02d".format(java.util.Locale.US, s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(java.util.Locale.US, s / 60, s % 60)
        }
    }
}

/** Several short stretches put behind each other with a little silence between, so one request can check them all. */
internal class Splice(audio: FloatArray, private val windows: List<LongRange>) {
    private val starts = LongArray(windows.size)
    val pcm: FloatArray

    init {
        var t = LEAD
        windows.forEachIndexed { i, w ->
            starts[i] = t
            t += w.last - w.first + BREAK
        }
        pcm = FloatArray((t * SAMPLES_PER_MS).toInt())
        windows.forEachIndexed { i, w -> audio.slice(w.first, w.last).copyInto(pcm, (starts[i] * SAMPLES_PER_MS).toInt()) }
    }

    fun toSplice(i: Int, r: LongRange) = r.first - windows[i].first + starts[i]..r.last - windows[i].first + starts[i]

    private fun windowAt(t: Long): Int {
        for (i in windows.indices) if (t < starts[i] + windows[i].last - windows[i].first + BREAK / 2) return i
        return windows.size - 1
    }

    private fun original(i: Int, t: Long) = (t - starts[i] + windows[i].first).coerceIn(windows[i].first, windows[i].last)

    fun back(lines: List<Line>, lang: String): List<Line> = lines.flatMap { l ->
        if (l.words.isEmpty()) {
            val i = windowAt(l.midMs)
            listOf(l.copy(startMs = original(i, l.startMs), endMs = original(i, l.endMs)))
        } else {
            l.words.groupBy { windowAt((it.startMs + it.endMs) / 2) }.flatMap { (i, words) ->
                val moved = words.map { it.copy(startMs = original(i, it.startMs), endMs = original(i, it.endMs)) }
                LineBuilder.fromWords(moved, l.lang.ifEmpty { lang }, l.confidence, l.noSpeech).map { it.copy(lang = l.lang) }
            }
        }
    }.filter { it.endMs > it.startMs }

    companion object {
        private const val LEAD = 300L
        private const val BREAK = 900L

        fun batches(windows: List<LongRange>, maxMs: Long): List<List<LongRange>> {
            val out = ArrayList<ArrayList<LongRange>>()
            var length = 0L
            for (w in windows) {
                val d = w.last - w.first + BREAK
                if (out.isEmpty() || length + d > maxMs) {
                    out += arrayListOf(w)
                    length = d
                } else {
                    out.last() += w
                    length += d
                }
            }
            return out
        }
    }
}
