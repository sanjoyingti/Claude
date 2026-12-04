package com.arin.builder

import android.content.Context
import org.json.JSONObject

/**
 * Shared fix notebook (owner's request, 2026-12-04): when a build error is fixed in ANY project, what fixed it is kept
 * here on the phone (no AI, no credit), so the same error in another project gets that fix on the first try.
 * Each project's own memory (ProjectMemory) still comes first.
 */
object FixNotebook {
    private const val FILE = "fix-notebook.json"
    private const val MAX = 400

    private fun file(c: Context) = java.io.File(c.filesDir, FILE)

    @Synchronized
    private fun load(c: Context): JSONObject =
        runCatching { JSONObject(file(c).readText()) }.getOrElse { JSONObject() }

    /** Error [fp] ([line]) was fixed by [fix]. */
    @Synchronized
    fun save(c: Context, fp: String, line: String, fix: String) {
        if (fp.isBlank() || fix.isBlank()) return
        val j = load(c)
        j.put(fp, JSONObject().put("line", line.take(300)).put("fix", fix.take(400)).put("time", System.currentTimeMillis()))
        if (j.length() > MAX) {
            val keys = j.keys().asSequence().toList().sortedBy { j.optJSONObject(it)?.optLong("time") ?: 0L }
            keys.take(j.length() - MAX).forEach { j.remove(it) }
        }
        runCatching { file(c).writeText(j.toString()) }
    }

    /** The fix that worked for error [fp] in another project, for the model's prompt ("" if none). */
    fun knownAbout(c: Context, fp: String): String {
        val o = load(c).optJSONObject(fp) ?: return ""
        val fix = o.optString("fix").ifBlank { return "" }
        return "THIS EXACT ERROR WAS FIXED BEFORE IN ANOTHER OF THE OWNER'S PROJECTS — this is what worked there (reuse it if it fits): $fix"
    }
}
