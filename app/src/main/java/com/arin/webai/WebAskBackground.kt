package com.arin.webai

import android.annotation.SuppressLint
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The hidden pages web-ask uses (see [WebAsk]): one per chat AND site — tab isolation: each of Arin's chats talks to the
 * site in its own conversation on the site, never in another chat's (a new page first starts a new chat on the site, so
 * it doesn't continue an older conversation either). A page is opened as soon as the main model starts writing a request
 * ([warm]) and kept for a while after an answer, so that chat's next request — or the next part of a big file — goes
 * straight into its own open conversation on the site without loading it again.
 */
object WebAskPages {
    class Page(val chat: String, val site: WebAiSite) {
        val key get() = "$chat|${site.id}"
        /** Not used yet: start a new conversation on the site before the first request. */
        @Volatile var fresh = true
        var web: WebView? = null
        var loaded by mutableStateOf(false)
        @Volatile var lastUsed = System.currentTimeMillis()
        @Volatile var busy = false
        /** Downloads the site started by itself (its own "download" button) while a request was open. */
        val siteSaved = mutableListOf<String>()
    }

    val pages = mutableStateMapOf<String, Page>()

    /** Opens [site]'s hidden page now (or keeps the open one): the request that follows doesn't wait for it to load. */
    fun warm(chat: String, site: WebAiSite): Page {
        val k = "$chat|${site.id}"
        return (pages[k] ?: Page(chat, site).also { pages[k] = it }).also { it.lastUsed = System.currentTimeMillis() }
    }

    /** How long an idle page stays open. */
    const val KEEP_MS = 15 * 60_000L
}

/**
 * Hosts the hidden pages behind Arin's screens (MainActivity draws the app over them), so each site runs like a normal
 * open page while the owner keeps using Arin, and runs the background requests on them. Touches never reach them. When
 * a site needs the owner, the request is handed to the sheet in its chat ([WebAsk.Pending.manual]).
 */
@Composable
fun WebAskBackground() {
    // The hidden pages live in Arin's window: while it's open (even behind other apps) requests run here.
    DisposableEffect(Unit) { WebAsk.hostOpen = true; onDispose { WebAsk.hostOpen = false } }
    WebAskPages.pages.values.toList().forEach { pg -> key(pg.key) { HiddenPage(pg) } }
    WebAsk.pending.values.filter { !it.manual }.forEach { p -> key(p) { AskRunner(p) } }
    // Idle pages close after a while.
    LaunchedEffect(Unit) {
        while (true) {
            delay(60_000)
            val now = System.currentTimeMillis()
            WebAskPages.pages.values.filter { !it.busy && now - it.lastUsed > WebAskPages.KEEP_MS }.forEach { WebAskPages.pages.remove(it.key) }
        }
    }
}

@SuppressLint("ClickableViewAccessibility")
@Composable
private fun HiddenPage(pg: WebAskPages.Page) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val hooks = remember {
        SiteHooks(
            progress = { if (it >= 100) pg.loaded = true },
            title = { },
            chooser = { cb, _ -> cb.onReceiveValue(null); true },
            mic = { it.deny() },
            download = { w, url, ua, disp, mime, cookies ->
                scope.launch { download(ctx, w, url, ua, disp, mime, cookies)?.let { pg.siteSaved += "Download/Arin/$it" } }
            },
            openWindow = { pw -> destroyLater(pw) },
            closeWindow = { },
            // The hidden page crashed or was ended for memory: dropped; the next request opens a fresh one.
            gone = { w -> if (pg.web === w) { pg.web = null; WebAskPages.pages.remove(pg.key) } },
        )
    }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { c ->
            WebView(c).apply {
                setUpSite(this, pg.site, WebAiStore.desktop(c, pg.site), hooks)
                // Behind Arin's screens: never touched, never takes the keyboard.
                setOnTouchListener { _, _ -> true }
                isFocusable = false; isFocusableInTouchMode = false
                loadUrl(pg.site.url)
                pg.web = this
            }
        },
    )
    DisposableEffect(pg) { onDispose { pg.web?.let { destroyLater(it) }; pg.web = null } }
}

/** One background request, start to finish, on its site's hidden page. Fast: short polls, and it never waits longer than needed. */
@Composable
private fun AskRunner(p: WebAsk.Pending) {
    val ctx = LocalContext.current
    val name = p.site.name

    fun handOver(why: String) {
        p.onStage("Over to you: $why Finish it on $name, then tap \"Use this answer\".")
        p.manual = true
        // Arin may be in the background (owner's request, 2026-12-04): a notification says it needs the owner.
        WebAsk.notifyOwner(p.chat, "Arin needs you on $name", "$why Tap to open Arin and finish it there.")
    }

    LaunchedEffect(p) {
        // Interrupted before (Arin's screen was rebuilt): the owner finishes it rather than Arin sending it twice.
        if (p.started) { handOver("Arin was interrupted while asking."); return@LaunchedEffect }
        p.started = true
        val pg = WebAskPages.warm(p.chat, p.site)
        while (pg.busy) delay(200)
        pg.busy = true
        try {
            p.onStage("Asking $name in the background…")
            var waited = 0
            while (pg.web == null && waited < 10_000) { delay(100); waited += 100 }
            val w = pg.web ?: run { handOver("$name didn't open."); return@LaunchedEffect }
            pg.siteSaved.clear()
            // This chat's first request on this page: start a new conversation on the site (never continue another one).
            if (pg.fresh) {
                var t0 = 0
                while (!pg.loaded && t0 < 15_000) { delay(250); t0 += 250 }
                if (PageJs.newChat(w) == "ok") delay(1_200)
                pg.fresh = false
            } else if (p.newConversation) {
                // The second question at the start (owner's rule, 2026-12-04): a new conversation, so the site's answer
                // stands on its own instead of leaning on its first one — its "New chat" button, else its start page again.
                if (PageJs.newChat(w) == "ok") delay(1_200)
                else {
                    pg.loaded = false
                    w.loadUrl(p.site.url)
                    var t1 = 0
                    while (!pg.loaded && t1 < 15_000) { delay(250); t1 += 250 }
                }
            }

            // 1. The request into the chat box — tried at once and every 250 ms while the page builds (up to 30 s).
            var put = false; var t = 0
            while (!put && t < 30_000) { put = PageJs.insertText(w, p.request) == "ok"; if (!put) { delay(250); t += 250 } }
            if (!put) { handOver("$name's chat box didn't appear (it may want you to sign in)."); return@LaunchedEffect }

            // 2. The chat's files, given to the site's own upload (or dropped into the box Arin just typed in).
            val notes = mutableListOf<String>()
            for (f in p.files) {
                p.onStage("Asking $name in the background: attaching ${f.name}…")
                val bytes = withContext(Dispatchers.IO) { runCatching { File(f.path).takeIf { it.length() <= 30L * 1024 * 1024 }?.readBytes() }.getOrNull() }
                if (bytes == null) { notes += "${f.name}: not attached (missing, or over 30 MB)"; continue }
                val before = PageJs.previewCount(w)
                when (PageJs.giveFile(w, bytes, f.name, f.mime)) {
                    "input", "pasted", "dropped" -> {
                        var shown = false; var s = 0
                        while (!shown && s < 15_000) { delay(250); s += 250; shown = PageJs.fileShown(w, f.name.take(14), before) }
                        notes += if (shown) "${f.name}: attached" else "${f.name}: handed to the site, but it didn't show it (it may have refused it — too big, or a type it doesn't take)"
                    }
                    "mismatch" -> notes += "${f.name}: not attached — $name doesn't take this type of file"
                    else -> notes += "${f.name}: not attached — $name has no file upload here"
                }
            }
            if (p.files.isNotEmpty()) delay(700)   // let uploads settle before sending

            // 3. Send: the site's send button, else Enter in the box. Sent = the request has left the box.
            val flat = p.request.replace(Regex("\\s+"), " ").trim()
            val snippet = flat.takeLast(minOf(50, flat.length))
            val textBefore = PageJs.pageText(w)
            val filesBefore = PageJs.findDownloads(w).map { it.kind + "|" + it.url + "|" + it.label }.toSet()
            var sent = false
            for (way in listOf("button", "enter")) {
                if (sent) break
                PageJs.send(w, way)
                var s = 0
                while (!sent && s < 4_000) { delay(200); s += 200; sent = !PageJs.boxHas(w, snippet.takeLast(30)) }
            }
            if (!sent) { handOver("Arin couldn't press $name's send button."); return@LaunchedEffect }

            // 4. The answer is done when the site's "stop" button is gone and the page has stopped growing: 1 s after a
            //    stop button was seen, else 3 s of no change (sites without one). Checked every 250 ms.
            p.onStage("$name is answering (in the background)…")
            var last = PageJs.textLength(w); var started = false; var sawStop = false; var stillMs = 0; var tMs = 0
            while (tMs < 360_000) {
                delay(250); tMs += 250
                val n = PageJs.textLength(w)
                val gen = PageJs.generating(w)
                if (gen) { sawStop = true; started = true }
                if (n != last) { if (n > last) started = true; stillMs = 0; last = n } else if (!gen) stillMs += 250
                if (started && stillMs >= (if (sawStop) 1_000 else 3_000)) break
                if (!started && tMs >= 120_000) break
            }

            // 5. The answer: what follows the request on the page, else everything new on it.
            var answer = PageJs.answerAfter(w, snippet)
            if (answer.isBlank()) {
                val after = PageJs.pageText(w)
                answer = after.substring(textBefore.commonPrefixWith(after).length).trim()
            }
            // 6. Files, pictures and code the site made in its answer: saved to Download/Arin.
            val saved = pg.siteSaved.toMutableList()
            val fresh = PageJs.findDownloads(w).filter { (it.kind + "|" + it.url + "|" + it.label) !in filesBefore }
            // Every code block of the answer, exactly as the site shows it (all of them, none cut off), for the model.
            val codes = fresh.filter { it.kind == "code" }.reversed().map { it.lang to PageJs.codeText(w, it.index) }.filter { it.second.isNotBlank() }
            fresh.take(10).forEach { f ->
                val got = if (f.kind == "code") {
                    val ext = f.lang.lowercase().filter { it.isLetterOrDigit() }.take(6).ifBlank { "txt" }
                    val n = "$name-code-${System.currentTimeMillis() / 1000}-${f.index}.$ext"
                    n.takeIf { saveBytes(ctx, n, "text/plain", PageJs.codeText(w, f.index).toByteArray()) }
                } else download(ctx, w, f.url, w.settings.userAgentString, null, null, siteCookies(w))
                got?.let { saved += "Download/Arin/$it" }
            }
            p.result.complete(WebAsk.Reply(answer.ifBlank { null }, byArin = true, saved = saved.distinct(), notes = notes, codes = codes))
        } finally {
            pg.web?.let { runCatching { siteCookies(it).flush() } }
            pg.busy = false
            pg.lastUsed = System.currentTimeMillis()
        }
    }
}
