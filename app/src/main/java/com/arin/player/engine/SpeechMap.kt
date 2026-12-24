package com.arin.player.engine

/** Tells for every 32 ms (512 samples) how likely it is that somebody speaks; null when not available. */
fun interface SpeechDetector {
    fun probabilities(pcm: FloatArray): FloatArray?
}

/**
 * Where people speak in a piece of audio. It is what the finished lines are checked against: speech without a line
 * is listened to again.
 */
class SpeechMap(pcm: FloatArray, detector: SpeechDetector?) {
    private val frameMs = 20
    private val level = frameLevels(pcm)
    private val threshold: Float
    private val loud: BooleanArray
    private val speech: BooleanArray
    private val maybe: BooleanArray

    /** True when the voice detector was used, false when only loudness is known. */
    val exact: Boolean

    init {
        val sorted = level.sortedArray()
        fun percentile(p: Double) = if (sorted.isEmpty()) 0f else sorted[(sorted.size * p).toInt().coerceIn(0, sorted.size - 1)]
        val low = percentile(0.15)
        val high = percentile(0.9)
        threshold = maxOf(2.5f * low, low + (high - low) * 0.12f, 0.004f)
        loud = BooleanArray(level.size) { level[it] > threshold }
        val probs = if (level.isEmpty()) null else detector?.probabilities(pcm)
        exact = probs != null
        speech = if (probs == null) loud.copyOf() else fromProbabilities(probs, 0.45f, 0.25f)
        maybe = if (probs == null) loud.copyOf() else fromProbabilities(probs, 0.12f, 0.08f)
    }

    /** On above [start], off again below [stop], so soft word endings still count. */
    private fun fromProbabilities(p: FloatArray, start: Float, stop: Float): BooleanArray {
        val on = BooleanArray(p.size)
        var active = false
        for (i in p.indices) {
            active = p[i] > if (active) stop else start
            on[i] = active
        }
        return BooleanArray(level.size) { i -> on.getOrElse((i * frameMs + frameMs / 2) / 32) { false } }
    }

    val hasSpeech: Boolean get() = speech.count { it } * frameMs >= 120
    val isSilent: Boolean get() = level.none { it > 0.0006f }

    private fun index(ms: Long) = (ms / frameMs).toInt()

    /** Share of [startMs, endMs] in which somebody speaks. */
    fun speechShare(startMs: Long, endMs: Long): Float {
        val a = index(startMs).coerceIn(0, speech.size)
        val b = index(endMs + frameMs - 1).coerceIn(a, speech.size)
        if (b == a) return 0f
        return (a until b).count { speech[it] }.toFloat() / (b - a)
    }

    /** Stretches of speech in [from, to]; pauses shorter than [joinMs] don't split them. */
    fun spans(from: Long, to: Long, joinMs: Long = 300, minMs: Long = 100): List<LongRange> =
        runs(from, to, joinMs, minMs) { speech[it] }

    /**
     * The parts worth listening to, with some room around them: everything that has even a small chance of being a
     * voice. Only pauses longer than about a second are left out, and nothing is longer than [maxMs].
     */
    fun windows(maxMs: Long): List<LongRange> {
        val end = level.size.toLong() * frameMs
        val out = ArrayList<LongRange>()
        for (r in runs(0, end, 1000, 40) { maybe[it] }) {
            var a = maxOf(r.first - ROOM_MS, out.lastOrNull()?.last ?: 0)
            val b = minOf(r.last + ROOM_MS, end)
            while (b - a > maxMs) {
                val cut = quietestCut(a + maxMs - 4000, 3800)
                out += a..cut
                a = cut
            }
            out += a..b
        }
        return out
    }

    /** Really a voice, not something that only sounds a little like one. */
    fun sure(r: LongRange) = !exact || speechShare(r.first, r.last) > 0.7f && speechShare(r.first, r.last) * (r.last - r.first) >= 800

    /** Speech that no line covers. A word covers only as long as it can take to say, not a stretched-out time stamp. */
    fun uncovered(lines: List<Line>, from: Long, to: Long, minMs: Long): List<LongRange> {
        val covered = BooleanArray(speech.size)
        fun cover(a: Long, b: Long) {
            for (i in index(a).coerceAtLeast(0)..index(b).coerceAtMost(covered.size - 1)) covered[i] = true
        }
        for (l in lines) {
            if (l.words.isEmpty()) {
                val sayable = 1200L + 160L * l.text.length
                cover(l.startMs - 250, minOf(l.endMs, l.startMs + sayable) + 250)
            } else {
                l.words.forEach { w -> cover(w.startMs - 250, minOf(w.endMs, w.startMs + 500 + 130L * w.text.length) + 250) }
            }
        }
        return runs(from, to, 250, minMs) { speech[it] && !covered[it] }
    }

    private fun runs(from: Long, to: Long, joinMs: Long, minMs: Long, on: (Int) -> Boolean): List<LongRange> {
        val out = ArrayList<LongRange>()
        var start = -1
        var last = -1
        var count = 0
        fun close() {
            if (start >= 0 && count * frameMs >= minMs) out += start.toLong() * frameMs..(last + 1L) * frameMs
            start = -1
            count = 0
        }
        for (i in index(from).coerceIn(0, speech.size) until index(to).coerceIn(0, speech.size)) {
            if (!on(i)) continue
            if (start >= 0 && (i - last - 1) * frameMs > joinMs) close()
            if (start < 0) start = i
            last = i
            count++
        }
        close()
        return out
    }

    private fun isLoud(ms: Long) = loud.getOrElse(index(ms)) { false }

    /** Moves a line's start and end onto the moment the voice really starts and stops. */
    fun refine(l: Line): Line {
        if (loud.isEmpty()) return l
        var s = l.startMs
        var e = l.endMs
        if (isLoud(s)) {
            while (s > l.startMs - 250 && s > 0 && isLoud(s - frameMs)) s -= frameMs
        } else {
            var t = s
            while (t < l.startMs + 600 && t < e - 200 && !isLoud(t)) t += frameMs
            if (isLoud(t)) s = t
        }
        if (!isLoud(e)) {
            var t = e
            while (t > l.endMs - 600 && t > s + 300 && !isLoud(t)) t -= frameMs
            if (isLoud(t)) e = t + frameMs
        } else {
            while (e < l.endMs + 400 && isLoud(e)) e += frameMs
        }
        return l.copy(startMs = s, endMs = maxOf(e, s + 200))
    }

    /** The best moment to cut near [centerMs]: in the longest pause of speech, else where it is quietest. */
    fun quietestCut(centerMs: Long, searchMs: Long): Long {
        val a = index(centerMs - searchMs).coerceIn(0, level.size)
        val b = index(centerMs + searchMs).coerceIn(a, level.size)
        val win = 200 / frameMs
        if (b - a < win) return centerMs
        var best = centerMs
        var bestScore = Float.MAX_VALUE
        for (i in a..b - win) {
            var energy = 0f
            var voiced = 0
            for (k in i until i + win) {
                energy += level[k] * level[k]
                if (speech[k]) voiced++
            }
            val t = (i + win / 2L) * frameMs
            val far = 1 + kotlin.math.abs(t - centerMs) / 10_000f
            val score = (energy + 1e-7f) * far * if (exact && voiced == 0) 0.01f else 1f
            if (score < bestScore) {
                bestScore = score
                best = t
            }
        }
        return best
    }

    private companion object {
        const val ROOM_MS = 450L
    }
}
