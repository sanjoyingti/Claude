package com.arin.llm

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.ConcurrentHashMap

/**
 * Moves a model's written-out reasoning out of its reply, so "</think>", "</analysis>" and the thoughts before them never
 * show as the answer.
 *
 * Many reasoning models (DeepSeek R1 / V3.1+ and their fine-tunes, QwQ, GLM) are served with the opening <think> already
 * put in by the chat template, so the reply starts with the reasoning and only the CLOSING tag appears. Once a model has
 * done that, every later reply from it starts as reasoning until its closing tag.
 */
class ThinkFilter(private val model: String) {
    private var inside = startsInside(model)
    private var held = ""

    /** Splits [chunk] into (reasoning?, text) parts, even when a tag arrives in pieces. */
    fun feed(chunk: String): List<Pair<Boolean, String>> {
        var s = held + chunk
        held = ""
        val out = mutableListOf<Pair<Boolean, String>>()
        while (s.isNotEmpty()) {
            val m = TAG.find(s)
            if (m != null) {
                val before = s.substring(0, m.range.first)
                val closing = m.groupValues[1] == "/"
                if (closing && !inside) {
                    // A closing tag with no opening one: everything before it in this reply was reasoning.
                    reasonsUnopened(model)
                    if (before.isNotEmpty()) out += true to before
                } else if (before.isNotEmpty()) out += inside to before
                inside = !closing
                s = s.substring(m.range.last + 1)
                continue
            }
            // Keep a possible half reasoning tag at the end for the next chunk (only the start of one of OUR tags is held,
            // so other tags and their attributes pass straight through, whole and unchanged).
            val lt = s.lastIndexOf('<')
            val keep = if (lt >= 0 && s.length - lt <= MAX_TAG && partialTag(s.substring(lt))) s.length - lt else 0
            if (s.length > keep) out += inside to s.substring(0, s.length - keep)
            held = s.takeLast(keep)
            break
        }
        return out
    }

    /** What's still held at the end (a "<" that never became a tag). */
    fun flush(): List<Pair<Boolean, String>> = if (held.isEmpty()) emptyList() else listOf(inside to held).also { held = "" }

    companion object {
        /** A reasoning tag, also with attributes (<think id="_1">) — the whole tag is taken out, never half of it. */
        private val TAG = Regex("""<(/?)(think|thinking|analysis|reasoning)(?:\s[^<>]{0,120})?>""", RegexOption.IGNORE_CASE)
        private val NAMES = listOf("think", "thinking", "analysis", "reasoning")
        private const val MAX_TAG = 140

        /** True for the unfinished start of a reasoning tag ("<thi", "</reason", "<think id=\"_"). */
        private fun partialTag(t: String): Boolean {
            val m = Regex("""^</?([a-zA-Z]{0,9})(\s[^<>]*)?$""").find(t) ?: return false
            val name = m.groupValues[1].lowercase()
            val attrs = m.groupValues[2]
            return if (attrs.isEmpty()) NAMES.any { it.startsWith(name) } else name in NAMES
        }

        /** Models seen writing reasoning without the opening tag (their replies start inside the reasoning). */
        private val unopened: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private fun key(model: String) = model.substringAfterLast('/').lowercase()
        fun startsInside(model: String) = key(model) in unopened
        fun reasonsUnopened(model: String) { unopened += key(model) }

        /** Wraps a reply stream: reasoning written into the text goes to the reasoning instead. */
        fun wrap(model: String, src: Flow<Delta>): Flow<Delta> = flow {
            val f = ThinkFilter(model)
            src.collect { d ->
                if (d is Delta.Text) for ((thought, part) in f.feed(d.text)) emit(if (thought) Delta.Thinking(part) else Delta.Text(part))
                else emit(d)
            }
            for ((thought, part) in f.flush()) emit(if (thought) Delta.Thinking(part) else Delta.Text(part))
        }

        /**
         * A finished reply that still holds written-out reasoning (it arrived before Arin knew this model does that):
         * everything up to the last unmatched closing tag, and every <think>…</think> block, is taken out.
         */
        fun clean(reply: String): String {
            var r = reply.replace(Regex("""(?is)<(think|thinking|analysis|reasoning)(?:\s[^<>]{0,120})?>.*?</\1\s*>"""), "")
            val last = Regex("""(?i)</(think|thinking|analysis|reasoning)\s*>""").findAll(r).lastOrNull()
            if (last != null) r = r.substring(last.range.last + 1)
            return r.replace(Regex("""(?i)<(think|thinking|analysis|reasoning)(?:\s[^<>]{0,120})?>[\s\S]*$"""), "").trimStart()
        }
    }
}
