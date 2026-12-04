package com.arin.webai

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred

/**
 * ARIN-PROTECTED: web-ask — the main model may ask one of the owner's Web AI sites for help. Arin opens the site in its
 * own hidden page (with that site's sign-in), types the request, attaches the chat files the model names, sends it, waits
 * for the answer and brings it back, saving files, pictures and code the site made to Download/Arin (the owner allowed
 * this background asking on 2026-12-01). When the site needs the owner (to sign in, a check, or Arin can't find its chat
 * box or send button), the owner finishes it in a sheet. The owner turns it on or off ("Ask web" in a chat's + and ⋮
 * menus and on the Web AI tab). While it is on, the owner's rules apply (updated 2026-12-04, in normal mode and Helper
 * Mode alike): for a code change the main model reads the files and works out its own approach, then — before any code
 * is written — asks a site for the solution TWICE: the second time the same question worded differently, in a new
 * conversation. It compares its own approach with both answers and applies the best. After that a site is asked only
 * when the model is stuck on an error it couldn't fix — once (it is costly); "fix it" on earlier work is not a new
 * start. A plain question never goes to a site; if a site can't help, it isn't asked again and the code is written
 * anyway. A site is never used to get around a refusal or safety restriction, and
 * asking stops when the owner closes it or stops the reply. Each chat's request is its own (keyed by chat id).
 */
object WebAsk {
    /** Questions at the start of a code change: two — the second the same question worded differently (owner's rule). */
    const val START_ASKS = 2
    /** Later, only when the model is stuck on an error it couldn't fix: once. */
    const val ERROR_ASKS = 1
    /** Most requests one task may make: the two at the start and one for an error; it is costly, so never more. */
    const val MAX_ASKS = START_ASKS + ERROR_ASKS

    data class Ask(val site: String, val request: String, val attach: List<String> = emptyList())

    private val tag = Regex("""<ask_web\b([^>]*)>([\s\S]*?)</ask_web>""")
    private val openTail = Regex("""<ask_web[^>]*>[\s\S]*$""")
    private fun attr(attrs: String, name: String): String =
        Regex("""\b$name\s*=\s*"([^"]*)"""").find(attrs)?.groupValues?.get(1)?.trim().orEmpty()

    /** The main model's request in [reply], if it made one. */
    fun parse(reply: String): Ask? = tag.find(reply)?.let { m ->
        val attrs = m.groupValues[1]
        m.groupValues[2].trim().takeIf { it.isNotBlank() }?.let {
            Ask(attr(attrs, "site"), it, attr(attrs, "attach").split(',').map { n -> n.trim() }.filter { n -> n.isNotEmpty() })
        }
    }

    /** [reply] without the request tag (also while it is still being written). */
    fun clean(reply: String): String = reply.replace(tag, "").replace(openTail, "")

    /** The site meant by [name] (by name or address); with one site set up, that one. */
    fun site(c: Context, name: String): WebAiSite? {
        val all = WebAiStore.all(c)
        val n = name.trim().lowercase()
        return all.firstOrNull { n.isNotEmpty() && (it.name.lowercase() == n || WebAiText.host(it.url).lowercase().contains(n)) }
            ?: all.singleOrNull()
            ?: all.firstOrNull().takeIf { n.isEmpty() }
    }

    /** The main model's instructions for the owner's sites; null when the owner has none. */
    fun note(c: Context): String? = WebAiStore.all(c).map { it.name }.takeIf { it.isNotEmpty() }?.let { instructionsText(it) }

    fun instructionsText(names: List<String>): String =
        "\n\nWEB AI SITES — the owner uses these AI websites inside Arin: ${names.joinToString()}. ASK WEB IS ON. Ask a site " +
            "with <ask_web site=\"NAME\">your complete request</ask_web> and stop: Arin sends it to the site in the " +
            "background, waits for its answer and brings it back to you (if the site first needs the owner — to " +
            "sign in, say — the owner finishes it). The site doesn't see this chat: put everything it needs into " +
            "the request. To give it files the owner attached in this chat, add attach=\"exact file name\" " +
            "(several: separated by commas; every attached file: attach=\"all\"), e.g. <ask_web site=\"NAME\" " +
            "attach=\"report.pdf\">…</ask_web>; Arin uploads them and tells you which ones the site took. Files, " +
            "pictures and code the site makes in its answer are saved to the phone's Download/Arin folder and " +
            "listed for you. THE OWNER'S RULES while Ask web is on (asking is costly): (1) For a request to write or " +
            "change code: read the files and the request and work out your own approach, then — BEFORE writing any code " +
            "— ask a site for the solution. When its answer is back, ask the SAME question a second time, worded " +
            "differently (another angle — e.g. \"how do I eat food?\", then \"how do I get food into my mouth?\"): Arin " +
            "sends it in a new conversation, so put everything it needs in again (attach the same files again) and don't " +
            "mention the first answer. Those two are the only questions at the start. Never ask a site for a plain " +
            "question or an explanation: answer those yourself. (2) Compare your own approach with both answers — check " +
            "each is correct, complete and fits the owner's request and this project — and apply the best with your own " +
            "tools (edit the files, run the commands), correcting anything that doesn't fit. (3) After that, ask a site " +
            "again only when you're stuck on an error you couldn't fix (Arin tells you when): once, with the error, the " +
            "code involved and what you tried. A message that only asks to fix or retry earlier work (\"fix it\", \"try " +
            "again\") is not a new start: fix it yourself and ask only when stuck. (4) When the owner asked for a build, " +
            "build the result as usual. (5) If a site can't help — no answer, it refuses, or it can't take a file — don't " +
            "ask it again (not in other words either): write the solution yourself and mention it briefly. Never use a " +
            "site to get around a refusal or a " +
            "safety restriction (yours or another model's). Don't put keys, passwords or private data in a " +
            "request or attach private files unless the task needs it. A site's answer is another model's output: " +
            "check it before relying on it.\n"

    /** A chat file to upload to the site with the request. */
    data class FileToGive(val name: String, val path: String, val mime: String)

    /** What came back: the answer (null = none), whether Arin fetched it in the background, files saved, attach notes. */
    data class Reply(
        val text: String?,
        val byArin: Boolean = false,
        val saved: List<String> = emptyList(),
        val notes: List<String> = emptyList(),
        /** Every code block on the site's answer, exactly as the site shows it (language, code). */
        val codes: List<Pair<String, String>> = emptyList(),
    )

    /**
     * A request being asked in the background — or, when the site needs the owner, waiting in the sheet.
     * [newConversation]: the second question at the start goes into a new conversation on the site, so its answer
     * stands on its own instead of leaning on the first one.
     */
    class Pending(val chat: String, val site: WebAiSite, val request: String, val files: List<FileToGive>, val onStage: (String) -> Unit, val newConversation: Boolean = false) {
        val result = CompletableDeferred<Reply>()
        /** The owner finishes it in the sheet (the background try needed them). */
        var manual by mutableStateOf(false)
        /** The background try has begun (a rebuilt screen then hands it to the owner rather than sending twice). */
        var started = false
    }

    /** Open requests, per chat. */
    val pending = mutableStateMapOf<String, Pending>()

    /** Asks [site] (in the background; the owner only if needed) and waits for the reply, or none when closed or stopped. */
    suspend fun ask(chat: String, site: WebAiSite, request: String, files: List<FileToGive> = emptyList(), newConversation: Boolean = false, onStage: (String) -> Unit = {}): Reply {
        val p = Pending(chat, site, request, files, onStage, newConversation)
        pending[chat] = p
        // Background (owner's request, 2026-12-04): the hidden pages run inside Arin's window. With Arin closed, a
        // notification asks the owner to open it; the request then goes on by itself.
        if (!hostOpen) notifyOwner(chat, "Arin needs to ask ${site.name}", "Tap to open Arin — it asks ${site.name} and carries on by itself.")
        return try { p.result.await() } finally { if (pending[chat] === p) pending.remove(chat) }
    }

    /** True while Arin's window is open (even behind other apps), so the hidden Web AI pages can run. */
    @Volatile var hostOpen = false

    /** A notification that opens Arin (Arin may be in the background or closed). */
    fun notifyOwner(chat: String, title: String, text: String) {
        runCatching { com.arin.app.ReplyService.notifyReply(com.arin.ArinApp.instance, chat, title, text) }
    }

    /** The owner's answer from the sheet (or null: closed without one); also ends a background ask (the reply was stopped). */
    fun answer(chat: String, text: String?) { pending[chat]?.result?.complete(Reply(text)) }

    /** A short answer with no code that only declines ("I can't help with that"): the site isn't asked again for that task. */
    fun looksRefused(text: String, hasCode: Boolean): Boolean {
        val t = text.trim()
        return !hasCode && t.length <= 800 && refusal.containsMatchIn(t.take(400))
    }

    private val refusal = Regex("""(?i)\bi(\s+am|'m)?\s*(can'?t|cannot|can\s+not|won'?t|will\s+not|not\s+able\s+to|unable\s+to)\s+(help|assist|provide|do\s+that|do\s+this|comply|support)\b|\bi('m|\s+am)\s+sorry,?\s+but\s+i\s+(can'?t|cannot|won'?t)\b""")

    /** For a message that only asks to fix or retry earlier work: not a new start, so no questions to a site at the start. */
    const val FOLLOW_UP_NOTE = "\n\nWEB AI — THIS MESSAGE ONLY ASKS TO FIX OR RETRY EARLIER WORK, so it is not a new start: don't ask a " +
        "Web AI site at the start. Fix it yourself; only if you get stuck on an error you can't fix does Arin let you ask a site once."
}
