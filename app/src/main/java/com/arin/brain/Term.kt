package com.arin.brain

import android.annotation.SuppressLint
import android.content.Context
import android.text.InputType
import android.util.Base64
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** A web page inside Arin that is typed into: keyboards must not change or hold back the letters. */
@SuppressLint("ViewConstructor")
class KeysView(c: Context, private val plain: Boolean) : WebView(c) {
    init { fill() }
    override fun onCreateInputConnection(o: EditorInfo): InputConnection? = super.onCreateInputConnection(o).also {
        if (plain) o.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        o.imeOptions = o.imeOptions or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }
}

/** Without this a web page inside Compose has no height of its own, and everything measured by the screen (100vh) is empty. */
fun WebView.fill() { layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT) }

/** The colours of the theme, for the editor's and the terminal's own pages. */
fun webLook(p: Pal, bg: androidx.compose.ui.graphics.Color = p.code) = json("bg" to bg.css(), "text" to p.text.css(), "accent" to p.accent.css(), "pick" to mix(bg, p.accent, .35f).css(), "dim" to p.muted.css(), "row" to mix(bg, p.text, .05f).css(), "panel" to p.panel2.css(), "line" to p.line2.css(), "fill" to p.fill.css(), "on" to p.onAccent.css(), "ok" to p.ok.css(), "warn" to p.warn.css(), "amber" to p.amber.css(),
    "key" to (if (p.dark) mix(p.second, androidx.compose.ui.graphics.Color.White, .25f) else p.second).css(), "name" to p.blue.css(), "prop" to p.soft.css(), "dark" to p.dark)

/** Answers of a page's own code. */
suspend fun WebView.ask(code: String): String = withContext(Dispatchers.Main) { val d = CompletableDeferred<String>(); evaluateJavascript("(function(){return $code})()") { d.complete(it ?: "null") }; withTimeoutOrNull(15_000) { d.await() }?.let { r -> runCatching { JSONTokener(r).nextValue().toString() }.getOrDefault(r) }.orEmpty() }
fun q(s: String): String = JSONObject.quote(s)

/** The terminals. They run in Arin's Linux and go on when the page or the app is closed. */
object Terms {
    class Term(val id: String, name: String) { var name by mutableStateOf(name); var open by mutableStateOf(true); var at = 0; var view: KeysView? = null; var ready = false; var job: Job? = null; var link by mutableStateOf(""); var tail = "" }
    val all = mutableStateListOf<Term>(); var now by mutableIntStateOf(0); var ctrl by mutableStateOf(false); var alt by mutableStateOf(false)
    /** A command and folder to open next (a script, a login, "terminal here"). */
    var wanted by mutableStateOf<Pair<String, String>?>(null); var trouble by mutableStateOf("")

    suspend fun sync() { val l = Engine.call("term/list").optJSONArray("terms").objects(); withContext(Dispatchers.Main) { all.filter { t -> l.none { it.optString("id") == t.id } }.forEach { drop(it) }; l.filter { j -> all.none { it.id == j.optString("id") } }.forEach { all += Term(it.optString("id"), it.optString("name")).apply { open = it.optBoolean("open") } } } }
    suspend fun open(cmd: String = "", cwd: String = "/root", name: String = ""): Term {
        val n = name.ifBlank { cwd.trimEnd('/').substringAfterLast('/').let { if (it == "work") "chat" else it }.ifBlank { "linux" } }
        val r = Engine.call("term/open", json("cmd" to cmd, "cwd" to cwd, "cols" to 60, "rows" to 24, "name" to n))
        return withContext(Dispatchers.Main) { Term(r.optString("id"), n).also { all += it; now = all.lastIndex } }
    }
    fun drop(t: Term) { t.job?.cancel(); t.view?.let { (it.parent as? android.view.ViewGroup)?.removeView(it); it.destroy() }; t.view = null; val i = all.indexOf(t); all.remove(t); if (now >= i && now > 0) now-- }
    fun close(t: Term) { drop(t); bg.launch(Dispatchers.IO) { runCatching { Engine.call("term/close", json("id" to t.id)) } } }
    fun type(t: Term, s: String) { bg.launch(Dispatchers.IO) { runCatching { Engine.call("term/write", json("id" to t.id, "data" to Base64.encodeToString(s.toByteArray(), Base64.NO_WRAP))) } } }
    private val sendLock = kotlinx.coroutines.sync.Mutex()
    private fun send(t: Term, b64: String) { bg.launch(Dispatchers.IO) { sendLock.lock(); try { runCatching { Engine.call("term/write", json("id" to t.id, "data" to b64)) } } finally { sendLock.unlock() } } }

    @SuppressLint("SetJavaScriptEnabled")
    fun view(t: Term, c: Context, look: String, size: Int): KeysView = t.view ?: KeysView(c, true).also { v ->
        t.view = v; v.settings.javaScriptEnabled = true; v.setBackgroundColor(0); v.isFocusableInTouchMode = true
        v.webViewClient = WebViewClient()
        v.addJavascriptInterface(object {
            @JavascriptInterface fun ready() { onMain { v.evaluateJavascript("Te.look($look,$size,'Jet, monospace')", null); t.ready = true; t.at = 0; listen(t) } }
            @JavascriptInterface fun typed(b: String) = send(t, b)
            @JavascriptInterface fun sized(c: Int, r: Int) { if (c > 3 && r > 1) bg.launch(Dispatchers.IO) { runCatching { Engine.call("term/size", json("id" to t.id, "cols" to c, "rows" to r)) } } }
            @JavascriptInterface fun mods() { onMain { ctrl = false; alt = false } }
        }, "Arin")
        v.loadUrl("file:///android_asset/brain/web/term.html")
    }

    private fun listen(t: Term) {
        t.job?.cancel()
        t.job = bg.launch(Dispatchers.IO) {
            var misses = 0
            while (isActive) {
                val r = runCatching { Engine.call("term/read", json("id" to t.id, "from" to t.at, "wait" to 25)) }.getOrElse { if (it is CancellationException) throw it; if (++misses > 5) return@launch; delay(800); null } ?: continue
                misses = 0
                if (r.optBoolean("gone")) { withContext(Dispatchers.Main) { t.open = false }; return@launch }
                val d = r.optString("data"); t.at = r.optInt("next", t.at)
                if (d.isNotEmpty()) { val s = (t.tail + String(Base64.decode(d, 0), Charsets.UTF_8)).takeLast(4000); t.tail = s; val l = Regex("https?://(?:localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0)(?::\\d+)?[^\\s\\u001b\"')]*").findAll(s).lastOrNull()?.value; withContext(Dispatchers.Main) { t.view?.evaluateJavascript("Te.feed('$d')", null); if (l != null) t.link = l.replace("0.0.0.0", "localhost") } }
                if (!r.isNull("code") && d.isEmpty()) { withContext(Dispatchers.Main) { t.open = false }; return@launch }
            }
        }
    }
}

@Composable
fun TerminalPage(arg: String) {
    val p = pal; val t = Terms.all.getOrNull(Terms.now); val look = remember(p.name) { webLook(p).toString() }; val size = (Prefs.sizeTerm * Prefs.sizeApp).toInt()
    LaunchedEffect(Terms.wanted) {
        if (!Engine.linuxReady()) return@LaunchedEffect
        runCatching { Terms.sync(); val w = Terms.wanted; Terms.wanted = null; if (w != null) Terms.open(w.first, w.second, if (w.first.isBlank()) "" else w.first.substringBefore(' ').substringAfterLast('/')) else if (Terms.all.isEmpty()) Terms.open("", if (Talk.now.project.isNotBlank()) Talk.now.project else "/root"); Terms.trouble = "" }.onFailure { if (it !is CancellationException) Terms.trouble = it.message ?: "The terminal did not open" }
    }
    LaunchedEffect(look, size) { Terms.all.forEach { if (it.ready) it.view?.evaluateJavascript("Te.look($look,$size,'Jet, monospace')", null) } }
    Column(Modifier.fillMaxSize().background(p.code)) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().background(p.bg).heightIn(min = 58.dp).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(4.dp)) { Terms.all.forEachIndexed { i, x -> val on = i == Terms.now; Row(Modifier.clip(RoundedCornerShape(12.dp)).background(if (on) p.panel3 else p.bg).tap(role = androidx.compose.ui.semantics.Role.Tab, hold = { Nav.prompt("Name of this terminal", x.name) { x.name = it.ifBlank { x.name } } }) { Terms.now = i }.heightIn(min = 40.dp).padding(horizontal = 14.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) { T(x.name, 14f, if (on) p.text else p.muted, FontWeight.Medium, lines = 1); if (!x.open) T("ended", 12f, p.muted) } } }
            IconBtn(Ico.plus, "New terminal") { Nav.sheet { NewTerm() } }
            IconBtn(Ico.dots, "Terminal menu") { if (t != null) Nav.sheet { TermMenu(t) } }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                !Engine.linuxReady() -> Empty(Ico.term, "Arin's Linux is not installed yet", "A small Ubuntu inside Arin. It needs about 5 minutes on Wi-Fi, once.", "Install it") { Nav.go("harnesses") }
                Terms.trouble.isNotEmpty() -> Empty(Ico.info, "The terminal did not open", Terms.trouble, "Try again") { Terms.trouble = ""; Terms.wanted = "" to "/root" }
                t == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { Busy(30.dp) }
                else -> key(t.id) { AndroidView({ c -> Terms.view(t, c, look, size).also { (it.parent as? android.view.ViewGroup)?.removeView(it); it.requestFocus() } }, Modifier.fillMaxSize()) }
            }
        }
        if (t != null) {
            if (t.link.isNotEmpty() || !t.open) Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp), Arrangement.spacedBy(8.dp)) {
                if (!t.open) Btn("Start again", Modifier.weight(1f), Kind.Soft, radius = 14.dp) { val n = t.name; Terms.close(t); onMain { runCatching { Terms.open("", "/root", n) } } }
                if (t.link.isNotEmpty()) Btn("Open " + t.link.removePrefix("http://").removePrefix("https://").take(22), Modifier.weight(1f), Kind.Soft, radius = 14.dp) { Nav.go("browser", t.link) }
                Btn("Send to chat", Modifier.weight(1f), Kind.Soft, radius = 14.dp) { onMain { val s = t.view?.ask("Te.picked()||Te.text(60)").orEmpty(); Talk.now.draft = (Talk.now.draft + "\n\nFrom the terminal:\n```\n" + s.takeLast(5000) + "\n```\n").trim(); Nav.go("chat") } }
            }
            if (Prefs.termKeys) Keys(t)
        }
        BottomBar()
    }
}

@Composable
private fun Keys(t: Terms.Term) {
    val p = pal
    fun key(s: String) { t.view?.evaluateJavascript("Te.key(${q(s)})", null) }
    fun mods() { t.view?.evaluateJavascript("Te.mod(${Terms.ctrl},${Terms.alt})", null) }
    Column(Modifier.fillMaxWidth().background(p.bg).padding(horizontal = 8.dp, vertical = 6.dp), Arrangement.spacedBy(6.dp)) {
        val own = Prefs.termRow.split(' ').filter { it.isNotBlank() }
        if (own.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(5.dp)) { own.forEach { k -> Box(Modifier.height(42.dp).widthIn(min = 42.dp).clip(RoundedCornerShape(11.dp)).background(p.panel2).tap(k) { key(k) }.padding(horizontal = 12.dp), Alignment.Center) { Mono(k, 13f) } } }
        listOf(listOf("ESC", "/", "-", "|", "HOME", "↑", "END", "PGUP"), listOf("TAB", "CTRL", "ALT", "~", "←", "↓", "→", "PGDN")).forEach { row -> Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(5.dp)) { row.forEach { k ->
            val on = k == "CTRL" && Terms.ctrl || k == "ALT" && Terms.alt
            Box(Modifier.weight(1f).height(42.dp).clip(RoundedCornerShape(11.dp)).background(if (on) p.accent else p.panel2).tap(when (k) { "↑" -> "Up"; "↓" -> "Down"; "←" -> "Left"; "→" -> "Right"; else -> k }, hold = if (k == "CTRL") ({ key("\u0003") }) else null) {
                when (k) { "ESC" -> key("\u001b"); "TAB" -> key("\t"); "CTRL" -> { Terms.ctrl = !Terms.ctrl; mods() }; "ALT" -> { Terms.alt = !Terms.alt; mods() }; "HOME" -> key("\u001b[H"); "END" -> key("\u001b[F"); "PGUP" -> key("\u001b[5~"); "PGDN" -> key("\u001b[6~"); "↑" -> key("\u001b[A"); "↓" -> key("\u001b[B"); "→" -> key("\u001b[C"); "←" -> key("\u001b[D"); else -> key(k) }
            }, Alignment.Center) { Mono(k, if (k.length > 3) 11f else 13f, if (on) p.onAccent else p.text, lines = 1) } } } }
    }
}

@Composable
private fun NewTerm() = Column(Modifier.padding(8.dp).verticalScroll(rememberScrollState())) {
    fun go(cmd: String, cwd: String, name: String = "") { Nav.closeSheet(); onMain { runCatching { Terms.open(cmd, cwd, name) }.onFailure { Nav.say(it.message ?: "It did not open") } } }
    RowItem("Linux", "Ubuntu, in its home folder", icon = Ico.term) { go("", "/root", "linux") }
    RowItem("In this chat's folder", Talk.now.folder.substringAfterLast('/'), icon = Ico.folder) { go("", Talk.now.folder) }
    Hands.ids.filter(Hands::installed).forEach { h -> RowItem(Hands.name(h), "The program itself, on its own login", icon = Ico.hub) { val b = "/root/.arin/brain/bin/"; go("HOME=/root " + when (h) { "claude" -> "claude || ${b}claude/claude"; "codex" -> "${b}codex/bin/codex"; "opencode" -> "${b}opencode/opencode"; "dsh" -> "PATH=${b}node/bin:\$PATH ${b}dsh/node_modules/.bin/dsh"; else -> "${b}agy/agy" }, Talk.now.folder, Hands.short(h)) } }
    Ssh.all().forEach { s -> RowItem(s.name, "SSH, ${s.user}@${s.host}", icon = Ico.link) { go(Ssh.command(s), "/root", s.name) } }
    RowItem("Another computer (SSH)", icon = Ico.plus, arrow = true) { Nav.go("ssh") }
}

@Composable
private fun TermMenu(t: Terms.Term) = Column(Modifier.padding(8.dp).verticalScroll(rememberScrollState())) {
    RowItem("Paste", icon = Ico.copy) { Nav.closeSheet(); t.view?.evaluateJavascript("Te.paste(${q(Out.clip())})", null) }
    RowItem("Choose text to copy", "Everything that was written, as plain text", icon = Ico.note) { Nav.closeSheet(); onMain { val s = t.view?.ask("Te.text()").orEmpty(); Nav.sheet { Column(Modifier.fillMaxHeight(.85f).padding(horizontal = 14.dp)) { Row(verticalAlignment = Alignment.CenterVertically) { Head("Text", 19f, Modifier.weight(1f)); T("Copy all", 14f, pal.accent, FontWeight.Medium, modifier = Modifier.tap { Out.copy(s) }.padding(12.dp)) }; SelectionContainer(Modifier.weight(1f)) { LazyColumn { items(s.lines().size) { Mono(s.lines()[it], 12.5f) } } } } } } }
    RowItem("Ask the AI about it", icon = Ico.chat) { Nav.closeSheet(); onMain { val s = t.view?.ask("Te.text(80)").orEmpty(); Talk.new(); Talk.now.draft = "This is my terminal. What does it mean, and what should I do?\n```\n${s.takeLast(5000)}\n```"; Nav.go("chat") } }
    RowItem("Clear", icon = Ico.bin) { Nav.closeSheet(); t.view?.evaluateJavascript("Te.reset()", null); Terms.type(t, "\u000c") }
    RowItem("Keep a command as a script", icon = Ico.bolt, arrow = true) { Nav.go("scripts") }
    RowItem("Icon on the home screen", icon = Ico.phone) { Nav.closeSheet(); Pins.pin("terminal", "Terminal", "term", "", Pins.picture(Ico.term, 0xFF1C222B.toInt())) }
    RowItem("Text size and font", icon = Ico.edit, arrow = true) { Nav.go("fonts") }
    RowItem("Name", icon = Ico.edit) { Nav.closeSheet(); Nav.prompt("Name of this terminal", t.name) { t.name = it.ifBlank { t.name } } }
    RowItem("Close this terminal", "What runs in it is ended", icon = Ico.x, tint = pal.warn) { Nav.closeSheet(); Terms.close(t) }
}

/** Other computers. Passwords are typed in the terminal and never kept; keys are made in Linux. */
object Ssh {
    class Host(val name: String, val host: String, val user: String, val port: Int) { fun json() = json("name" to name, "host" to host, "user" to user, "port" to port) }
    fun all() = runCatching { JSONArray(Prefs.raw("ssh").ifBlank { "[]" }).objects().map { Host(it.optString("name"), it.optString("host"), it.optString("user", "root"), it.optInt("port", 22)) } }.getOrDefault(emptyList())
    fun save(l: List<Host>) = Prefs.raw("ssh", jarr(l.map { it.json() }).toString())
    private fun safe(s: String) = "'" + s.replace("'", "") + "'"
    fun command(h: Host) = "command -v ssh >/dev/null || (echo 'Installing ssh once…'; apt-get install -y openssh-client >/dev/null); ssh -o ServerAliveInterval=30 -p ${h.port} ${safe(h.user + "@" + h.host)}; echo; read -n1 -p 'The connection has ended. Press a key.'"
}

@Composable
fun SshPage() = Page("Other computers (SSH)") {
    var l by remember { mutableStateOf(Ssh.all()) }; var a by remember { mutableStateOf("") }; var n by remember { mutableStateOf("") }; var key by remember { mutableStateOf("") }
    if (l.isNotEmpty()) Panel { l.forEachIndexed { i, h -> if (i > 0) Line(16.dp); RowItem(h.name, "${h.user}@${h.host}" + if (h.port != 22) ", port ${h.port}" else "", icon = Ico.link, trail = { IconBtn(Ico.bin, "Remove ${h.name}", pal.muted, 19.dp) { l = l - h; Ssh.save(l) } }) { Terms.wanted = Ssh.command(h) to "/root"; Nav.go("term") } } }
    Label("Add one"); Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Field(a, { a = it }, "user@address, or user@address:port", mono = true); Field(n, { n = it }, "Name"); Btn("Add", Modifier.fillMaxWidth(), on = a.isNotBlank()) { val m = Regex("^(?:([^@\\s]+)@)?([^:\\s]+)(?::(\\d+))?$").find(a.trim()); if (m == null) Nav.say("Write it as user@address") else { l = l + Ssh.Host(n.ifBlank { m.groupValues[2] }, m.groupValues[2], m.groupValues[1].ifBlank { "root" }, m.groupValues[3].toIntOrNull() ?: 22); Ssh.save(l); a = ""; n = "" } } }
    Label("Log in without a password"); Hint("Arin makes a key in Linux. Put the public part on the other computer, into ~/.ssh/authorized_keys.")
    Btn("Show my public key", Modifier.fillMaxWidth(), Kind.Line) { onMain { key = runCatching { Engine.sh("command -v ssh-keygen >/dev/null || apt-get install -y openssh-client >/dev/null; [ -f ~/.ssh/id_ed25519 ] || ssh-keygen -q -t ed25519 -N '' -f ~/.ssh/id_ed25519; cat ~/.ssh/id_ed25519.pub", timeout = 180).second.trim() }.getOrElse { it.message ?: "" } } }
    if (key.isNotEmpty()) Panel(Modifier.padding(top = 10.dp), pad = 14.dp) { Mono(key, 12.5f); Spacer(Modifier.height(8.dp)); Chip("Copy", icon = Ico.copy) { Out.copy(key) } }
}

@Composable
fun ScriptsPage() = Page("One-tap scripts", actions = { IconBtn(Ico.plus, "New script") { Nav.sheet { ScriptEdit(null) } } }) {
    val l = remember(Nav.sheets.size, Nav.asking) { Scripts.all() }
    Hint("A name and a command. Tap to run it, hold to put its icon on the home screen. The first three are also in Arin's widget.")
    if (l.isEmpty()) Empty(Ico.bolt, "No scripts yet", "For example: update a project, start a server, make a backup.", "Make one") { Nav.sheet { ScriptEdit(null) } }
    else Panel { l.forEachIndexed { i, s -> if (i > 0) Line(16.dp); RowItem(s.name, s.cmd, icon = Ico.play, hold = { Pins.pin("script-" + s.id, s.name, "script", s.id, Pins.picture(Ico.bolt, 0xFF14524E.toInt())) }, trail = { IconBtn(Ico.edit, "Change ${s.name}", pal.muted, 19.dp) { Nav.sheet { ScriptEdit(s) } } }) { Scripts.run(s.id); if (!s.show) Nav.say("${s.name} is running") } } }
}
@Composable
private fun ScriptEdit(s: Scripts.Script?) = Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
    var n by remember { mutableStateOf(s?.name.orEmpty()) }; var c by remember { mutableStateOf(s?.cmd.orEmpty()) }; var d by remember { mutableStateOf(s?.cwd ?: Talk.now.project.ifBlank { "/root" }) }; var show by remember { mutableStateOf(s?.show ?: true) }
    Head(if (s == null) "New script" else s.name, 20f); Field(n, { n = it }, "Name"); Field(c, { c = it }, "Command, or several lines", mono = true, min = 3); Field(d, { d = it }, "Folder", mono = true); TogRow("Show it in the terminal", "Otherwise you get a notice when it is done", show) { show = it }
    Row(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(10.dp)) { if (s != null) Btn("Delete", Modifier.weight(1f), Kind.Warn) { Scripts.save(Scripts.all().filter { it.id != s.id }); Nav.closeSheet() }; Btn("Save", Modifier.weight(1.4f), on = n.isNotBlank() && c.isNotBlank()) { val x = Scripts.Script(s?.id ?: java.util.UUID.randomUUID().toString().take(8), n.trim(), c.trim(), d.trim().ifBlank { "/root" }, show); val all = Scripts.all(); Scripts.save(if (s == null) all + x else all.map { if (it.id == s.id) x else it }); Nav.closeSheet() } }
}
