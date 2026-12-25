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
    /** A voice without words, like "Ahhhhh!", found by the sound model. */
    val isSound: Boolean get() = lang == VOICE
    /** Still in the original language and not shown: waits for a translator. [lang] is then "?JA". */
    val pending: Boolean get() = lang.startsWith("?")
    val midMs: Long get() = (startMs + endMs) / 2

    companion object {
        const val VOICE = "~"
    }
}
