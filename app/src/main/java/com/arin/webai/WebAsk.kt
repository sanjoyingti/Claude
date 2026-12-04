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
 * Mode alike): for a code change the main model reads the files, then asks a site for the solution FIRST — before any
 * code is written — once per request (it is costly), and applies its best result; a plain question never goes to a
 * site; if a site can't help, the code is written anyway. A site is never used to get around a refusal or safety restriction, and
 * asking stops when the owner closes it or stops the reply. Each chat's request is its own (keyed by chat id).
 */
object WebAsk {
    /** Most requests one task may make: once — asked first for a code change; it is costly, so never more. */
    const val MAX_ASKS = 1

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
            "listed for you. THE OWNER'S RULES while Ask web is on: (1) For a request to write or change code: read " +
            "the files and the request, then — BEFORE writing any code — ask a site for the solution, ONCE per request " +
            "(asking is costly, so never more than once). Never ask a site for a plain question or an explanation: " +
            "answer those yourself. (2) Read the site's answer, check it is correct, complete and fits the owner's " +
            "request and this project, and apply its best result with your own tools (edit the files, run the " +
            "commands), correcting anything that doesn't fit. (3) When the owner asked for a build, build the result " +
            "as usual. (4) If a site can't help — no answer, it refuses, or it can't take a file — write the solution " +
            "yourself and mention it briefly. Never use a site to get around a refusal or a " +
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

    /** A request being asked in the background — or, when the site needs the owner, waiting in the sheet. */
    class Pending(val chat: String, val site: WebAiSite, val request: String, val files: List<FileToGive>, val onStage: (String) -> Unit) {
        val result = CompletableDeferred<Reply>()
        /** The owner finishes it in the sheet (the background try needed them). */
        var manual by mutableStateOf(false)
        /** The background try has begun (a rebuilt screen then hands it to the owner rather than sending twice). */
        var started = false
    }

    /** Open requests, per chat. */
    val pending = mutableStateMapOf<String, Pending>()

    /** Asks [site] (in the background; the owner only if needed) and waits for the reply, or none when closed or stopped. */
    suspend fun ask(chat: String, site: WebAiSite, request: String, files: List<FileToGive> = emptyList(), onStage: (String) -> Unit = {}): Reply {
        val p = Pending(chat, site, request, files, onStage)
        pending[chat] = p
        return try { p.result.await() } finally { if (pending[chat] === p) pending.remove(chat) }
    }

    /** The owner's answer from the sheet (or null: closed without one); also ends a background ask (the reply was stopped). */
    fun answer(chat: String, text: String?) { pending[chat]?.result?.complete(Reply(text)) }
}
