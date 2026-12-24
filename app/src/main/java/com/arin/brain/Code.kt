package com.arin.brain

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Project folders in Arin's Linux. Paths are written as Linux sees them. */
object Proj {
    const val HOME = "/root/arin-projects"
    private val skip = setOf(".git", "node_modules", "build", ".gradle", "dist", ".next", "__pycache__", ".venv", "venv", "target", ".idea", ".cache", "Pods")
    fun all(): List<String> { if (!Engine.linuxReady()) return emptyList(); return listOf(HOME, "/root/projects", "/root/files").flatMap { d -> Engine.file(d).listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.sortedByDescending { it.lastModified() }.map { "$d/${it.name}" } } }
    fun files(folder: String, most: Int = 4000): List<String> { val root = Engine.file(folder); val out = ArrayList<String>(); fun walk(d: File, at: String) { for (f in d.listFiles().orEmpty().sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))) { if (out.size >= most) return; if (f.isDirectory) { if (f.name !in skip) walk(f, "$at${f.name}/") } else out += at + f.name } }; walk(root, ""); return out }
    fun kids(folder: String): List<File> = Engine.file(folder).listFiles().orEmpty().sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
    /** Ways to start this project, best one first: (name, command). "page:" opens a file as a page. */
    fun ways(folder: String): List<Pair<String, String>> {
        val d = Engine.file(folder); val out = ArrayList<Pair<String, String>>(); fun has(n: String) = File(d, n).exists()
        if (has("package.json")) { val s = runCatching { JSONObject(File(d, "package.json").readText()).optJSONObject("scripts") }.getOrNull(); val pre = if (has("node_modules")) "" else "npm install && "; s?.keys()?.asSequence()?.toList()?.sortedBy { listOf("dev", "start", "preview", "build", "test").indexOf(it).let { i -> if (i < 0) 9 else i } }?.forEach { out += "npm run $it" to "${pre}npm run $it" }; if (s == null || s.length() == 0) for (f in listOf("server.js", "index.js", "app.js")) if (has(f)) out += "node $f" to "${pre}node $f" }
        for (f in listOf("manage.py")) if (has(f)) out += "Django server" to "python3 manage.py runserver"
        for (f in listOf("main.py", "app.py", "server.py", "run.py")) if (has(f)) out += "python3 $f" to (if (has("requirements.txt")) "pip install -q --break-system-packages -r requirements.txt && " else "") + "python3 $f"
        for (f in listOf("index.html", "public/index.html", "dist/index.html", "docs/index.html")) if (has(f)) { out += "Open $f" to "page:$f"; out += "Serve it on localhost:8080" to "cd ${f.substringBeforeLast('/', ".")} && python3 -m http.server 8080"; break }
        if (has("gradlew")) out += "Build the APK" to "arin-build . || (chmod +x gradlew && ./gradlew assembleDebug)"
        if (has("Cargo.toml")) out += "cargo run" to "cargo run"; if (has("go.mod")) out += "go run ." to "go run ."; if (has("Makefile")) out += "make" to "make"
        d.listFiles().orEmpty().filter { it.isFile }.take(200).forEach { f -> when (f.extension) { "py" -> if (out.none { it.second.contains(f.name) }) out += "python3 ${f.name}" to "python3 '${f.name}'"; "sh" -> out += "bash ${f.name}" to "bash '${f.name}'"; "js", "mjs" -> if (!has("package.json") && out.size < 8) out += "node ${f.name}" to "node '${f.name}'"; "kts" -> {}; "java" -> out += "java ${f.name}" to "java '${f.name}'" } }
        return out.distinctBy { it.second }.take(14)
    }
}

/** Commands of the Run page, with their live output. */
object Runs {
    class Run(val id: String, val name: String, val cmd: String, val cwd: String) { var out by mutableStateOf(""); var code by mutableStateOf<Int?>(null); var secs by mutableStateOf(0.0); var link by mutableStateOf("") }
    val all = mutableStateListOf<Run>(); var starting by mutableStateOf(false)
    fun tests(cwd: String) = onMain { starting = true; val r = Run("tests", "The project's own tests", "tests", cwd); all.add(0, r); val t = runCatching { Engine.call("tests", json("root" to cwd), long = true).optJSONObject("tests") }.getOrNull(); if (t == null) { r.out = "This project has no tests that Arin knows how to run."; r.code = 0 } else { r.out = t.optString("cmd") + "\n\n" + t.optString("out") + "\n\n${t.optInt("ok")} of ${t.optInt("all")} pass"; r.code = if (t.optBoolean("pass")) 0 else 1 }; starting = false }
    fun start(cmd: String, cwd: String, name: String = "") = onMain {
        starting = true
        runCatching {
            BrainService.hold("run"); val id = Engine.call("job/run", json("cmd" to cmd, "cwd" to cwd, "name" to name)).optString("id"); val r = Run(id, name.ifBlank { cmd }, cmd, cwd); all.add(0, r); while (all.size > 12) all.removeAt(all.lastIndex); starting = false
            bg.launch(Dispatchers.IO) { var at = 0; while (true) { val x = runCatching { Engine.call("job/read", json("id" to id, "from" to at, "wait" to 20)) }.getOrNull() ?: break; if (x.optBoolean("gone")) break; val t = x.optString("text"); at = x.optInt("next", at); val end = !x.isNull("code"); withContext(Dispatchers.Main) { r.out = (r.out + t).takeLast(120_000); Regex("https?://(?:localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0)(?::\\d+)?[^\\s\"')]*").findAll(r.out.takeLast(4000)).lastOrNull()?.let { r.link = it.value.replace("0.0.0.0", "localhost") }; if (end && t.isEmpty()) { r.code = x.optInt("code"); r.secs = x.optDouble("secs") } }; if (end && t.isEmpty()) break }; BrainService.release("run"); if (!com.arin.ArinApp.inForeground && Prefs.alerts && r.code != null) BrainService.alert(id.hashCode(), r.name.take(40) + if (r.code == 0) " is done" else " stopped with ${r.code}", r.out.trim().lines().takeLast(5).joinToString("\n"), "run", cwd) }
        }.onFailure { starting = false; BrainService.release("run"); Nav.say(it.message ?: "It did not start") }
    }
    fun stop(r: Run) { bg.launch(Dispatchers.IO) { runCatching { Engine.call("job/stop", json("id" to r.id)) } } }
}

@Composable
fun RunPage(arg: String) {
    val p = pal; val dir = arg.ifBlank { Talk.now.folder }; var own by remember { mutableStateOf("") }; var ways by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }; val r = Runs.all.firstOrNull()
    LaunchedEffect(dir) { ways = withContext(Dispatchers.IO) { runCatching { Proj.ways(dir) }.getOrDefault(emptyList()) } }
    fun go(c: String, n: String) { if (c.startsWith("page:")) Nav.go("preview", dir + "/" + c.drop(5)) else Runs.start(c, dir, n) }
    Column(Modifier.fillMaxSize()) {
        TopBar("Run", dir.substringAfterLast('/').let { if (it == "work") "This chat's folder" else it }) { if (r != null && r.code == null) Btn("Stop", kind = Kind.Warn, height = 40.dp) { Runs.stop(r) } }
        Column(Modifier.padding(horizontal = 14.dp)) {
            Field(own, { own = it }, "Type a command", mono = true, icon = Ico.term, onDone = { if (own.isNotBlank()) { go(own, own); own = "" } }, trail = { IconBtn(Ico.play, "Run it", p.accent, 20.dp, 42.dp) { if (own.isNotBlank()) { go(own, own); own = "" } } })
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 10.dp), Arrangement.spacedBy(8.dp)) { ways.forEach { (n, c) -> Chip(n, icon = Ico.play, line = true) { go(c, n) } }; Chip("Run the tests", icon = Ico.check, line = true) { Runs.tests(dir) } }
        }
        val st = rememberScrollState(); LaunchedEffect(r?.out?.length) { st.scrollTo(st.maxValue) }
        if (r == null) Box(Modifier.weight(1f)) { Empty(Ico.play, "Nothing has run yet", "Choose a way above, or type a command.") }
        else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { if (r.code == null) Busy() else Icon24(if (r.code == 0) Ico.check else Ico.x, if (r.code == 0) p.ok else p.warn, 20.dp); T(r.name, 14.5f, weight = FontWeight.Medium, lines = 1, modifier = Modifier.weight(1f)); T(if (r.code == null) "running" else (if (r.code == 0) "done" else "stopped with ${r.code}") + if (r.secs > 0) ", ${time(r.secs)}" else "", 13f, p.muted) }
            SelectionContainer(Modifier.weight(1f).fillMaxWidth().background(p.code)) { Column(Modifier.verticalScroll(st).padding(14.dp)) { Mono(r.out.takeLast(40_000).ifBlank { "No output yet" }, Prefs.sizeCode, p.soft) } }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(10.dp), Arrangement.spacedBy(8.dp)) {
                if (r.link.isNotEmpty()) Chip("Open ${r.link.substringAfter("//").take(24)}", true, Ico.globe) { Nav.go("browser", r.link) }
                if (r.code != null && r.code != 0) Chip("Let the AI fix it", true, Ico.star) { Nav.go("chat"); if (Talk.now.folder != r.cwd) { Talk.new(r.cwd) }; Talk.send(Talk.now, "This command stopped with code ${r.code}:\n`${r.cmd}`\n\n```\n${r.out.takeLast(3500)}\n```\nFind out why and fix it.") }
                Chip("Again", icon = Ico.again) { Runs.start(r.cmd, r.cwd, r.name) }; Chip("Copy", icon = Ico.copy) { Out.copy(r.out) }; Chip("Send to chat", icon = Ico.chat) { Talk.now.draft = "```\n${r.out.takeLast(5000)}\n```\n"; Nav.go("chat") }
                Runs.all.drop(1).take(5).forEach { x -> Chip(x.name.take(20)) { Runs.all.remove(x); Runs.all.add(0, x) } }
            }
        }
        Spacer(Modifier.navigationBarsPadding().imePadding())
    }
}

// ------------------------------------------------------------------------------------------------ the editor

object Editor {
    class Tab(val path: String) { val name get() = path.substringAfterLast('/'); var dirty by mutableStateOf(false); var seen = 0L; var note by mutableStateOf(""); var before = "" }
    val tabs = mutableStateListOf<Tab>(); var now by mutableStateOf<Tab?>(null); var root by mutableStateOf(""); var view: KeysView? = null; var ready by mutableStateOf(false)
    var line by mutableIntStateOf(1); var col by mutableIntStateOf(1); var picked by mutableIntStateOf(0); var canUndo by mutableStateOf(false); var canRedo by mutableStateOf(false); private var saving: Job? = null; var wrap by mutableStateOf(Prefs.raw("wrap") == "1"); var goLine = 0

    @SuppressLint("SetJavaScriptEnabled")
    fun view(c: Context, look: String): KeysView = view ?: KeysView(c, true).also { v ->
        view = v; v.settings.javaScriptEnabled = true; v.setBackgroundColor(0); v.webViewClient = WebViewClient()
        v.addJavascriptInterface(object {
            @JavascriptInterface fun ready() { onMain { js("Ed.look($look,${Prefs.sizeCode.toInt()},'Jet, monospace',$wrap)"); ready = true; now?.let { show(it) } } }
            @JavascriptInterface fun changed(id: String, u: Boolean, r: Boolean) { onMain { canUndo = u; canRedo = r; tabs.firstOrNull { it.path == id }?.let { it.dirty = true; later(it) } } }
            @JavascriptInterface fun cursor(l: Int, c: Int, n: Int) { onMain { line = l; col = c; picked = n } }
        }, "Arin")
        v.loadUrl("file:///android_asset/brain/web/editor.html")
    }
    fun js(s: String) { view?.evaluateJavascript(s, null) }
    fun open(path: String, at: Int = 0) { val t = tabs.firstOrNull { it.path == path } ?: Tab(path).also { tabs += it }; goLine = at; now = t; if (ready) show(t) }
    private fun show(t: Tab) = onMain {
        val f = Engine.file(t.path); val at = goLine; goLine = 0
        val s = withContext(Dispatchers.IO) { runCatching { if (f.length() > 6_000_000) null else if (f.exists() && !Out.looksText(f)) null else if (f.exists()) f.readText() else "" }.getOrNull() }
        if (s == null) { close(t); Nav.go("open", f.path); return@onMain }
        if (t.seen == 0L) { t.seen = f.lastModified(); t.before = s }
        if (now === t) js("Ed.open(${q(t.path)},${q(t.name)},${q(s)},$at,false)")
    }
    private fun later(t: Tab) { saving?.cancel(); saving = bg.launch(Dispatchers.Main) { delay(900); save(t) } }
    suspend fun save(t: Tab) { val s = view?.ask("Ed.get(${q(t.path)})") ?: return; withContext(Dispatchers.IO) { runCatching { val f = Engine.file(t.path); f.parentFile?.mkdirs(); f.writeText(s); t.seen = f.lastModified() } }.onSuccess { t.dirty = false }.onFailure { Nav.say("${t.name} could not be saved") } }
    fun close(t: Tab) { onMain { if (t.dirty) save(t); js("Ed.close(${q(t.path)})"); val i = tabs.indexOf(t); tabs.remove(t); if (now === t) { now = tabs.getOrNull(minOf(i, tabs.lastIndex)); now?.let { show(it) } } } }
    /** Looks whether the AI, the terminal or another app changed an open file. */
    suspend fun watch() { while (true) { delay(1500); for (t in tabs.toList()) { val f = Engine.file(t.path); val m = withContext(Dispatchers.IO) { f.lastModified() }; if (t.seen != 0L && m > t.seen && !t.dirty) { val s = withContext(Dispatchers.IO) { runCatching { f.readText() }.getOrNull() } ?: continue; t.seen = m; val old = view?.ask("Ed.get(${q(t.path)})") ?: continue; if (old != s) { t.before = old; js("Ed.put(${q(t.path)},${q(s)})"); val who = Talk.working.firstOrNull()?.last?.lanes?.lastOrNull { it.state == "working" }?.who; t.note = (who ?: "Something else") + " just changed this file" } } } } }
}

@Composable
fun CodePage(arg: String) {
    val p = pal; val look = remember(p.name) { webLook(p).toString() }; val t = Editor.now; var tree by remember { mutableStateOf(false) }; var find by remember { mutableStateOf(false) }
    LaunchedEffect(arg) {
        if (!Engine.linuxReady()) return@LaunchedEffect
        val a = arg.substringBefore('#'); val line = arg.substringAfter('#', "").toIntOrNull() ?: 0
        if (a.isNotBlank()) { val f = Engine.file(a); if (f.isDirectory) { Editor.root = a; tree = Editor.tabs.none { it.path.startsWith("$a/") } } else { if (Editor.root.isBlank() || !a.startsWith(Editor.root + "/")) Editor.root = a.substringBeforeLast('/'); Editor.open(a, line) } } else if (Editor.root.isBlank()) { Editor.root = if (Talk.now.project.isNotBlank() || Talk.now.msgs.isNotEmpty()) Talk.now.folder else Proj.all().firstOrNull() ?: Talk.now.folder; tree = true }
        withContext(Dispatchers.IO) { Engine.file(Editor.root).mkdirs() }
    }
    LaunchedEffect(look, Prefs.sizeCode, Editor.wrap) { if (Editor.ready) Editor.js("Ed.look($look,${Prefs.sizeCode.toInt()},'Jet, monospace',${Editor.wrap})") }
    LaunchedEffect(Unit) { Editor.watch() }
    Column(Modifier.fillMaxSize().background(p.code)) {
        Row(Modifier.fillMaxWidth().background(p.bg).statusBarsPadding().heightIn(min = 58.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(Ico.tree, "Files of the project") { tree = !tree }
            Column(Modifier.weight(1f).tap("Change the project") { Nav.sheet { RootSheet() } }) { T(Editor.root.substringAfterLast('/').let { if (it == "work") "This chat" else it.ifBlank { "Code" } }, 17f, weight = FontWeight.Medium, lines = 1) }
            IconBtn(Ico.undo, "Undo", if (Editor.canUndo) p.text else p.line2) { Editor.js("Ed.go('undo')") }
            IconBtn(Ico.search, "Find in this file", if (find) p.accent else p.text) { find = !find }
            Btn("Run", kind = Kind.Fill, icon = Ico.play, height = 42.dp) { Nav.go("run", Editor.root) }
            IconBtn(Ico.dots, "Editor menu") { Nav.sheet { CodeMenu() } }
        }
        Row(Modifier.fillMaxWidth().background(p.bg).horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp)) { Editor.tabs.forEach { x -> val on = x === t; Column(Modifier.width(IntrinsicSize.Max).tap(role = androidx.compose.ui.semantics.Role.Tab, hold = { Editor.close(x) }) { Editor.open(x.path) }) { Row(Modifier.heightIn(min = 42.dp).padding(horizontal = 12.dp), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) { Mono(x.name, 13f, if (on) p.text else p.muted, lines = 1); if (x.dirty) Box(Modifier.size(6.dp).clip(CircleShape).background(p.amber)); if (on) Icon24(Ico.x, p.muted, 14.dp, modifier = Modifier.tap("Close ${x.name}") { Editor.close(x) }) }; Box(Modifier.fillMaxWidth().height(3.dp).background(if (on) p.blue else Color.Transparent)) } } }
        t?.note?.takeIf { it.isNotEmpty() }?.let { n -> Row(Modifier.fillMaxWidth().background(p.card).padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) { T(n, 13.5f, modifier = Modifier.weight(1f).padding(vertical = 13.dp)); T("See changes", 13.5f, tint("second"), FontWeight.Medium, modifier = Modifier.tap { Diffs.open(t.name, t.before, Engine.file(t.path)) }.padding(10.dp)); T("Undo", 13.5f, tint("second"), FontWeight.Medium, modifier = Modifier.tap { Editor.js("Ed.put(${q(t.path)},${q(t.before)})"); t.note = ""; onMain { withContext(Dispatchers.IO) { Engine.file(t.path).writeText(t.before) }; t.seen = Engine.file(t.path).lastModified() } }.padding(10.dp)); IconBtn(Ico.x, "Hide this", p.muted, 16.dp, 40.dp) { t.note = "" } } }
        if (find) FindBar { find = false }
        Row(Modifier.weight(1f).fillMaxWidth()) {
            if (!Engine.linuxReady()) Empty(Ico.code, "Arin's Linux is not installed yet", "Projects live in it.", "Install it") { Nav.go("harnesses") }
            else Box(Modifier.fillMaxSize()) {
                AndroidView({ c -> Editor.view(c, look).also { (it.parent as? android.view.ViewGroup)?.removeView(it) } }, Modifier.fillMaxSize())
                if (t == null && !tree) Box(Modifier.fillMaxSize().background(p.code)) { Empty(Ico.code, "No file is open", "Open one from the project.", "Show the files") { tree = true } }
                if (tree) Row(Modifier.fillMaxSize()) { Tree(Modifier.fillMaxHeight().fillMaxWidth(.78f)) { tree = false }; Box(Modifier.weight(1f).fillMaxHeight().background(Color.Black.copy(alpha = .45f)).tap("Hide the files") { tree = false }) }
            }
        }
        if (WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0 || t != null) Row(Modifier.fillMaxWidth().background(p.bg).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp), Arrangement.spacedBy(6.dp)) {
            listOf("Tab", "{", "}", "(", ")", "<", ">", "=", ";", "\"", "'", "/", "[", "]", ":", "!", "&", "|", "←", "→", "↑", "↓", "Home", "End").forEach { k -> Box(Modifier.widthIn(min = 40.dp).height(42.dp).clip(RoundedCornerShape(11.dp)).background(p.panel2).tap(when (k) { "←" -> "Left"; "→" -> "Right"; "↑" -> "Up"; "↓" -> "Down"; else -> k }) { when (k) { "Tab" -> Editor.js(if (Editor.picked > 0) "Ed.go('more')" else "Ed.type('\\t')"); "←" -> Editor.js("Ed.move('left')"); "→" -> Editor.js("Ed.move('right')"); "↑" -> Editor.js("Ed.move('up')"); "↓" -> Editor.js("Ed.move('down')"); "Home" -> Editor.js("Ed.move('home')"); "End" -> Editor.js("Ed.move('end')"); "{" -> Editor.js("Ed.type('{}',1)"); "(" -> Editor.js("Ed.type('()',1)"); "[" -> Editor.js("Ed.type('[]',1)"); else -> Editor.js("Ed.type(${q(k)})") } }.padding(horizontal = 10.dp), Alignment.Center) { Mono(k, 13.5f) } }
        }
        BottomBar()
    }
}

@Composable
private fun Tree(modifier: Modifier, close: () -> Unit) {
    val p = pal; var open by remember(Editor.root) { mutableStateOf(setOf<String>()) }; var tick by remember { mutableIntStateOf(0) }; var rows by remember { mutableStateOf<List<Triple<String, Int, Boolean>>>(emptyList()) }
    LaunchedEffect(Editor.root, open, tick, Nav.asking) { rows = withContext(Dispatchers.IO) { val out = ArrayList<Triple<String, Int, Boolean>>(); fun add(d: String, n: Int) { if (n > 12 || out.size > 3000) return; Proj.kids(d).forEach { f -> val x = "$d/${f.name}"; out += Triple(x, n, f.isDirectory); if (f.isDirectory && x in open) add(x, n + 1) } }; if (Editor.root.isNotBlank()) add(Editor.root, 0); out } }
    Column(modifier.background(p.panel)) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) { T(Editor.root.substringAfterLast('/'), 14f, p.muted, lines = 1, modifier = Modifier.weight(1f)); IconBtn(Ico.search, "Find in all files", size = 20.dp, box = 44.dp) { Nav.go("find", Editor.root) }; IconBtn(Ico.plus, "New file or folder", size = 20.dp, box = 44.dp) { Nav.prompt("New file", hint = "src/app.js, or a folder ending with /") { n -> if (n.isNotBlank()) onMain { withContext(Dispatchers.IO) { val f = Engine.file(Editor.root + "/" + n.trim('/')); if (n.endsWith("/")) f.mkdirs() else { f.parentFile?.mkdirs(); f.createNewFile() } }; tick++; if (!n.endsWith("/")) { Editor.open(Editor.root + "/" + n); close() } } } } }
        LazyColumn(Modifier.weight(1f)) { items(rows, key = { it.first }) { (x, n, d) -> Row(Modifier.fillMaxWidth().tap(hold = { Nav.sheet { FileMenu(Engine.file(x)) { tick++ } } }) { if (d) open = if (x in open) open - x else open + x else { Editor.open(x); close() } }.heightIn(min = 42.dp).padding(start = (14 + n * 14).dp, end = 8.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) { Icon24(if (d) if (x in open) Ico.down else Ico.next else Ico.file, if (d) p.accent else p.muted, 16.dp); T(x.substringAfterLast('/'), 14f, if (Editor.now?.path == x) p.accent else p.text, lines = 1) } } }
    }
}

@Composable
private fun RootSheet() = Column(Modifier.padding(8.dp).verticalScroll(rememberScrollState())) {
    var all by remember { mutableStateOf<List<String>>(emptyList()) }; LaunchedEffect(Unit) { all = withContext(Dispatchers.IO) { Proj.all() } }
    fun set(s: String) { Nav.closeSheet(); Editor.root = s; Nav.go("code", s) }
    RowItem("This chat's folder", Talk.now.title, icon = Ico.chat) { set(Talk.now.folder) }; all.forEach { RowItem(it.substringAfterLast('/'), it, icon = Ico.folder) { set(it) } }
    RowItem("New project", icon = Ico.plus, arrow = true) { Nav.go("new-project") }; RowItem("Get one from GitHub or GitLab", icon = Ico.git, arrow = true) { Nav.go("clone") }; RowItem("Another folder", icon = Ico.term) { Nav.closeSheet(); Nav.prompt("Folder in Linux", "/root/") { if (it.startsWith("/")) set(it.trimEnd('/')) } }
}

@Composable
private fun CodeMenu() = Column(Modifier.padding(8.dp).verticalScroll(rememberScrollState())) {
    val t = Editor.now
    fun ed(s: String) { Nav.closeSheet(); Editor.js(s) }
    RowItem("Ask the AI about this file", icon = Ico.chat) { Nav.closeSheet(); onMain { val s = Editor.view?.ask("Ed.picked()").orEmpty(); if (Talk.now.folder != Editor.root) Talk.new(if (Editor.root.contains("/brain/chats/")) "" else Editor.root); Talk.now.draft = "In @${t?.path?.removePrefix(Editor.root + "/")} " + if (s.isBlank()) "" else "line ${Editor.line}:\n```\n${s.take(3000)}\n```\n"; Nav.go("chat") } }
    RowItem("Redo", icon = Ico.again) { ed("Ed.go('redo')") }; RowItem("Go to a line", "Now at ${Editor.line}, letter ${Editor.col}", icon = Ico.flag) { Nav.closeSheet(); Nav.prompt("Go to line", type()) { it.toIntOrNull()?.let { n -> Editor.js("Ed.line($n)") } } }
    RowItem("Find and replace in all files", icon = Ico.search, arrow = true) { Nav.go("find", Editor.root) }; RowItem("Make it a comment, or not", icon = Ico.code) { ed("Ed.go('comment')") }; RowItem("Choose everything", icon = Ico.square) { ed("Ed.go('all')") }
    RowItem("Move the line up", icon = Ico.up) { ed("Ed.go('up')") }; RowItem("Double the line", icon = Ico.copy) { ed("Ed.go('twice')") }; RowItem("Delete the line", icon = Ico.bin) { ed("Ed.go('del')") }
    TogRow("Wrap long lines", null, Editor.wrap) { Editor.wrap = it; Prefs.raw("wrap", if (it) "1" else "0") }
    if (t != null) { if (t.name.endsWith(".html")) RowItem("See the page", icon = Ico.eye) { Nav.go("preview", t.path) }; if (t.name.endsWith(".md")) RowItem("Read it with its layout", icon = Ico.eye) { Nav.go("open", Engine.file(t.path).path) }; RowItem("Share the file", icon = Ico.share) { Nav.closeSheet(); Out.share(listOf(Engine.file(t.path))) } }
    RowItem("Git", icon = Ico.git, arrow = true) { Nav.go("git", Editor.root) }; RowItem("Terminal here", icon = Ico.term, arrow = true) { Terms.wanted = "" to Editor.root; Nav.go("term") }
    RowItem("Share the project as a zip", icon = Ico.box) { Nav.closeSheet(); Zips.share(Editor.root) }; RowItem("Text size and font", icon = Ico.edit, arrow = true) { Nav.go("fonts") }
}
private fun type() = Editor.line.toString()

@Composable
private fun FindBar(close: () -> Unit) {
    val p = pal; var a by remember { mutableStateOf("") }; var b by remember { mutableStateOf("") }; var rx by remember { mutableStateOf(false) }; var cs by remember { mutableStateOf(false) }; var n by remember { mutableIntStateOf(-1) }; var more by remember { mutableStateOf(false) }
    LaunchedEffect(a, b, rx, cs) { n = Editor.view?.ask("Ed.find(${q(a)},$rx,$cs,false,${q(b)})")?.toIntOrNull() ?: 0 }
    DisposableEffect(Unit) { onDispose { Editor.js("Ed.find('',false,false,false,'')") } }
    Column(Modifier.fillMaxWidth().background(p.panel).padding(8.dp), Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) { Field(a, { a = it }, "Find", Modifier.weight(1f), mono = true, onDone = { Editor.js("Ed.step(false)") }, trail = { T(if (a.isBlank()) "" else "$n", 13f, p.muted) }); IconBtn(Ico.up, "The one before", box = 42.dp, size = 20.dp) { Editor.js("Ed.step(true)") }; IconBtn(Ico.down, "The next one", box = 42.dp, size = 20.dp) { Editor.js("Ed.step(false)") }; IconBtn(Ico.x, "Close", box = 42.dp, size = 20.dp, onClick = close) }
        if (more) Row(verticalAlignment = Alignment.CenterVertically) { Field(b, { b = it }, "Put in its place", Modifier.weight(1f), mono = true); T("One", 14f, p.accent, FontWeight.Medium, modifier = Modifier.tap { Editor.js("Ed.swap(false)") }.padding(12.dp)); T("All", 14f, p.accent, FontWeight.Medium, modifier = Modifier.tap { Editor.js("Ed.swap(true)") }.padding(12.dp)) }
        Row(Modifier, Arrangement.spacedBy(8.dp)) { Chip("Replace", more, line = true) { more = !more }; Chip("Aa", cs, line = true) { cs = !cs }; Chip(".*", rx, line = true) { rx = !rx }; Chip("In all files") { Nav.go("find", Editor.root) } }
    }
}

@Composable
fun FindPage(root: String) {
    val p = pal; var a by remember { mutableStateOf("") }; var b by remember { mutableStateOf("") }; var rx by remember { mutableStateOf(false) }; var cs by remember { mutableStateOf(false) }; var wd by remember { mutableStateOf(false) }; var hits by remember { mutableStateOf<List<JSONObject>>(emptyList()) }; var says by remember { mutableStateOf("") }; var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(a, rx, cs, wd, tick) { if (a.length < 2) { hits = emptyList(); says = ""; return@LaunchedEffect }; delay(350); runCatching { Engine.call("find", json("root" to root, "text" to a, "regex" to rx, "case" to cs, "word" to wd)) }.onSuccess { hits = it.optJSONArray("hits").objects(); says = if (hits.isEmpty()) "Nothing found" else "${hits.size}${if (it.optBoolean("more")) " or more" else ""} places in ${it.optInt("files")} files" }.onFailure { hits = emptyList(); says = it.message.orEmpty() } }
    Column(Modifier.fillMaxSize()) {
        TopBar("Find in all files", root.substringAfterLast('/'))
        Column(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(8.dp)) { Field(a, { a = it }, "Find", mono = true, icon = Ico.search); Field(b, { b = it }, "Put in its place", mono = true, trail = { if (hits.isNotEmpty()) T("Replace all", 14f, p.accent, FontWeight.Medium, modifier = Modifier.tap { val f = hits.map { it.optString("file") }.distinct(); Nav.confirm("Replace in ${f.size} files?", f.take(12).joinToString("\n") + if (f.size > 12) "\n…" else "", "Replace") { onMain { runCatching { Engine.call("replace", json("root" to root, "text" to a, "new" to b, "regex" to rx, "case" to cs, "word" to wd, "only" to jarr(f))) }.onSuccess { r -> var n = 0; r.optJSONObject("done")?.let { d -> d.keys().forEach { k -> n += d.optInt(k) } }; Nav.say("$n places changed"); tick++ }.onFailure { Nav.say(it.message ?: "It didn't work") } } } }.padding(8.dp)) }); Row(Modifier, Arrangement.spacedBy(8.dp)) { Chip("Aa", cs, line = true) { cs = !cs }; Chip("Whole word", wd, line = true) { wd = !wd }; Chip(".*", rx, line = true) { rx = !rx } }; if (says.isNotEmpty()) Hint(says) }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 8.dp)) { hits.groupBy { it.optString("file") }.forEach { (f, l) -> item(f) { Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) { Mono(f, 13f, p.accent, Modifier.weight(1f), lines = 1); T("${l.size}", 13f, p.muted) } }; items(l) { h -> val s = h.optString("text"); val at = h.optInt("at"); val n = h.optInt("len"); Row(Modifier.fillMaxWidth().tap { Nav.go("code", root + "/" + f + "#" + h.optInt("line")) }.padding(horizontal = 8.dp, vertical = 6.dp), Arrangement.spacedBy(10.dp)) { Mono("${h.optInt("line")}", 12.5f, p.muted, Modifier.widthIn(min = 34.dp)); T(buildAnnotatedString { append(s.take(at).trimStart()); withStyle(SpanStyle(background = p.fill2, color = p.text)) { append(s.drop(at).take(n)) }; append(s.drop(at + n)) }, 12.5f, p.soft, Fonts.of(Prefs.fontCode), lines = 2) } } } }
        Spacer(Modifier.navigationBarsPadding().imePadding())
    }
}

// ------------------------------------------------------------------------------------------------ changes

object Diffs {
    var title by mutableStateOf(""); var text by mutableStateOf<String?>(null)
    /** Two texts, compared by git, without a repository. */
    fun open(name: String, before: String, now: File) { title = name; text = null; Nav.go("diff", ""); onMain { text = runCatching { withContext(Dispatchers.IO) { Engine.file("/tmp/arin-before").writeText(before) }; val path = "/" + now.path.removePrefix(Engine.root().path).trimStart('/'); Engine.sh("git --no-pager diff --no-index --no-color /tmp/arin-before ${qs(path)}").second }.getOrElse { it.message.orEmpty() } } }
}
fun qs(s: String) = "'" + s.replace("'", "'\\''") + "'"

@Composable
fun DiffPage(arg: String) {
    val p = pal; var text by remember(arg) { mutableStateOf<String?>(null) }; val w = arg.split('|'); val c = Talk.find(w[0])
    LaunchedEffect(arg) { if (w.size >= 3 && c != null) text = runCatching { Engine.call("diff", json("chat" to c.id, "project" to c.project.ifBlank { null }, "hand" to if (w[1] == "hand") w[2] else null, "from" to if (w[1] == "points") w[2] else null, "to" to if (w[1] == "points") w.getOrNull(3)?.ifBlank { null } else null)).optString("diff") }.getOrElse { it.message ?: "" } }
    val s = if (arg.isEmpty()) Diffs.text else text
    Column(Modifier.fillMaxSize()) {
        TopBar("Changes", if (arg.isEmpty()) Diffs.title else if (w.getOrNull(1) == "hand") Hands.name(w[2]) else c?.title) { if (s != null) IconBtn(Ico.copy, "Copy") { Out.copy(s) } }
        if (s == null) Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) { Busy(28.dp) } else if (s.isBlank()) Empty(Ico.check, "No changes", "Both are the same.") else {
            val parts = remember(s) { s.split(Regex("(?m)^(?=diff --git )")).filter { it.isNotBlank() } }
            LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { items(parts) { d -> val name = Regex("(?m)^\\+\\+\\+ (?:b/)?(.+)$").find(d)?.groupValues?.get(1)?.takeIf { it != "/dev/null" } ?: Regex("(?m)^--- (?:a/)?(.+)$").find(d)?.groupValues?.get(1) ?: "file"; val body = d.substringAfter("\n@@", "").let { if (it.isEmpty()) d else "@@$it" }; var open by remember { mutableStateOf(parts.size < 9) }
                Panel { Row(Modifier.fillMaxWidth().tap { open = !open }.padding(14.dp), Arrangement.spacedBy(10.dp)) { Mono(name, 13f, lines = 2, modifier = Modifier.weight(1f)); T("+" + body.lineSequence().count { it.startsWith("+") }, 13f, p.ok); T("−" + body.lineSequence().count { it.startsWith("-") }, 13f, p.warn) }; if (open) Box(Modifier.fillMaxWidth().background(p.code).horizontalScroll(rememberScrollState()).padding(12.dp)) { SelectionContainer { T(remember(body, p) { Hue.diff(body.take(30_000), p) }, 12.5f, font = Fonts.of(Prefs.fontCode)) } } } } }
        }
        Spacer(Modifier.navigationBarsPadding())
    }
}

@Composable
fun PointsPage(id: String) = Page("Undo points", Talk.find(id)?.title) {
    val c = Talk.find(id); val p = pal; var l by remember { mutableStateOf<List<JSONObject>?>(null) }; var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(tick) { l = if (c == null) emptyList() else runCatching { Engine.call("points", json("chat" to c.id, "project" to c.project.ifBlank { null })).optJSONArray("points").objects() }.getOrDefault(emptyList()) }
    Hint("Arin keeps the project's state before and after every message, hidden from your own Git. Tap a moment to go back to it.")
    val x = l
    if (x == null) Busy(26.dp) else if (x.isEmpty()) Empty(Ico.undo, "No points yet", "They appear when a harness works in this chat.") else Panel { x.forEachIndexed { i, j -> if (i > 0) Line(16.dp); val n = j.optString("name"); RowItem(n.removePrefix("after: "), clock(j.optLong("time") * 1000) + if (n.startsWith("after: ")) ", after the work" else if (n.startsWith("before ")) ", a harness began" else ", before the work", icon = Ico.undo, tint = if (i == 0) p.accent else p.muted, trail = { T("See", 13.5f, p.accent, modifier = Modifier.tap { Nav.go("diff", "$id|points|${j.optString("id")}|") }.padding(8.dp)) }) { Nav.confirm("Go back to this moment?", "The files become as they were then. You can come back the same way.", "Go back") { onMain { runCatching { Engine.call("undo", json("chat" to id, "project" to c!!.project.ifBlank { null }, "to" to j.optString("id"))) }.onSuccess { Nav.say("The files are as they were then"); tick++ }.onFailure { Nav.say(it.message ?: "It didn't work") } } } } } }
}

/** Everything one harness did for one job. */
@Composable
fun LanePage(arg: String) {
    val p = pal; val m = Talk.chats.firstNotNullOfOrNull { c -> c.msgs.firstOrNull { it.id == arg.substringBefore('/') } }; val l = m?.lanes?.firstOrNull { it.n == arg.substringAfter('/').toIntOrNull() }
    Column(Modifier.fillMaxSize()) {
        TopBar(l?.who?.ifBlank { Hands.name(l.hand) } ?: "Steps", l?.model?.ifBlank { if (l.login) "on its login" else null })
        if (l == null) Empty(Ico.info, "Not here any more", "The chat was deleted.") else LazyColumn(Modifier.weight(1f).padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Panel(pad = 14.dp) { T("Its job", 13f, p.accent, FontWeight.Medium); T(l.job, 14.5f) } }
            if (l.thought.isNotBlank()) item { Panel(pad = 14.dp) { T("What it thought", 13f, p.muted, FontWeight.Medium); T(l.thought, 13.5f, p.muted) } }
            items(l.steps.toList()) { StepRow(it, true) }
            item { if (l.said.isNotBlank()) { Spacer(Modifier.height(6.dp)); Rich(l.said) } }
            item { Hint(listOf(l.note, if (l.secs > 0) time(l.secs) else "", if (l.tests.isNotEmpty()) "${l.tests} tests pass" else "").filter { it.isNotBlank() }.joinToString(", ")); Spacer(Modifier.height(30.dp)) }
        }
        Spacer(Modifier.navigationBarsPadding())
    }
}

/** A page may read the files that lie beside it. */
@Suppress("DEPRECATION")
private fun near(v: WebView) { v.settings.allowFileAccessFromFileURLs = true }

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PreviewPage(path: String) {
    var tick by remember { mutableIntStateOf(0) }; val f = Engine.file(path); val folder = path.substringBeforeLast('/')
    LaunchedEffect(path) { var m = 0L; while (true) { val n = withContext(Dispatchers.IO) { f.parentFile?.walkTopDown()?.maxDepth(2)?.take(300)?.maxOfOrNull { it.lastModified() } ?: 0L }; if (m != 0L && n > m) tick++; m = n; delay(1500) } }
    Column(Modifier.fillMaxSize()) {
        TopBar(path.substringAfterLast('/'), "Loads again when a file changes") { IconBtn(Ico.again, "Load again") { tick++ }; IconBtn(Ico.code, "Edit it") { Nav.go("code", path) }; IconBtn(Ico.share, "Share") { Out.share(listOf(f)) } }
        val log = remember { mutableStateListOf<String>() }
        key(tick) { AndroidView({ c -> WebView(c).apply { fill(); settings.javaScriptEnabled = true; settings.domStorageEnabled = true; settings.allowFileAccess = true; near(this); webViewClient = WebViewClient(); webChromeClient = object : android.webkit.WebChromeClient() { override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean { if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR && log.size < 20) log += m.message() + ", line " + m.lineNumber(); return true } }; loadUrl(android.net.Uri.fromFile(f).toString()) } }, Modifier.weight(1f).fillMaxWidth().background(Color.White), onRelease = { it.destroy() }) }
        if (log.isNotEmpty()) Row(Modifier.fillMaxWidth().background(mix(pal.bg, pal.warn, .15f)).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) { T(log.last(), 13f, lines = 2, modifier = Modifier.weight(1f)); T("Fix it", 14f, pal.accent, FontWeight.Medium, modifier = Modifier.tap { val c = if (Talk.now.folder == folder || path.startsWith(Talk.now.folder)) Talk.now else Talk.new(folder); Nav.go("chat"); Talk.send(c, "The page ${path.substringAfterLast('/')} shows these errors:\n" + log.joinToString("\n") + "\nFix them.") }.padding(14.dp)) }
        Spacer(Modifier.navigationBarsPadding())
    }
}

object Zips { fun share(folder: String) = onMain { Nav.say("Packing"); val n = folder.substringAfterLast('/').let { if (it == "work") "project" else it }; val out = File(File(Prefs.app.cacheDir, "exports").apply { mkdirs() }, "$n.zip"); withContext(Dispatchers.IO) { runCatching { make(listOf(Engine.file(folder)), out) } }.onSuccess { Out.share(listOf(out)) }.onFailure { Nav.say("It could not be packed") } }
    private val skip = setOf("node_modules", ".gradle", "build", "__pycache__", ".venv")
    fun make(from: List<File>, out: File) { java.util.zip.ZipOutputStream(out.outputStream().buffered()).use { z -> from.forEach { top -> val base = top.parentFile!!; top.walkTopDown().onEnter { it == top || it.name !in skip }.filter { it.isFile }.forEach { f -> z.putNextEntry(java.util.zip.ZipEntry(f.relativeTo(base).path)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() } } } }
    fun open(zip: File, to: File) { to.mkdirs(); java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { z -> while (true) { val e = z.nextEntry ?: break; val f = File(to, e.name); if (!f.canonicalPath.startsWith(to.canonicalPath + File.separator)) continue; if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { z.copyTo(it) } } } } }
}
