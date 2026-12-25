package com.arin.player.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** What was there before the user changed a stretch of the subtitles; restoring it is "Undo". */
data class UndoStep(
    val label: String,
    val startMs: Long,
    val endMs: Long,
    val cues: List<Cue>,
    /** Pieces that were finished before the change (null = the change did not touch them). */
    val done: Set<Int>? = null,
    /** Stretches the user had emptied before the change. */
    val deleted: List<LongRange> = emptyList(),
)

data class SavedSubtitles(
    val done: Set<Int>,
    val cues: List<Cue>,
    val deleted: List<LongRange> = emptyList(),
    val undo: List<UndoStep> = emptyList(),
    /** Pieces in which voices without words are written down too. */
    val sounds: Set<Int> = emptySet(),
)

/** Finished subtitles, one JSON file per video, so a video is never transcribed twice. */
class SubtitleCache(filesDir: File) {
    private val dir = File(filesDir, "subs").apply { mkdirs() }

    fun key(videoId: String, durationMs: Long): String =
        MessageDigest.getInstance("SHA-1").digest("v5|$videoId|$durationMs".toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun load(key: String): SavedSubtitles? = runCatching {
        val f = File(dir, "$key.json")
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        SavedSubtitles(
            done = ints(o.getJSONArray("done")),
            cues = cues(o.getJSONArray("cues")),
            deleted = o.optJSONArray("deleted")?.let(::ranges).orEmpty(),
            undo = o.optJSONArray("undo")?.let { a ->
                List(a.length()) { i ->
                    val u = a.getJSONObject(i)
                    UndoStep(
                        u.getString("n"), u.getLong("s"), u.getLong("e"), cues(u.getJSONArray("c")),
                        u.optJSONArray("d")?.let(::ints), ranges(u.getJSONArray("x")),
                    )
                }
            }.orEmpty(),
            sounds = o.optJSONArray("voices")?.let(::ints).orEmpty(),
        )
    }.getOrNull()

    fun save(key: String, s: SavedSubtitles) {
        val o = JSONObject()
            .put("v", 2)
            .put("done", JSONArray(s.done.sorted()))
            .put("cues", json(s.cues))
            .put("voices", JSONArray(s.sounds.sorted()))
            .put("deleted", jsonRanges(s.deleted))
            .put("undo", JSONArray().also { a ->
                s.undo.forEach { u ->
                    a.put(
                        JSONObject().put("n", u.label).put("s", u.startMs).put("e", u.endMs).put("c", json(u.cues))
                            .put("x", jsonRanges(u.deleted))
                            .also { j -> u.done?.let { j.put("d", JSONArray(it.sorted())) } },
                    )
                }
            })
        val tmp = File(dir, "$key.tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(File(dir, "$key.json"))
    }

    private fun ints(a: JSONArray) = (0 until a.length()).map(a::getInt).toSet()

    private fun ranges(a: JSONArray) = List(a.length()) { a.getJSONArray(it).let { r -> r.getLong(0)..r.getLong(1) } }

    private fun jsonRanges(l: List<LongRange>) =
        JSONArray().also { a -> l.forEach { a.put(JSONArray().put(it.first).put(it.last)) } }

    /** Without the "[dog barking]" lines of version 1.19. */
    private fun cues(a: JSONArray) = allCues(a).filterNot { it.lang.isEmpty() && it.text.startsWith("[") }

    private fun allCues(a: JSONArray) = List(a.length()) { i ->
        val c = a.getJSONObject(i)
        val w = c.optJSONArray("w")
        Cue(
            c.getLong("s"), c.getLong("e"), c.getString("t"), c.optString("l"),
            if (w == null) emptyList()
            else List(w.length()) { k -> w.getJSONArray(k).let { Word(it.getLong(0), it.getLong(1), it.getString(2)) } },
        )
    }

    private fun json(cues: List<Cue>) = JSONArray().also { a ->
        cues.forEach { c ->
            val o = JSONObject().put("s", c.startMs).put("e", c.endMs).put("t", c.text).put("l", c.lang)
            if (c.words.isNotEmpty()) {
                o.put("w", JSONArray().also { w ->
                    c.words.forEach { w.put(JSONArray().put(it.startMs).put(it.endMs).put(it.text)) }
                })
            }
            a.put(o)
        }
    }
}
