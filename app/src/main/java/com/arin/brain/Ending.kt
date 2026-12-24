package com.arin.brain

import com.arin.selffix.TaskSummary

/**
 * The owner's rule for every tab of Arin, kept in the new chats too: no task ends without a summary in plain English, whether it was
 * finished, failed, was stopped or was cut off. The AI writes it. When it didn't, Arin writes one here from the steps that ran, without
 * asking an AI, with the same words as in Arin's own chat (TaskSummary).
 */
object Ending {
    /** Fills [Msg.end] when the task ran something and its answer has no summary yet. */
    fun close(m: Msg) {
        val steps = m.lanes.flatMap { it.steps.toList() }
        if (steps.isEmpty() || m.end.isNotBlank() || TaskSummary.hasSummary(m.text)) return
        val did = steps.flatMap(::plain).filter { it.isNotBlank() }.distinct(); val shown = did.takeLast(6)
        val out = ArrayList<String>()
        if (did.size > shown.size) out += "…and ${did.size - shown.size} earlier steps"
        out += shown
        if (m.pick.isNotEmpty() && m.lanes.size > 1) out += "Chose the result of ${Hands.name(m.pick)}" + if (m.why.isNotBlank()) ": ${m.why.trimEnd('.')}" else ""
        if (m.changed.isNotEmpty()) out += "Your project has ${m.changed.size} changed or new file${if (m.changed.size == 1) "" else "s"}"
        if (m.tests.isNotEmpty()) out += "The project's own tests: ${m.tests} pass"
        val back = if (m.changed.isNotEmpty()) " Undo takes back what was changed so far." else ""
        val next = when (m.state) {
            "done" -> { "Check the result above. Tell me what to change or what to do next." }
            "stopped" -> { out += "You stopped it, or it was cut off, before it was finished"; "Say “go on”, and I take it up from where it stopped.$back" }
            else -> { out += "⚠️ It did not finish. The reason is above"; "Say “go on”, and I try it another way. You can also pick another harness or model.$back" }
        }
        m.end = "**Summary — what I did:**\n" + out.joinToString("\n") { "- $it" } + "\n\n**What to do next:**\n- $next"
    }

    /** One step in everyday words. A change that is tested in the same step gives two. */
    private fun plain(s: Step): List<String> {
        val t = s.title.trim(); val then = t.substringAfter(", then ", "")
        return when {
            s.kind == "edit" || t.startsWith("Edit ") -> listOf("Wrote and changed the files for it") + if (then.isNotBlank()) listOf(word(then)) else emptyList()
            s.kind == "read" || t.startsWith("Read ") -> listOf("Looked through the files")
            else -> listOf(word(t))
        }
    }
    private fun word(t: String): String {
        val a = Regex("^arin (\\w+)").find(t)?.groupValues?.get(1)
        return when {
            a in setOf("open", "read", "page", "tap", "type", "js", "shot", "web") -> "Looked it up in the browser"
            a == "ask" -> "Asked you a question"
            a in setOf("notes", "remember", "recall") -> "Kept or read notes"
            a == "deliver" -> "Gave you a file"
            a != null -> "Used the phone for it"
            Regex("unittest|pytest|\\bnpm (run )?test|node --test|gradlew? .*test|jest|vitest|cargo test|go test").containsMatchIn(t) -> "Ran the tests"
            Regex("^(node|python3?|bash|sh|php|ruby|java) [\\w./-]+").containsMatchIn(t) -> "Tried the program"
            else -> TaskSummary.plain(t)
        }
    }

    /** What was done, without the longer parts around it: for the notice outside Arin and for reading in a hurry. */
    fun short(text: String): String = (Regex("(?is)\\bSummary\\b[^:\\n]{0,40}:\\**:?\\s*(.+?)(?=\\n\\s*[#*]*\\s*What to do next|\\z)").find(text)?.groupValues?.get(1) ?: text)
        .replace("**", "").replace(Regex("(?m)^\\s*[-•] "), "").trim()
}
