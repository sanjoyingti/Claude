package com.arin.player.engine

import com.arin.player.data.Cue
import com.arin.player.data.SavedSubtitles
import com.arin.player.data.UndoStep

/**
 * All subtitles of one video, which pieces are finished, and what the user changed. Stretches the user deleted or
 * made again belong to the user: the automatic pass never writes there.
 */
class SubtitleStore(pieces: Int, saved: SavedSubtitles?) {
    val done = BooleanArray(pieces)
    val sounds = BooleanArray(pieces)
    var cues: List<Cue> = saved?.cues.orEmpty()
        private set
    private var userOwned: List<LongRange> = saved?.deleted.orEmpty()
    private val undo = ArrayDeque(saved?.undo.orEmpty())

    /** Goes up when everything is thrown away, so pieces that were still being made then are ignored. */
    var generation = 0
        private set

    init {
        saved?.done?.forEach { if (it in done.indices) done[it] = true }
        saved?.sounds?.forEach { if (it in done.indices) sounds[it] = true }
        // version 1.19 wrote "[speaking Japanese]" where the translation failed: those pieces are made again
        val empty = cues.filter { it.text.startsWith("[speaking ") }
        if (pieces > 0) empty.forEach { done[(it.midMs / PIECE_MS).toInt().coerceIn(0, pieces - 1)] = false }
        put(cues - empty.toSet())
    }

    @get:Synchronized
    val undoLabel: String? get() = undo.lastOrNull()?.label

    @Synchronized
    fun snapshot() = SavedSubtitles(done.indices.filter { done[it] }.toSet(), cues, userOwned, undo.toList(), sounds.indices.filter { sounds[it] }.toSet())

    @Synchronized
    fun doneCopy(): BooleanArray = done.copyOf()

    private fun LongRange.has(c: Cue) = c.midMs in this
    private fun owned(c: Cue) = userOwned.any { it.has(c) }

    /** A finished piece. [lines] may reach over its borders; those are used only where the neighbour has nothing. */
    @Synchronized
    fun commitPiece(i: Int, start: Long, end: Long, made: List<Cue>, generation: Int, redo: Boolean = false) {
        if (generation != this.generation) return
        val window = start until end
        val old = cues.filter { !it.isSound && window.has(it) && !owned(it) && !(it.startMs < start) }
        done[i] = true
        // a second look must never leave less than there was
        if (redo && spoken(made.filter { window.has(it) }) < spoken(old) * 0.8) return
        val keep = cues.filter { c -> c !in old }
        val fresh = made.filter { !owned(it) && !isThere(it, keep, window.has(it)) }
        put(keep + fresh)
    }

    /** The voices without words of a piece; they stand beside what is spoken. */
    @Synchronized
    fun commitSounds(i: Int, start: Long, end: Long, made: List<Cue>, generation: Int) {
        if (generation != this.generation) return
        val window = start until end
        sounds[i] = true
        put(cues.filterNot { it.isSound && window.has(it) && !owned(it) } + made.filter { window.has(it) && !owned(it) })
    }

    private fun spoken(l: List<Cue>) = l.sumOf { it.text.count(Char::isLetterOrDigit) }.toDouble()

    /** Lines from two neighbouring pieces can be the same sentence heard twice. */
    private fun isThere(c: Cue, keep: List<Cue>, inOwnWindow: Boolean): Boolean = keep.any { k ->
        if (k.isSound) return@any false
        val overlap = minOf(k.endMs, c.endMs) - maxOf(k.startMs, c.startMs)
        val shorter = minOf(k.endMs - k.startMs, c.endMs - c.startMs).coerceAtLeast(1)
        val near = overlap > -700
        when {
            near && similarity(k.text, c.text) > 0.6f -> true
            inOwnWindow -> overlap > shorter * 0.7
            else -> overlap > shorter * 0.25
        }
    }

    private fun put(list: List<Cue>) {
        // recognised words say it better than the sound model
        val words = list.filter { !it.isSound }
        // a line in foreign letters is never shown, wherever it came from: it waits for its translation
        cues = list.map { if (!it.pending && !it.isSound && English.foreignShare(it.text) > 0.1f) it.copy(lang = "?" + (English.languageOf(it.text) ?: it.lang), words = emptyList()) else it }.filterNot { s ->
            s.isSound && s.endMs - s.startMs < 4000 &&
                words.sumOf { (minOf(it.endMs, s.endMs) - maxOf(it.startMs, s.startMs)).coerceAtLeast(0) } > (s.endMs - s.startMs) * 0.6
        }.sortedBy { it.startMs }
    }

    /** Puts the translation in the place of lines that waited for it. */
    @Synchronized
    fun replace(old: List<Cue>, new: List<Cue>) {
        val there = old.filter { it in cues }
        if (there.size == old.size) put(cues - old.toSet() + new)
    }

    /** Lines heard at a second look at places that had none. */
    @Synchronized
    fun addMissed(made: List<Cue>, generation: Int): Int {
        if (generation != this.generation) return 0
        val words = cues.filter { !it.isSound }
        val fresh = made.filter { !owned(it) && !isThere(it, words, true) }
        put(cues + fresh)
        return fresh.size
    }

    private fun remember(step: UndoStep) {
        undo.addLast(step)
        while (undo.size > MAX_UNDO) undo.removeFirst()
    }

    /** Removes the lines in [range]; Undo brings them back. */
    @Synchronized
    fun clear(range: LongRange, label: String) {
        remember(UndoStep(label, range.first, range.last, cues.filter { range.has(it) }, deleted = userOwned))
        userOwned = userOwned + listOf(range)
        put(cues.filterNot { range.has(it) })
    }

    @Synchronized
    fun commitRange(range: LongRange, made: List<Cue>) {
        put(cues.filterNot { range.has(it) } + made.filter { range.has(it) })
    }

    @Synchronized
    fun startOver(label: String) {
        remember(UndoStep(label, Long.MIN_VALUE, Long.MAX_VALUE, cues, done.indices.filter { done[it] }.toSet(), userOwned))
        generation++
        cues = emptyList()
        userOwned = emptyList()
        done.fill(false)
        sounds.fill(false)
    }

    @Synchronized
    fun undo(): UndoStep? {
        val s = undo.removeLastOrNull() ?: return null
        val range = s.startMs..s.endMs
        if (s.done != null) {
            generation++
            for (i in done.indices) {
                done[i] = i in s.done
                sounds[i] = done[i]
            }
            cues = s.cues
        } else {
            put(cues.filterNot { range.has(it) } + s.cues)
        }
        userOwned = s.deleted
        return s
    }

    private companion object {
        const val MAX_UNDO = 20
        const val PIECE_MS = 60_000L
    }
}

/** Gives every line a comfortable time on the screen. A line is never left out: if need be two show together. */
fun toCues(lines: List<Line>, lang: String): List<Cue> {
    val sorted = lines.filter { it.text.isNotBlank() }.sortedBy { it.startMs }
    return sorted.mapIndexed { i, l ->
        val wanted = maxOf(l.endMs + HOLD_MS, l.startMs + MIN_SHOW_MS)
        val next = sorted.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE
        // stop before the next line, but only if this one was then on the screen long enough to be read
        val end = if (next - 40 - l.startMs >= MIN_READ_MS) minOf(wanted, next - 40) else wanted
        Cue(l.startMs, end, l.text, if (l.lang.startsWith("?")) l.lang else lang, l.words)
    }
}

private const val HOLD_MS = 350L
private const val MIN_SHOW_MS = 900L
private const val MIN_READ_MS = 600L
