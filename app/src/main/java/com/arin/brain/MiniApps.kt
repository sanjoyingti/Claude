package com.arin.brain

import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Small apps made from one sentence: one page each, with its own icon, its own memory and a few of Arin's abilities. */
object MiniApps {
    class App(val id: String, val dir: File) { private val j = runCatching { JSONObject(File(dir, "app.json").readText()) }.getOrDefault(JSONObject()); val name: String get() = j.optString("name", "App"); val mark: String get() = j.optString("mark").ifBlank { name.take(1) }; val color: String get() = j.optString("color", "#14524E"); val about: String get() = j.optString("about"); val at: Long get() = j.optLong("at"); val page get() = File(dir, "index.html") }
    private val home get() = File(Prefs.app.filesDir, "brain/mini").apply { mkdirs() }
    var tick by mutableIntStateOf(0); var busy by mutableStateOf(""); var count by mutableIntStateOf(0)
    fun all(): List<App> = home.listFiles().orEmpty().filter { File(it, "index.html").exists() }.map { App(it.name, it) }.sortedByDescending { it.at }
    fun find(id: String): App? = File(home, id).takeIf { File(it, "index.html").exists() }?.let { App(id, it) }
    fun save(id: String, html: String, name: String, mark: String, color: String, about: String): App { val d = File(home, id).apply { mkdirs() }; val p = File(d, "index.html"); if (p.exists()) p.copyTo(File(d, "before.html"), true); p.writeText(html); File(d, "app.json").writeText(json("name" to name, "mark" to mark, "color" to color, "about" to about, "at" to System.currentTimeMillis()).toString()); onMain { tick++ }; return App(id, d) }
    fun edit(a: App, name: String = a.name, mark: String = a.mark, color: String = a.color) { File(a.dir, "app.json").writeText(json("name" to name, "mark" to mark, "color" to color, "about" to a.about, "at" to a.at).toString()); tick++ }
    fun drop(a: App) { a.dir.deleteRecursively(); tick++ }
    fun undo(a: App) { val b = File(a.dir, "before.html"); if (b.exists()) { val s = b.readText(); a.page.copyTo(b, true); a.page.writeText(s); tick++ } }

    private const val RULES = """Write one complete small app as a single HTML file for a phone: 360 px wide, touch, light and dark (prefers-color-scheme). All CSS and JavaScript inside the file, so that it opens offline; draw pictures with CSS, SVG or canvas. Use the internet only where the wish needs something from there. Clear words, buttons at least 44 px high, text contrast at least 4.5 to 1. It must work fully: no placeholders.
The object Arin is there: Arin.save(key, text) and Arin.load(key) keep things on the phone (load gives "" if there is nothing); Arin.ask(question) returns a Promise with an answer of the AI; Arin.notify(title, text); Arin.remind(minutes, title, text); Arin.share(text); Arin.copy(text); Arin.vibrate(ms). Use Arin.save for everything the user enters.
Answer with the HTML only, beginning with <!doctype html>. Put into the head: <title>short name</title> <meta name="mark" content="one emoji or letter"> <meta name="color" content="#RRGGBB for the icon"> <meta name="description" content="one sentence">."""

    /** Makes a new one, or changes [old] by the owner's words. */
    fun make(wish: String, old: App? = null, then: (App) -> Unit = {}) = onMain {
        if (busy.isNotEmpty()) return@onMain Nav.say("One at a time"); busy = if (old == null) "Making it" else "Changing it"; count = 0; BrainService.hold("mini")
        runCatching {
            val n = java.util.concurrent.atomic.AtomicInteger(); val q = if (old == null) "The app: $wish" else "Here is an app:\n${withContext(Dispatchers.IO) { old.page.readText() }}\n\nChange it like this: $wish\nAnswer with the whole new file."
            val s = Engine.think(q, RULES, 24_000, { t -> val c = n.addAndGet(t.length); if (c / 300 != (c - t.length) / 300) onMain { count = c } })
            val i = Regex("(?i)<!doctype html|<html").find(s)?.range?.first ?: throw BrainError("The answer was no page. Try again, or choose a stronger model."); val html = s.substring(i).substringBeforeLast("</html>") + "</html>"
            fun m(k: String) = Regex("(?i)<meta\\s+name=[\"']$k[\"']\\s+content=[\"']([^\"']*)").find(html)?.groupValues?.get(1)?.trim().orEmpty()
            withContext(Dispatchers.IO) { save(old?.id ?: java.util.UUID.randomUUID().toString().take(8), html, old?.name ?: Regex("(?i)<title>([^<]{1,40})").find(html)?.groupValues?.get(1)?.trim() ?: wish.take(20), old?.mark ?: m("mark").ifBlank { wish.take(1).uppercase() }, old?.color ?: m("color").takeIf { Regex("#[0-9a-fA-F]{6}").matches(it) } ?: "#14524E", old?.about ?: m("description").ifBlank { wish.take(120) }) }
        }.onSuccess { if (!com.arin.ArinApp.inForeground) BrainService.alert(it.id.hashCode(), it.name + " is ready", it.about, "mini", it.id); then(it) }.onFailure { Nav.say(it.message ?: "It didn't work") }
        busy = ""; BrainService.release("mini")
    }
    fun open(a: Activity, id: String) { if (find(id) != null) a.startActivity(Intent(a, MiniAppActivity::class.java).setData(Uri.parse("arin-mini:$id")).putExtra("id", id).addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_NEW_TASK)) }
    fun pin(a: App) = Pins.pin("mini-" + a.id, a.name, "mini", a.id, Pins.picture("", hexInt(a.color), a.mark))
    private fun hexInt(s: String) = runCatching { android.graphics.Color.parseColor(s) }.getOrDefault(0xFF14524E.toInt())
}

/** What a mini app may use of Arin. Each one keeps its own things. */
class MiniBridge(private val id: String, private val view: WebView) {
    private val sp = Prefs.app.getSharedPreferences("mini_$id", 0)
    @JavascriptInterface fun save(k: String, v: String) = sp.edit().putString(k, v).apply()
    @JavascriptInterface fun load(k: String): String = sp.getString(k, "") ?: ""
    @JavascriptInterface fun askNative(n: Int, q: String) { onMain { val r = runCatching { Engine.think(q.take(20_000), "You answer inside a small app. Answer briefly, without marks or headings unless asked.", 1500) }; view.evaluateJavascript("Arin._answer($n,${r.isSuccess},${q(r.getOrElse { it.message ?: "No answer" })})", null) } }
    @JavascriptInterface fun notify(t: String, s: String) = BrainService.alert((id + t).hashCode(), t, s, "mini", id)
    @JavascriptInterface fun remind(min: Double, t: String, s: String) { Timers.set("note", System.currentTimeMillis() + (min * 60_000).toLong(), "none", s, id, t, "mini") }
    @JavascriptInterface fun share(s: String) = Out.share(emptyList(), s)
    @JavascriptInterface fun copy(s: String) { onMain { Out.copy(s, false) } }
    @Suppress("DEPRECATION") @JavascriptInterface fun vibrate(ms: Int) { (Prefs.app.getSystemService(android.content.Context.VIBRATOR_SERVICE) as android.os.Vibrator).vibrate(android.os.VibrationEffect.createOneShot(ms.coerceIn(1, 3000).toLong(), -1)) }
    companion object { const val JS = "(function(){if(window.Arin&&Arin._answer)return;var N=ArinPhone,w={},n=0;window.Arin={save:function(k,v){N.save(String(k),typeof v==='string'?v:JSON.stringify(v))},load:function(k){return N.load(String(k))},ask:function(q){return new Promise(function(a,b){w[++n]=[a,b];N.askNative(n,String(q))})},_answer:function(i,ok,s){var p=w[i];delete w[i];if(p)p[ok?0:1](ok?s:new Error(s))},notify:function(t,s){N.notify(String(t),String(s||''))},remind:function(m,t,s){N.remind(Number(m),String(t),String(s||''))},share:function(s){N.share(String(s))},copy:function(s){N.copy(String(s))},vibrate:function(m){N.vibrate(Number(m)||50)}}})();" }
}

/** Runs one mini app in a window of its own, so it shows up by itself among the open apps. */
class MiniAppActivity : androidx.activity.ComponentActivity() {
    private var web: WebView? = null
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b); val id = intent.getStringExtra("id") ?: intent.data?.schemeSpecificPart.orEmpty(); val a = MiniApps.find(id); if (a == null) { finish(); return }
        @Suppress("DEPRECATION") setTaskDescription(ActivityManager.TaskDescription(a.name, Pins.picture("", android.graphics.Color.parseColor(a.color), a.mark)))
        val host = "m$id.mini.arin"; val loader = WebViewAssetLoader.Builder().setDomain(host).addPathHandler("/", WebViewAssetLoader.InternalStoragePathHandler(this, a.dir)).build(); val errors = mutableStateListOf<String>()
        val w = WebView(this).apply {
            fill()
            settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.mediaPlaybackRequiresUserGesture = false; addJavascriptInterface(MiniBridge(id, this), "ArinPhone")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? { if (r.url.path == "/arin.js") return WebResourceResponse("text/javascript", "utf-8", MiniBridge.JS.byteInputStream()); if (r.isForMainFrame && r.url.host == host) { val h = a.page.readText(); val i = Regex("(?i)<head[^>]*>").find(h)?.range?.last?.plus(1) ?: 0; return WebResourceResponse("text/html", "utf-8", (h.substring(0, i) + "<script src=\"/arin.js\"></script>" + h.substring(i)).byteInputStream()) }; return loader.shouldInterceptRequest(r.url) }
                override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean { if (r.url.host == host) return false; runCatching { startActivity(Intent(Intent.ACTION_VIEW, r.url)) }; return true }
            }
            webChromeClient = object : WebChromeClient() { override fun onConsoleMessage(m: ConsoleMessage): Boolean { if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR && errors.size < 10) errors += "${m.message()}, line ${m.lineNumber()}"; return true } }
            loadUrl("https://$host/index.html")
        }
        web = w; onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() { if (w.canGoBack()) w.goBack() else finish() } })
        setContentView(ComposeView(this).apply { setContent { Dressed(rememberPal()) { Column(Modifier.fillMaxSize().background(pal.bg).systemBarsPadding().imePadding()) {
            AndroidView({ w }, Modifier.weight(1f).fillMaxWidth())
            if (MiniApps.busy.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(14.dp), Arrangement.spacedBy(12.dp)) { Busy(); T(MiniApps.busy + ", ${MiniApps.count} letters", 14f) }
            else if (errors.isNotEmpty()) Row(Modifier.fillMaxWidth().background(pal.card).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) { T("This app has a fault: " + errors.last(), 13f, lines = 2, modifier = Modifier.weight(1f)); T("Fix it", 14f, pal.accent, FontWeight.SemiBold, modifier = Modifier.tap { val e = errors.joinToString("\n"); errors.clear(); MiniApps.make("Fix these faults:\n$e", a) { w.reload() } }.padding(14.dp)) }
        } } } })
        if (Build.VERSION.SDK_INT >= 35) window.decorView.setBackgroundColor(0xFF000000.toInt())
    }
    override fun onDestroy() { web?.destroy(); super.onDestroy() }
}

@Composable
fun MiniAppsPage() {
    var wish by remember { mutableStateOf("") }; val l = remember(MiniApps.tick) { MiniApps.all() }; val p = pal
    fun open(a: MiniApps.App) { Nav.activity.get()?.let { MiniApps.open(it, a.id) } }
    Column(Modifier.fillMaxSize()) {
        TopBar("Mini apps") { IconBtn(Ico.load, "Bring one in from a file") { Nav.pick("*/*", false) { u -> onMain { val ok = withContext(Dispatchers.IO) { runCatching { val f = File(Prefs.app.cacheDir, "mini.in"); Prefs.app.contentResolver.openInputStream(u.first())!!.use { i -> f.outputStream().use { i.copyTo(it) } }; val id = java.util.UUID.randomUUID().toString().take(8); if (Out.looksText(f)) { val h = f.readText(); MiniApps.save(id, h, Regex("(?i)<title>([^<]{1,40})").find(h)?.groupValues?.get(1) ?: "App", "", "#14524E", "From a file") } else { val t = File(Prefs.app.cacheDir, "mini-$id"); Zips.open(f, t); val d = t.walkTopDown().first { it.name == "index.html" }.parentFile!!; d.copyRecursively(File(Prefs.app.filesDir, "brain/mini/$id"), true); t.deleteRecursively() } }.isSuccess }; MiniApps.tick++; Nav.say(if (ok) "It is here" else "That is not a mini app") } } } }
        Column(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(10.dp)) {
            Field(wish, { wish = it }, "What should the app do? For example: count my glasses of water and remind me every two hours", min = 3)
            Btn(if (MiniApps.busy.isEmpty()) "Make it" else "${MiniApps.busy}, ${MiniApps.count} letters", Modifier.fillMaxWidth(), on = wish.isNotBlank() && MiniApps.busy.isEmpty(), icon = Ico.star) { val w = wish; wish = ""; MiniApps.make(w) { open(it) } }
        }
        LazyVerticalGrid(GridCells.Adaptive(96.dp), Modifier.weight(1f), contentPadding = PaddingValues(14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { items(l, key = { it.id }) { a -> Column(Modifier.clip(RoundedCornerShape(18.dp)).tap(hold = { Nav.sheet { MiniMenu(a) { open(a) } } }) { open(a) }.padding(8.dp), Arrangement.spacedBy(7.dp), Alignment.CenterHorizontally) { Box(Modifier.size(58.dp).clip(RoundedCornerShape(18.dp)).background(hex(a.color)), Alignment.Center) { T(a.mark.take(4), 25f, androidx.compose.ui.graphics.Color.White) }; T(a.name, 13f, lines = 2, align = androidx.compose.ui.text.style.TextAlign.Center) } } }
        if (l.isNotEmpty()) Hint("   Hold an app to change it, share it or put its icon on the home screen."); Spacer(Modifier.navigationBarsPadding().imePadding())
    }
}
@Composable
private fun MiniMenu(a: MiniApps.App, open: () -> Unit) = Column(Modifier.padding(8.dp)) {
    Head(a.name, 19f, Modifier.padding(horizontal = 14.dp)); Hint("   " + a.about)
    RowItem("Change it", "Say what should be different", icon = Ico.edit) { Nav.closeSheet(); Nav.prompt("What should change?", lines = 3, yes = "Change it") { if (it.isNotBlank()) MiniApps.make(it, a) { open() } } }; if (File(a.dir, "before.html").exists()) RowItem("Back to the version before", icon = Ico.undo) { Nav.closeSheet(); MiniApps.undo(a); Nav.say("This is the version before") }
    RowItem("Icon on the home screen", icon = Ico.phone) { Nav.closeSheet(); MiniApps.pin(a) }; RowItem("Name and look of the icon", icon = Ico.paint) { Nav.closeSheet(); Nav.prompt("Name", a.name, yes = "Next") { n -> Nav.prompt("One emoji or letter", a.mark, yes = "Next") { m -> Nav.prompt("Colour", a.color) { c -> MiniApps.edit(a, n.ifBlank { a.name }, m.ifBlank { a.mark }, if (Regex("#[0-9a-fA-F]{6}").matches(c)) c else a.color) } } } }
    RowItem("Share", "A page that opens in any browser", icon = Ico.share) { Nav.closeSheet(); Out.shareText(a.name + ".html", a.page.readText()) }; RowItem("Open its code", icon = Ico.code) { Nav.closeSheet(); if (!Engine.linuxReady()) Nav.go("open", a.page.path) else onMain { val d = "${Proj.HOME}/mini-${a.id}"; withContext(Dispatchers.IO) { a.dir.copyRecursively(Engine.file(d).apply { mkdirs() }, true) }; Editor.root = d; Nav.go("code", "$d/index.html") } }
    RowItem("Delete", icon = Ico.bin, tint = pal.warn) { Nav.closeSheet(); Nav.confirm("Delete ${a.name}?", "What it has saved goes too.", "Delete", danger = true) { MiniApps.drop(a); Prefs.app.getSharedPreferences("mini_${a.id}", 0).edit().clear().apply() } }
}
