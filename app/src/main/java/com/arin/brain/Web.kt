package com.arin.brain

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/** Arin's browser: tabs the owner and the AI both use. The AI reads a page as numbered items and acts on the numbers. */
object Web {
    class Tab(val id: Long = System.nanoTime()) {
        var title by mutableStateOf("New tab"); var url by mutableStateOf(""); var load by mutableStateOf(0); var desktop by mutableStateOf(false); var view: WebView? = null; val log = mutableStateListOf<Triple<String, String, String>>(); val net = mutableStateListOf<String>(); var back by mutableStateOf(false); var ahead by mutableStateOf(false)
    }
    val tabs = mutableStateListOf<Tab>()
    var at by mutableIntStateOf(0)
    val now get() = tabs.getOrNull(at)
    /** While the AI uses the browser this says what it does, and the owner sees it on the page. */
    var doing by mutableStateOf("")
    private const val PHONE = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val DESK = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    fun address(s: String): String { val t = s.trim(); return when { t.isEmpty() -> "about:blank"; Regex("^[a-z]+://|^about:|^file:|^data:").containsMatchIn(t) -> t; Regex("^(localhost|127\\.|10\\.|192\\.168\\.)[^ ]*").containsMatchIn(t) || Regex("^[^ /]+:\\d{2,5}(/.*)?$").matches(t) -> "http://$t"; !t.contains(' ') && Regex("^[^ ]+\\.[a-z]{2,}([/:?#].*)?$", RegexOption.IGNORE_CASE).matches(t) -> "https://$t"; else -> "https://duckduckgo.com/?q=" + Uri.encode(t) } }
    fun open(url: String, fresh: Boolean = tabs.isEmpty()): Tab { val t = if (fresh || now == null) Tab().also { tabs += it; at = tabs.lastIndex } else now!!; t.url = address(url); make(t).loadUrl(t.url); return t }
    fun close(t: Tab) { t.view?.let { (it.parent as? ViewGroup)?.removeView(it); it.destroy() }; val i = tabs.indexOf(t); tabs.remove(t); if (at >= i && at > 0) at--; }

    @SuppressLint("SetJavaScriptEnabled")
    fun make(t: Tab): WebView = t.view ?: WebView(Nav.activity.get() ?: Prefs.app).also { w ->
        t.view = w
        w.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        if (Nav.now.id != "browser") { val m = Prefs.app.resources.displayMetrics; w.measure(View.MeasureSpec.makeMeasureSpec(m.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(m.heightPixels, View.MeasureSpec.EXACTLY)); w.layout(0, 0, m.widthPixels, m.heightPixels) }
        w.settings.apply { javaScriptEnabled = true; domStorageEnabled = true; loadWithOverviewMode = true; useWideViewPort = true; builtInZoomControls = true; displayZoomControls = false; mediaPlaybackRequiresUserGesture = false; mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE; userAgentString = if (t.desktop) DESK else PHONE; setSupportMultipleWindows(false); allowFileAccess = false }
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, u: String, f: Bitmap?) { t.url = u; t.log.clear(); t.net.clear(); t.load = 5 }
            override fun onPageFinished(v: WebView, u: String) { t.url = u; t.title = v.title.orEmpty().ifBlank { Uri.parse(u).host ?: "Page" }; t.load = 100; t.back = v.canGoBack(); t.ahead = v.canGoForward() }
            override fun doUpdateVisitedHistory(v: WebView, u: String, r: Boolean) { t.url = u; t.back = v.canGoBack(); t.ahead = v.canGoForward() }
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? { val s = r.method + " " + r.url; onMain { if (t.net.size < 400) t.net += s }; return null }
            override fun onReceivedError(v: WebView, r: WebResourceRequest, e: WebResourceError) { if (r.isForMainFrame) onMain { t.log += Triple("error", "The page did not open: ${e.description}", "") } }
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean { val u = r.url; if (u.scheme in setOf("http", "https", "about", "data", "blob")) return false; Nav.open(if (u.scheme == "intent") runCatching { Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME).apply { component = null; selector = null } }.getOrDefault(Intent(Intent.ACTION_VIEW, u)) else Intent(Intent.ACTION_VIEW, u)); return true }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, p: Int) { t.load = p }
            override fun onReceivedTitle(v: WebView, s: String?) { t.title = s.orEmpty().ifBlank { "Page" } }
            override fun onConsoleMessage(m: ConsoleMessage): Boolean { if (t.log.size < 400) t.log += Triple(m.messageLevel().name.lowercase(), m.message(), m.sourceId().orEmpty().substringAfterLast('/') + ":" + m.lineNumber()); return true }
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean { Nav.pick(p.acceptTypes.firstOrNull { it.contains('/') } ?: "*/*", p.mode == FileChooserParams.MODE_OPEN_MULTIPLE) { cb.onReceiveValue(it.toTypedArray()) }; return true }
        }
        w.setDownloadListener { u, ua, cd, mime, _ -> runCatching { val n = URLUtil.guessFileName(u, cd, mime); Prefs.app.getSystemService(android.app.DownloadManager::class.java).enqueue(android.app.DownloadManager.Request(Uri.parse(u)).setMimeType(mime).addRequestHeader("User-Agent", ua).addRequestHeader("Cookie", CookieManager.getInstance().getCookie(u).orEmpty()).setTitle(n).setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED).setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, n)); Nav.say("Downloading $n") }.onFailure { Nav.say("That could not be downloaded") } }
    }

    fun desktop(t: Tab, on: Boolean) { t.desktop = on; t.view?.let { it.settings.userAgentString = if (on) DESK else PHONE; it.settings.textZoom = 100; if (on) it.setInitialScale(40) else it.setInitialScale(0); it.reload() } }

    // ---------------------------------------------------------------- for the AI

    suspend fun js(code: String): String = withContext(Dispatchers.Main) {
        val v = now?.let(::make) ?: throw BrainError("No page is open. Use: arin open <address>")
        val d = CompletableDeferred<String>()
        v.evaluateJavascript("(function(){try{var r=eval(${JSONObject.quote(code)});return typeof r==='string'?r:JSON.stringify(r)}catch(e){return 'Error: '+e.message}})()") { d.complete(it ?: "null") }
        withTimeoutOrNull(20_000) { d.await() }?.let { r -> runCatching { JSONTokener(r).nextValue().toString() }.getOrDefault(r) } ?: "No answer from the page"
    }
    suspend fun go(url: String): String { withContext(Dispatchers.Main) { open(url) }; delay(400); withTimeoutOrNull(25_000) { while ((now?.load ?: 100) < 100) delay(150) }; delay(500); return page() }
    /** The page as text, with a number for everything that can be pressed or written in. */
    suspend fun page(): String = js("""(function(){var n=0,out=[],seen=new Set();window.__arin=[];
function vis(e){var r=e.getBoundingClientRect(),s=getComputedStyle(e);return r.width>1&&r.height>1&&s.visibility!=='hidden'&&s.display!=='none'}
function walk(e){if(out.join('\n').length>14000)return;if(e.nodeType===3){var t=e.data.replace(/\s+/g,' ').trim();if(t)out.push(t);return}if(e.nodeType!==1||/^(SCRIPT|STYLE|NOSCRIPT|SVG|TEMPLATE)$/i.test(e.tagName))return;if(!vis(e)&&e.children.length===0)return;
var tag=e.tagName,act=/^(A|BUTTON|INPUT|TEXTAREA|SELECT|SUMMARY)$/.test(tag)||e.onclick||e.getAttribute('role')==='button'||e.isContentEditable&&!(e.parentElement&&e.parentElement.isContentEditable);
if(act&&vis(e)){window.__arin.push(e);var l=(e.innerText||e.value||e.placeholder||e.getAttribute('aria-label')||e.title||e.name||'').replace(/\s+/g,' ').trim().slice(0,90);out.push('['+window.__arin.length+'] '+(tag==='A'?'link':tag==='INPUT'?(e.type||'text')+' box'+(e.checked?' (on)':''):tag==='TEXTAREA'||e.isContentEditable?'text box':tag==='SELECT'?'list: '+[].slice.call(e.options,0,12).map(function(o){return o.text}).join(' / '):'button')+': '+l);return}
var kids=e.shadowRoot?e.shadowRoot.childNodes:e.childNodes;for(var i=0;i<kids.length;i++)walk(kids[i]);if(/^H[1-6]$/.test(tag)&&out.length)out[out.length-1]='# '+out[out.length-1]}
walk(document.body);return document.title+'\n'+location.href+'\n'+out.join('\n')})()""")
    suspend fun tap(n: Int): String { js("(function(){var e=window.__arin&&window.__arin[${n - 1}];if(!e)return 'There is no item $n. Run: arin page';e.scrollIntoView({block:'center'});e.focus&&e.focus();e.click();return 'ok'})()").let { if (it != "ok") return it }; delay(900); withTimeoutOrNull(15_000) { while ((now?.load ?: 100) < 100) delay(150) }; return page() }
    suspend fun type(n: Int, text: String): String = js("(function(){var e=window.__arin&&window.__arin[${n - 1}];if(!e)return 'There is no item $n. Run: arin page';e.focus();var t=${JSONObject.quote(text)};if(e.tagName==='SELECT'){var o=[].slice.call(e.options).filter(function(x){return x.text.trim()===t||x.value===t})[0];if(o)e.value=o.value}else if(e.isContentEditable){e.innerText=t}else{var p=Object.getOwnPropertyDescriptor(e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype,'value');p.set.call(e,t)}e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}));return 'Written'})()")
    suspend fun shot(): File = withContext(Dispatchers.Main) {
        val v = now?.view ?: throw BrainError("No page is open"); val w = v.width.coerceAtLeast(400); val h = v.height.coerceAtLeast(600)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); v.draw(android.graphics.Canvas(b).apply { translate(-v.scrollX.toFloat(), -v.scrollY.toFloat()) })
        withContext(Dispatchers.IO) { File(File(Prefs.app.cacheDir, "exports").apply { mkdirs() }, "page-${System.currentTimeMillis()}.png").also { f -> f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } } }
    }

    // ---- bookmarks
    val marks = mutableStateListOf<Pair<String, String>>()
    fun loadMarks() { if (marks.isEmpty()) marks += JSONArray(Prefs.raw("bookmarks").ifBlank { "[]" }).objects().map { it.optString("t") to it.optString("u") } }
    fun saveMarks() = Prefs.raw("bookmarks", jarr(marks.map { json("t" to it.first, "u" to it.second) }).toString())
}

@Composable
fun BrowserPage(arg: String) {
    LaunchedEffect(arg) { Web.loadMarks(); if (arg.isNotBlank()) Web.open(arg, Web.tabs.isNotEmpty() && Web.now?.url != "about:blank") }
    val p = pal; val t = Web.now
    var text by remember(t?.id, t?.url) { mutableStateOf(t?.url?.takeIf { it != "about:blank" }.orEmpty()) }
    var tools by remember { mutableStateOf("") }
    androidx.activity.compose.BackHandler(t?.back == true) { t?.view?.goBack() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(Ico.back, "Back", onClick = { Nav.back() })
            Field(text, { text = it }, "Search or type an address", Modifier.weight(1f), onDone = { Web.open(text) }, type = androidx.compose.ui.text.input.KeyboardType.Uri)
            IconBtn(Ico.dots, "Browser menu") { Nav.sheet { BrowserMenu { tools = it } } }
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Web.tabs.forEachIndexed { i, x -> Chip(x.title.take(22), i == Web.at, line = true, hold = { Web.close(x) }) { Web.at = i } }
            Chip("New tab", icon = Ico.plus) { Web.open("about:blank", true) }
        }
        if (t != null && t.load < 100) androidx.compose.material3.LinearProgressIndicator({ t.load / 100f }, Modifier.fillMaxWidth().height(3.dp), color = p.accent, trackColor = p.panel2)
        if (Web.doing.isNotEmpty()) Row(Modifier.fillMaxWidth().background(p.card).padding(horizontal = 16.dp, vertical = 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { Busy(); T("The AI: ${Web.doing}", 14f, lines = 2, modifier = Modifier.weight(1f)) }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (t == null || t.url == "about:blank" || t.url.isEmpty()) BrowserStart()
            else key(t.id) { AndroidView({ Web.make(t).also { (it.parent as? ViewGroup)?.removeView(it) } }, Modifier.fillMaxSize()) }
        }
        if (tools.isNotEmpty() && t != null) DevTools(t, tools) { tools = it }
        Row(Modifier.fillMaxWidth().background(p.bg).navigationBarsPadding().imePadding().padding(horizontal = 6.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            IconBtn(Ico.back, "Page back", if (t?.back == true) p.text else p.line2) { t?.view?.goBack() }
            IconBtn(Ico.next, "Page forward", if (t?.ahead == true) p.text else p.line2) { t?.view?.goForward() }
            IconBtn(Ico.again, "Load again") { t?.view?.reload() }
            IconBtn(Ico.mark, "Keep this page", if (Web.marks.any { it.second == t?.url }) p.accent else p.text) { if (t != null) { if (Web.marks.any { it.second == t.url }) Web.marks.removeAll { it.second == t.url } else Web.marks += t.title to t.url; Web.saveMarks() } }
            IconBtn(Ico.chat, "Ask the AI about this page") { onMain { val s = runCatching { Web.page() }.getOrDefault(""); Talk.new(""); Talk.now.draft = "About this page (${t?.url}):\n\n${s.take(6000)}\n\nMy question: "; Nav.go("chat") } }
        }
    }
}

@Composable
private fun BrowserStart() = LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
    item { Label("On this phone") }
    item { Panel { listOf("3000", "5173", "8000", "8080").forEachIndexed { i, x -> if (i > 0) Line(); RowItem("localhost:$x", "A page that runs in Arin's Linux", icon = Ico.screen, arrow = true) { Web.open("http://localhost:$x") } } } }
    if (Web.marks.isNotEmpty()) { item { Label("Kept pages") }; items(Web.marks.toList()) { (t, u) -> RowItem(t, u, icon = Ico.mark, arrow = true) { Web.open(u) } } }
}

@Composable
private fun BrowserMenu(tools: (String) -> Unit) {
    val t = Web.now
    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
        if (t != null) {
            TogRow("Desktop page", "Shows pages as on a computer", t.desktop) { Web.desktop(t, it) }
            RowItem("Developer tools", "Messages, requests, elements and storage of this page", icon = Ico.code) { Nav.closeSheet(); tools("messages") }
            RowItem("Open in Chrome", icon = Ico.globe) { Nav.closeSheet(); Nav.open(Intent(Intent.ACTION_VIEW, Uri.parse(t.url))) }
            RowItem("Copy the address", icon = Ico.copy) { Nav.closeSheet(); Out.copy(t.url) }
            RowItem("Save as PDF or print", icon = Ico.file) { Nav.closeSheet(); t.view?.let { v -> runCatching { (Nav.activity.get()!!.getSystemService(android.content.Context.PRINT_SERVICE) as android.print.PrintManager).print(t.title, v.createPrintDocumentAdapter(t.title), null) } } }
            RowItem("Close this tab", icon = Ico.x) { Nav.closeSheet(); Web.close(t) }
        }
        RowItem("Clear cookies and saved pages", icon = Ico.bin) { Nav.closeSheet(); Nav.confirm("Clear the browser?", "You will be signed out of the sites you opened here.", "Clear") { CookieManager.getInstance().removeAllCookies(null); WebStorage.getInstance().deleteAllData(); t?.view?.clearCache(true); Nav.say("Cleared") } }
    }
}

@Composable
private fun DevTools(t: Web.Tab, tab: String, set: (String) -> Unit) {
    val p = pal; var code by remember { mutableStateOf("") }; var out by remember { mutableStateOf("") }
    LaunchedEffect(tab) { out = when (tab) { "elements" -> runCatching { Web.js("document.documentElement.outerHTML.slice(0,60000)") }.getOrDefault(""); "storage" -> runCatching { Web.js("JSON.stringify({cookies:document.cookie,localStorage:Object.assign({},localStorage),sessionStorage:Object.assign({},sessionStorage)},null,1)") }.getOrDefault(""); else -> "" } }
    Column(Modifier.fillMaxWidth().height(290.dp).background(p.panel)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            listOf("messages" to "Messages ${t.log.size}", "requests" to "Requests ${t.net.size}", "elements" to "Elements", "storage" to "Storage").forEach { (k, n) -> Chip(n, tab == k, line = true) { set(k) } }
            Chip("Close", icon = Ico.x) { set("") }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp)) {
            when (tab) {
                "messages" -> items(t.log.toList()) { (l, m, w) -> Mono("$m  $w", 12f, if (l == "error") p.warn else if (l == "warning") p.amber else p.text, Modifier.padding(vertical = 3.dp)) }
                "requests" -> items(t.net.toList()) { Mono(it, 12f, modifier = Modifier.padding(vertical = 3.dp), lines = 3) }
                else -> item { androidx.compose.foundation.text.selection.SelectionContainer { Mono(out, 12f) } }
            }
        }
        if (tab == "messages") Field(code, { code = it }, "Run code in the page", Modifier.padding(8.dp), mono = true, onDone = { val c = code; code = ""; onMain { t.log += Triple("log", "> $c", ""); t.log += Triple("log", runCatching { Web.js(c) }.getOrElse { it.message ?: "" }, "") } })
    }
}
