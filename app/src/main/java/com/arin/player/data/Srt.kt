package com.arin.player.data

import java.util.Locale

object Srt {
    fun build(cues: List<Cue>): String = buildString {
        cues.sortedBy { it.startMs }.forEachIndexed { i, c ->
            append(i + 1).append('\n')
            append(ts(c.startMs)).append(" --> ").append(ts(c.endMs)).append('\n')
            append(c.text.trim()).append("\n\n")
        }
    }

    private fun ts(ms: Long) =
        String.format(Locale.US, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
}
