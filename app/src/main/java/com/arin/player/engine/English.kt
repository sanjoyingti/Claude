package com.arin.player.engine

import java.lang.Character.UnicodeScript

/** Subtitles are always English: this tells whether a text is, and brings whole translated sentences back into time. */
object English {
    private fun script(c: Int) = UnicodeScript.of(c)

    /** Share of letters that aren't Latin ones. */
    fun foreignShare(text: String): Float {
        var letters = 0
        var foreign = 0
        text.codePoints().forEach { c ->
            if (Character.isLetter(c)) {
                letters++
                val s = script(c)
                if (s != UnicodeScript.LATIN && s != UnicodeScript.COMMON && s != UnicodeScript.INHERITED) foreign++
            }
        }
        return if (letters == 0) 0f else foreign.toFloat() / letters
    }

    /** The translation, or null when it isn't really English. A few letters the translator left over are taken out. */
    fun accept(text: String?): String? {
        val t = text?.trim().orEmpty()
        if (t.isEmpty() || foreignShare(t) > 0.15f) return null
        if (foreignShare(t) == 0f) return t
        val b = StringBuilder()
        t.codePoints().forEach { c ->
            val s = script(c)
            if (!Character.isLetter(c) || s == UnicodeScript.LATIN || s == UnicodeScript.COMMON) b.appendCodePoint(c)
        }
        return b.toString().replace(Regex("\\s+"), " ").trim().ifEmpty { null }
    }

    /** The language a text is written in, as far as its letters tell. */
    fun languageOf(text: String): String? {
        val count = HashMap<UnicodeScript, Int>()
        text.codePoints().forEach { c -> if (Character.isLetter(c)) count.merge(script(c), 1, Int::plus) }
        if (UnicodeScript.HIRAGANA in count || UnicodeScript.KATAKANA in count) return "JA"
        return when (count.maxByOrNull { it.value }?.key) {
            UnicodeScript.HANGUL -> "KO"
            UnicodeScript.HAN -> "ZH"
            UnicodeScript.DEVANAGARI -> "HI"
            UnicodeScript.BENGALI -> "BN"
            UnicodeScript.ARABIC -> "AR"
            UnicodeScript.CYRILLIC -> "RU"
            UnicodeScript.TAMIL -> "TA"
            UnicodeScript.TELUGU -> "TE"
            UnicodeScript.GUJARATI -> "GU"
            UnicodeScript.GURMUKHI -> "PA"
            UnicodeScript.KANNADA -> "KN"
            UnicodeScript.MALAYALAM -> "ML"
            UnicodeScript.THAI -> "TH"
            UnicodeScript.GREEK -> "EL"
            UnicodeScript.HEBREW -> "HE"
            else -> null
        }
    }

    /** Last resort for a word no translator knows (mostly names): written in Latin letters. Null when that isn't possible. */
    fun spell(text: String): String? = runCatching {
        if (android.os.Build.VERSION.SDK_INT < 29) return null
        val t = android.icu.text.Transliterator.getInstance("Any-Latin; Latin-ASCII").transliterate(text)
        accept(t)?.replaceFirstChar { it.uppercase() }
    }.getOrNull()

    private val END = Regex("[.?!。？！…।][\"'”’)」』]*$")

    /** Neighbouring lines that are one sentence, as index ranges. Half a sentence can't be translated well. */
    fun sentences(lines: List<Line>, noSpace: Boolean): List<IntRange> {
        val out = ArrayList<IntRange>()
        var a = 0
        for (i in lines.indices) {
            val next = lines.getOrNull(i + 1)
            val length = (a..i).sumOf { lines[it].text.length }
            val goesOn = next != null && !END.containsMatchIn(lines[i].text) && next.startMs - lines[i].endMs < 900 &&
                length + next.text.length <= (if (noSpace) 70 else 200) && next.endMs - lines[a].startMs < 14_000
            if (!goesOn) {
                out += a..i
                a = i + 1
            }
        }
        return out
    }

    /**
     * Puts the English of a whole sentence onto the times in which it was spoken: it starts and ends with the voice,
     * and a long one changes to its next part where the speaker starts the next line.
     */
    fun place(english: String, spoken: List<Line>): List<Line> {
        val first = spoken.first()
        val last = spoken.last()
        val whole = first.copy(endMs = maxOf(last.endMs, first.endMs), text = english, words = emptyList())
        if (spoken.size == 1 || (english.length <= 60 && whole.endMs - whole.startMs <= 7000)) return listOf(whole)
        val words = english.split(Regex("\\s+"))
        val total = spoken.sumOf { it.text.length }.coerceAtLeast(1)
        val letters = words.sumOf { it.length + 1 }
        val out = ArrayList<Line>()
        var w = 0
        var used = 0
        var part = 0
        spoken.forEachIndexed { i, l ->
            part += l.text.length
            val goal = letters.toLong() * part / total
            val mine = ArrayList<String>()
            while (w < words.size && (i == spoken.size - 1 || used + words[w].length / 2 < goal)) {
                mine += words[w]
                used += words[w].length + 1
                w++
            }
            val before = out.lastOrNull()
            when {
                mine.isEmpty() && before != null -> out[out.size - 1] = before.copy(endMs = maxOf(before.endMs, l.endMs))
                mine.isEmpty() -> part += 0
                before != null && (mine.size == 1 || before.text.length < 12) ->
                    out[out.size - 1] = before.copy(endMs = maxOf(before.endMs, l.endMs), text = before.text + " " + mine.joinToString(" "))
                else -> out += l.copy(startMs = if (out.isEmpty()) first.startMs else l.startMs, text = mine.joinToString(" "), words = emptyList())
            }
        }
        return out
    }
}
