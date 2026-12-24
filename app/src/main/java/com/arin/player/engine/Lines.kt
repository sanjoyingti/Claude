package com.arin.player.engine

import com.arin.player.data.Word
import java.util.Locale

/** One recognised line. Times are ms from the start of the audio that was sent. */
data class Line(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val words: List<Word> = emptyList(),
    /** Average log-probability from the model; 0 = unknown, below about -1 = unsure. */
    val confidence: Float = 0f,
    /** How sure the model is that nobody speaks here (0..1). */
    val noSpeech: Float = 0f,
    /** Set when the engine tells the language of every sentence, else empty. */
    val lang: String = "",
) {
    val midMs: Long get() = (startMs + endMs) / 2

    fun shifted(ms: Long) = copy(
        startMs = startMs + ms, endMs = endMs + ms,
        words = words.map { Word(it.startMs + ms, it.endMs + ms, it.text) },
    )
}

data class ChunkResult(val lang: String, val lines: List<Line>, val confidence: Float = 0f)

object LineBuilder {
    private const val MAX_LINE_MS = 5500
    private const val PAUSE_MS = 600
    private const val BUNCH = 5
    private val NO_SPACE = setOf("JA", "ZH", "YUE", "TH", "LO", "MY", "KM", "BO")
    private val SENTENCE_END = Regex("[.?!。？！…।][\"'”’)」』]*$")

    private val SHORT_FORM = Regex("(^|\\s)(Mr|Mrs|Ms|Dr|St|Prof|Sr|Jr|vs|\\p{Lu})\\.$")

    private fun endsSentence(s: String) = SENTENCE_END.containsMatchIn(s) && !SHORT_FORM.containsMatchIn(s)

    fun isNoSpace(lang: String) = lang in NO_SPACE

    /** Groups words into subtitle lines: a new line at pauses, sentence ends, or when it gets too long. */
    fun fromWords(words: List<Word>, lang: String, confidence: Float = 0f, noSpeech: Float = 0f): List<Line> {
        val noSpace = isNoSpace(lang)
        val maxChars = if (noSpace) 22 else 64
        val sep = if (noSpace) "" else " "
        val out = ArrayList<Line>()
        var cur = ArrayList<Word>()
        fun text(w: List<Word>) = w.joinToString(sep) { it.text }
        fun flush() {
            if (cur.isNotEmpty()) {
                out += Line(cur.first().startMs, cur.last().endMs, text(cur).trim(), cur, confidence, noSpeech)
            }
            cur = ArrayList()
        }
        for (w in words) {
            if (cur.isNotEmpty()) {
                val pause = w.startMs - cur.last().endMs
                val tooLong = text(cur + w).length > maxChars || w.endMs - cur.first().startMs > MAX_LINE_MS
                if (pause > PAUSE_MS || tooLong) flush()
            }
            cur += w
            if (endsSentence(w.text) && cur.last().endMs - cur.first().startMs > 700) flush()
        }
        flush()
        return out
    }

    /** Many words on one moment: the model lost track of the time there. */
    fun bunched(words: List<Word>) = words.windowed(BUNCH).any { it.last().startMs - it.first().startMs < 40L * BUNCH }

    /** Shares bunched words out over the time it takes to say them, up to the next word with a time of its own. */
    fun spread(words: List<Word>): List<Word> {
        val out = words.toMutableList()
        var i = 0
        while (i < out.size) {
            var j = i
            while (j + 1 < out.size && out[j + 1].startMs - out[j].startMs < 40) j++
            if (j - i + 1 >= 4) {
                val letters = (i..j).sumOf { out[it].text.length + 1 }
                val room = (out.getOrNull(j + 1)?.startMs ?: Long.MAX_VALUE) - out[i].startMs
                val total = minOf(letters * 60L, room)
                var t = out[i].startMs
                for (k in i..j) {
                    val d = maxOf(total * (out[k].text.length + 1) / letters, 20)
                    out[k] = Word(t, t + d, out[k].text)
                    t += d
                }
            }
            i = j + 1
        }
        return out
    }

    /** One or two words that ended up on a line of their own go to the line they belong to. */
    fun joinLeftovers(lines: List<Line>, lang: String): List<Line> {
        if (isNoSpace(lang)) return lines
        val out = ArrayList<Line>()
        for (l in lines) {
            val p = out.lastOrNull()
            val fits = p != null && p.lang == l.lang && !isNoSpace(l.lang) && p.words.isNotEmpty() && l.words.isNotEmpty() &&
                (l.words.size <= 2 || p.words.size <= 2) && l.startMs - p.endMs <= PAUSE_MS &&
                p.text.length + l.text.length < 80 && l.endMs - p.startMs <= 7000 && !endsSentence(p.text)
            if (fits) {
                val words = (p!!.words + l.words).sortedBy { it.startMs }
                out[out.size - 1] = p.copy(endMs = maxOf(p.endMs, l.endMs), text = words.joinToString(" ") { it.text }, words = words)
            } else {
                out += l
            }
        }
        return out
    }

    /**
     * Lines for one recognised sentence. The words are only used when together they say exactly what the sentence
     * says and run forward in time; otherwise the sentence is kept whole, so no word can get lost.
     */
    fun fromSegment(startMs: Long, endMs: Long, text: String, words: List<Word>, lang: String, conf: Float, noSpeech: Float): List<Line> {
        val t = text.trim()
        if (t.isEmpty()) return emptyList()
        val ordered = words.zipWithNext().all { (a, b) -> b.startMs >= a.startMs }
        val same = letters(words.joinToString("") { it.text }) == letters(t)
        if (words.isNotEmpty() && ordered && same) return fromWords(words, lang, conf, noSpeech)
        return splitLong(Line(startMs, maxOf(endMs, startMs + 200), t, emptyList(), conf, noSpeech), lang)
    }

    /** Without word times a long sentence is shared out over its duration, so it stays readable. */
    private fun splitLong(l: Line, lang: String): List<Line> {
        val noSpace = isNoSpace(lang)
        val max = if (noSpace) 30 else 90
        if (l.text.length <= max) return listOf(l)
        val units = if (noSpace) l.text.map { it.toString() } else l.text.split(Regex("\\s+"))
        val parts = ArrayList<String>()
        var cur = ""
        for (u in units) {
            val joined = if (cur.isEmpty()) u else if (noSpace) cur + u else "$cur $u"
            if (joined.length > max * 2 / 3 && cur.isNotEmpty()) {
                parts += cur
                cur = u
            } else {
                cur = joined
            }
        }
        if (cur.isNotEmpty()) parts += cur
        val total = parts.sumOf { it.length }.coerceAtLeast(1)
        var t = l.startMs
        return parts.map { p ->
            val end = t + (l.endMs - l.startMs) * p.length / total
            l.copy(startMs = t, endMs = end, text = p).also { t = end }
        }
    }

    private fun letters(s: String) = s.filter { !it.isWhitespace() }
}

/** Compares two texts by their letters: 1 = same, 0 = nothing in common. */
fun similarity(a: String, b: String): Float {
    fun norm(s: String) = s.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    val x = norm(a)
    val y = norm(b)
    if (x.isEmpty() || y.isEmpty()) return if (x == y) 1f else 0f
    if (x == y) return 1f
    if (minOf(x.length, y.length) >= 6 && (x in y || y in x)) return 0.9f
    fun pairs(s: String) = if (s.length < 2) listOf(s) else s.zipWithNext { p, q -> "$p$q" }
    val px = pairs(x).groupingBy { it }.eachCount()
    val py = pairs(y).groupingBy { it }.eachCount()
    val common = px.entries.sumOf { (k, n) -> minOf(n, py[k] ?: 0) }
    return 2f * common / (px.values.sum() + py.values.sum())
}
