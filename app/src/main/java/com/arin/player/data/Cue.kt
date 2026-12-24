package com.arin.player.data

data class Word(val startMs: Long, val endMs: Long, val text: String)

/** One subtitle line on the screen. [words] is filled only when the text is what is actually spoken (karaoke colours). */
data class Cue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val lang: String,
    val words: List<Word> = emptyList(),
) {
    /** "[screaming]": a sound, not words. */
    val isSound: Boolean get() = lang.isEmpty() && text.startsWith("[")
    val midMs: Long get() = (startMs + endMs) / 2
}
