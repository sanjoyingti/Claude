package com.arin.brain

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arin.data.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Git, GitHub and GitLab. The token goes to git for one command only; it is never written into a project. */
object Git {
    private val s get() = Settings(Prefs.app)
    var hub: String get() = s.secret("GITHUB"); set(v) { s.setSecret("GITHUB", v.trim()) }
    var lab: String get() = s.secret("GITLAB"); set(v) { s.setSecret("GITLAB", v.trim()) }
    var labUrl: String get() = Prefs.raw("gitlab_url").ifBlank { "https://gitlab.com" }; set(v) { Prefs.raw("gitlab_url", v.trim().trimEnd('/')) }

    /** Extra words for git so it may read and write private repositories. */
    private fun auth(): String {
        fun h(host: String, user: String, t: String) = if (t.isBlank()) "" else " -c http.$host/.extraHeader='Authorization: Basic ${android.util.Base64.encodeToString("$user:$t".toByteArray(), android.util.Base64.NO_WRAP)}'"
        return h("https://github.com", "x-access-token", hub) + h(labUrl, "oauth2", lab)
    }
    suspend fun run(dir: String, cmd: String, net: Boolean = false, timeout: Int = 120): Pair<Int, String> = Engine.sh("GIT_TERMINAL_PROMPT=0 git -c safe.directory='*' -c core.pager=cat -c core.quotepath=false -c color.ui=false${if (net) auth() else ""} $cmd", dir, timeout)
    suspend fun must(dir: String, cmd: String, net: Boolean = false, timeout: Int = 120): String { val (c, o) = run(dir, cmd, net, timeout); if (c != 0) throw BrainError(if ("could not read Username" in o || "Authentication failed" in o) "This address needs your GitHub or GitLab token. Add it under GitHub and GitLab, then try again." else o.trim().takeLast(500).ifBlank { "git stopped with $c" }); return o }

    private fun http(u: String, how: String = "GET", body: JSONObject? = null, vararg head: Pair<String, String>): String {
        val c = java.net.URL(u).openConnection() as java.net.HttpURLConnection; c.requestMethod = how; c.connectTimeout = 20000; c.readTimeout = 40000; c.setRequestProperty("User-Agent", "Arin"); head.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toString().toByteArray()) } }
        val t = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        if (c.responseCode >= 400) throw BrainError(runCatching { JSONObject(t).let { it.optString("message").ifBlank { it.optString("error") } } }.getOrNull()?.ifBlank { null } ?: "The server answered ${c.responseCode}")
        return t
    }
    /** (name, address, about) of the owner's repositories. */
    suspend fun mine(): List<Triple<String, String, String>> = withContext(Dispatchers.IO) {
        val out = ArrayList<Triple<String, String, String>>()
        if (hub.isNotBlank()) out += JSONArray(http("https://api.github.com/user/repos?per_page=100&sort=pushed", head = arrayOf("Authorization" to "Bearer $hub"))).objects().map { Triple(it.optString("full_name"), it.optString("clone_url"), (if (it.optBoolean("private")) "private, " else "") + "GitHub") }
        if (lab.isNotBlank()) out += JSONArray(http("$labUrl/api/v4/projects?membership=true&per_page=100&order_by=last_activity_at", head = arrayOf("PRIVATE-TOKEN" to lab))).objects().map { Triple(it.optString("path_with_namespace"), it.optString("http_url_to_repo"), it.optString("visibility") + ", GitLab") }
        out
    }
    suspend fun create(name: String, private: Boolean, gitlab: Boolean): String = withContext(Dispatchers.IO) {
        if (gitlab) JSONObject(http("$labUrl/api/v4/projects", "POST", json("name" to name, "visibility" to if (private) "private" else "public"), "PRIVATE-TOKEN" to lab)).optString("http_url_to_repo")
        else JSONObject(http("https://api.github.com/user/repos", "POST", json("name" to name, "private" to private), "Authorization" to "Bearer $hub")).optString("clone_url")
    }
}

@Composable
fun GitPage(arg: String) {
    val dir = arg.ifBlank { Talk.now.folder }; val p = pal; var tick by remember { mutableIntStateOf(0) }; var repo by remember { mutableStateOf<Boolean?>(null) }; var branch by remember { mutableStateOf("") }; var rows by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }; var log by remember { mutableStateOf<List<List<String>>>(emptyList()) }; var remote by remember { mutableStateOf("") }; var ahead by remember { mutableStateOf("") }; var msg by remember { mutableStateOf("") }; var busy by remember { mutableStateOf("") }; var off by remember { mutableStateOf(setOf<String>()) }
    LaunchedEffect(dir, tick) {
        runCatching {
            val ok = Git.run(dir, "rev-parse --show-toplevel").let { it.first == 0 && it.second.trim().endsWith(dir.trimEnd('/').substringAfterLast('/')) }; repo = ok
            if (ok) { val s = Git.run(dir, "status --porcelain=v1 -b -uall").second.lines().filter { it.isNotBlank() }; val h = s.firstOrNull().orEmpty().removePrefix("## "); branch = h.substringBefore("...").removePrefix("No commits yet on "); ahead = Regex("\\[(.+)]").find(h)?.groupValues?.get(1).orEmpty(); rows = s.drop(1).map { it.take(2).trim() to it.drop(3).trim('"') }; log = Git.run(dir, "log -30 --format=%h%x09%an%x09%ct%x09%s").let { if (it.first == 0) it.second.lines().map { r -> r.split('\t', limit = 4) }.filter { r -> r.size == 4 } else emptyList() }; remote = Git.run(dir, "remote get-url origin").let { if (it.first == 0) it.second.trim() else "" } }
        }.onFailure { repo = false; Nav.say(it.message ?: "Git didn't answer") }
    }
    fun go(what: String, f: suspend () -> String?) = onMain { busy = what; runCatching { f() }.onSuccess { if (!it.isNullOrBlank()) Nav.say(it) }.onFailure { e -> Nav.confirm("$what didn't work", e.message.orEmpty(), "Let the AI fix it", "Close") { Nav.go("chat"); if (Talk.now.folder != dir) Talk.new(dir); Talk.send(Talk.now, "Git says this in the project when I try: $what\n```\n${e.message}\n```\nFix it, then tell me what you did.") } }; busy = ""; tick++ }
    Page("Git", dir.substringAfterLast('/'), actions = { IconBtn(Ico.again, "Look again") { tick++ }; if (repo == true) IconBtn(Ico.dots, "Git menu") { Nav.sheet { Column(Modifier.padding(8.dp)) {
        RowItem("Look at the newest state of the server", "fetch", icon = Ico.load) { Nav.closeSheet(); go("Fetch") { Git.must(dir, "fetch --all --prune", true); "Up to date" } }; RowItem("Set changes aside", "stash", icon = Ico.box) { Nav.closeSheet(); go("Stash") { Git.must(dir, "stash -u"); "Set aside" } }; RowItem("Bring them back", "stash pop", icon = Ico.undo) { Nav.closeSheet(); go("Stash pop") { Git.must(dir, "stash pop"); "Back again" } }
        RowItem("Address of the server", remote.ifBlank { "none" }, icon = Ico.link) { Nav.closeSheet(); Nav.prompt("Address (origin)", remote, "https://github.com/you/project.git") { u -> if (u.isNotBlank()) go("Change the address") { Git.run(dir, "remote remove origin"); Git.must(dir, "remote add origin ${qs(u)}"); null } } }
        RowItem("Throw away all changes since the last commit", icon = Ico.bin, tint = p.warn) { Nav.closeSheet(); Nav.confirm("Throw away all changes?", "Files go back to the last commit, new files are deleted. Arin's undo points of this chat stay.", "Throw away", danger = true) { go("Reset") { Git.must(dir, "reset --hard"); Git.must(dir, "clean -fd"); "Done" } } }
    } } } }) {
        if (busy.isNotEmpty()) Row(Modifier.padding(10.dp), Arrangement.spacedBy(12.dp)) { Busy(); T(busy, 14.5f, p.muted) }
        when (repo) {
            null -> Busy(26.dp)
            false -> { Empty(Ico.git, "Git is not used here yet", "It keeps every version of a project, and can send it to GitHub or GitLab.", "Start with Git") { go("Start") { Git.must(dir, "init -b main"); if (Git.run(dir, "config user.email").second.isBlank()) { Git.must(dir, "config user.email arin@phone"); Git.must(dir, "config user.name Arin") }; val g = Engine.file("$dir/.gitignore"); withContext(Dispatchers.IO) { if (!g.exists()) g.writeText("node_modules/\nbuild/\n.gradle/\ndist/\n__pycache__/\n*.log\n.env\n") }; "Git is on" } } }
            true -> {
                Panel { RowItem(branch.ifBlank { "no branch" }, listOf(remote.removePrefix("https://").removeSuffix(".git").ifBlank { "Only on this phone" }, ahead).filter { it.isNotBlank() }.joinToString(", "), icon = Ico.git, arrow = true) { Nav.sheet { Branches(dir) { tick++ } } } }
                Row(Modifier.padding(vertical = 10.dp), Arrangement.spacedBy(8.dp)) {
                    if (remote.isBlank()) Btn("Send to GitHub or GitLab", Modifier.weight(1f), Kind.Soft, Ico.share) { Nav.sheet { Publish(dir) { tick++ } } }
                    else { Btn("Pull", Modifier.weight(1f), Kind.Soft, Ico.load, on = busy.isEmpty()) { go("Pull") { Git.must(dir, "pull --rebase --autostash", true, 300); "You have the newest" } }; Btn("Push", Modifier.weight(1f), Kind.Soft, Ico.up, on = busy.isEmpty()) { go("Push") { Git.must(dir, "push -u origin HEAD", true, 300); "Sent" } } }
                }
                if (rows.isEmpty()) Hint("Nothing changed since the last commit.") else {
                    Label("${rows.size} changed files"); Panel { rows.take(200).forEachIndexed { i, (k, f) -> if (i > 0) Line(16.dp); RowItem(f, when { k.contains('?') || k.contains('A') -> "new"; k.contains('D') -> "deleted"; k.contains('U') -> "clash: both sides changed it"; else -> "changed" }, trail = { IconBtn(if (f in off) Ico.square else Ico.check, if (f in off) "Take it in" else "Leave it out", if (f in off) p.muted else p.accent, 20.dp) { off = if (f in off) off - f else off + f } }) { onMain { Diffs.title = f; Diffs.text = null; Nav.go("diff"); Diffs.text = Git.run(dir, if (k.contains('?')) "diff --no-index -- /dev/null ${qs(f)}" else "diff HEAD -- ${qs(f)}").second } } } }
                    Spacer(Modifier.height(10.dp)); Field(msg, { msg = it }, "What did you change?", min = 2, trail = { T("AI", 14f, p.accent, FontWeight.SemiBold, modifier = Modifier.tap("Let the AI write it") { go("Writing it") { val d = Git.run(dir, "diff HEAD --stat").second.take(1500) + "\n" + Git.run(dir, "diff HEAD").second.take(6000) + "\nNew files: " + rows.filter { it.first.contains('?') }.joinToString { it.second }; msg = Engine.think("Write a git commit message for this change: one line of at most 70 letters in the imperative, and only if needed an empty line and a short body. Answer with the message only.\n\n$d", max = 300).trim().trim('`'); null } }.padding(10.dp)) })
                    Btn("Commit", Modifier.fillMaxWidth().padding(vertical = 10.dp), on = msg.isNotBlank() && busy.isEmpty() && rows.any { it.second !in off }) { val m = msg; go("Commit") { Git.must(dir, "add -A"); off.forEach { Git.run(dir, "reset -q -- ${qs(it)}") }; withContext(Dispatchers.IO) { Engine.file("/tmp/arin-msg").writeText(m) }; Git.must(dir, "commit -F /tmp/arin-msg"); msg = ""; "Committed" } }
                }
                if (log.isNotEmpty()) { Label("Before"); Panel { log.forEachIndexed { i, r -> if (i > 0) Line(16.dp); RowItem(r[3], "${r[1]}, ${clock(r[2].toLongOrNull()?.times(1000) ?: 0)}, ${r[0]}") { onMain { Diffs.title = r[3]; Diffs.text = null; Nav.go("diff"); Diffs.text = Git.run(dir, "show --format= ${r[0]}").second } } } } }
            }
        }
    }
}

@Composable
private fun Branches(dir: String, then: () -> Unit) = Column(Modifier.padding(horizontal = 12.dp).verticalScroll(rememberScrollState())) {
    var l by remember { mutableStateOf<List<String>>(emptyList()) }; LaunchedEffect(Unit) { l = Git.run(dir, "branch -a --format='%(HEAD) %(refname:short)'").second.lines().filter { it.isNotBlank() && !it.contains("HEAD") } }
    Head("Branches", 20f); Spacer(Modifier.height(8.dp))
    fun go(c: String) { Nav.closeSheet(); onMain { runCatching { Git.must(dir, c) }.onFailure { Nav.say(it.message ?: "It didn't work") }; then() } }
    l.forEach { b -> val n = b.drop(2); RowItem(n, icon = Ico.git, trail = { if (b.startsWith("*")) Icon24(Ico.check, pal.accent) else if (!n.startsWith("origin/")) T("Merge", 13.5f, pal.accent, modifier = Modifier.tap { go("merge ${qs(n)}") }.padding(8.dp)) }) { go(if (n.startsWith("origin/")) "checkout -t ${qs(n)}" else "checkout ${qs(n)}") } }
    Btn("New branch", Modifier.fillMaxWidth().padding(vertical = 12.dp), Kind.Line, Ico.plus) { Nav.closeSheet(); Nav.prompt("Name of the branch") { if (it.isNotBlank()) onMain { runCatching { Git.must(dir, "checkout -b ${qs(it.replace(' ', '-'))}") }.onFailure { e -> Nav.say(e.message ?: "") }; then() } } }
}

@Composable
private fun Publish(dir: String, then: () -> Unit) = Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
    var name by remember { mutableStateOf(dir.substringAfterLast('/').replace(Regex("[^\\w.-]+"), "-")) }; var priv by remember { mutableStateOf(true) }; var lab by remember { mutableStateOf(Git.hub.isBlank() && Git.lab.isNotBlank()) }; var busy by remember { mutableStateOf(false) }
    Head("Send it to the server", 20f)
    if (Git.hub.isBlank() && Git.lab.isBlank()) { T("Add a token of GitHub or GitLab first. It stays on this phone.", 15f, pal.muted); Btn("Add a token", Modifier.fillMaxWidth().padding(bottom = 14.dp)) { Nav.go("tokens") } } else {
        Seg(listOf(false to "GitHub", true to "GitLab"), lab) { lab = it }; Field(name, { name = it }, "Name of the project"); TogRow("Private", "Only you can see it", priv) { priv = it }
        Btn(if (busy) "Sending" else "Send", Modifier.fillMaxWidth().padding(bottom = 14.dp), on = !busy && (if (lab) Git.lab else Git.hub).isNotBlank()) { busy = true; onMain { runCatching { val u = Git.create(name, priv, lab); if (Git.run(dir, "log -1").first != 0) { Git.must(dir, "add -A"); Git.must(dir, "commit -m 'First version' --allow-empty") }; Git.run(dir, "remote remove origin"); Git.must(dir, "remote add origin ${qs(u)}"); Git.must(dir, "push -u origin HEAD", true, 600) }.onSuccess { Nav.say("It is online") }.onFailure { Nav.say(it.message ?: "It didn't work") }; busy = false; Nav.closeSheet(); then() } }
    }
}

@Composable
fun TokensPage() = Page("GitHub and GitLab") {
    var h by remember { mutableStateOf("") }; var l by remember { mutableStateOf("") }; var u by remember { mutableStateOf(Git.labUrl) }
    Hint("Tokens are for private projects and for sending. Arin's own pages use the same GitHub token.")
    Label("GitHub"); Field(h, { h = it }, if (Git.hub.isBlank()) "Token (ghp_… or github_pat_…)" else "Saved. Type here to change it", secret = true)
    Row(Modifier.padding(vertical = 10.dp), Arrangement.spacedBy(8.dp)) { Btn("Save", Modifier.weight(1f), on = h.isNotBlank()) { Git.hub = h; h = ""; Nav.say("Saved") }; Btn("Make one", Modifier.weight(1f), Kind.Line) { Nav.go("browser", "https://github.com/settings/tokens/new?scopes=repo,workflow&description=Arin") } }
    Label("GitLab"); Field(u, { u = it }, "Address, for example https://gitlab.com", mono = true); Spacer(Modifier.height(8.dp)); Field(l, { l = it }, if (Git.lab.isBlank()) "Token (glpat-…)" else "Saved. Type here to change it", secret = true)
    Row(Modifier.padding(vertical = 10.dp), Arrangement.spacedBy(8.dp)) { Btn("Save", Modifier.weight(1f)) { Git.labUrl = u; if (l.isNotBlank()) Git.lab = l; l = ""; Nav.say("Saved") }; Btn("Make one", Modifier.weight(1f), Kind.Line) { Nav.go("browser", u.trimEnd('/') + "/-/user_settings/personal_access_tokens") } }
}

@Composable
fun ClonePage() = Page("Get a project") {
    val p = pal; var u by remember { mutableStateOf("") }; var busy by remember { mutableStateOf("") }; var l by remember { mutableStateOf<List<Triple<String, String, String>>?>(null) }; var q by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { l = runCatching { Git.mine() }.getOrDefault(emptyList()) }
    fun get(x: String) { val url = x.trim().let { if (Regex("^[\\w.-]+/[\\w.-]+$").matches(it)) "https://github.com/$it" else it }; val n = url.trimEnd('/').substringAfterLast('/').removeSuffix(".git"); busy = n; onMain { runCatching { val to = "${Proj.HOME}/$n"; if (withContext(Dispatchers.IO) { Engine.file(to).exists() }) throw BrainError("There is already a project called $n"); withContext(Dispatchers.IO) { Engine.file(Proj.HOME).mkdirs() }; Git.must("/root", "clone --depth 50 ${qs(url)} ${qs(to)}", true, 1800); to }.onSuccess { Nav.back(); Nav.sheet { Column(Modifier.padding(horizontal = 16.dp)) { Head("$n is here", 20f); Spacer(Modifier.height(8.dp)); RowItem("Open the code", icon = Ico.code) { Editor.root = it; Nav.go("code", it) }; RowItem("Ask the AI about it", icon = Ico.chat) { Nav.closeSheet(); Talk.new(it); Talk.now.draft = "What is this project, and how do I run it?"; Nav.go("chat") }; Spacer(Modifier.height(12.dp)) } } }.onFailure { Nav.say(it.message ?: "It could not be fetched") }; busy = "" } }
    Field(u, { u = it }, "Address, or name/project on GitHub", mono = true, icon = Ico.link, onDone = { if (u.isNotBlank()) get(u) })
    Btn(if (busy.isEmpty()) "Get it" else "Getting $busy", Modifier.fillMaxWidth().padding(vertical = 10.dp), on = u.isNotBlank() && busy.isEmpty()) { get(u) }
    if (Git.hub.isBlank() && Git.lab.isBlank()) Panel { RowItem("See your own projects here", "Add a token of GitHub or GitLab", icon = Ico.git, arrow = true) { Nav.go("tokens") } }
    else { Label("Your projects"); val x = l; if (x == null) Busy() else { Field(q, { q = it }, "Search", icon = Ico.search); Spacer(Modifier.height(8.dp)); Panel { x.filter { it.first.contains(q, true) }.take(100).forEachIndexed { i, (n, a, k) -> if (i > 0) Line(16.dp); RowItem(n, k, icon = Ico.git) { if (busy.isEmpty()) get(a) } } } } }
}

/** A new project: empty, or with a small start that already runs. */
@Composable
fun NewProjectPage() = Page("New project") {
    var n by remember { mutableStateOf("") }; var k by remember { mutableStateOf("empty") }
    Field(n, { n = it }, "Name"); Label("Start with")
    Panel { starts.forEachIndexed { i, (id, name, about) -> if (i > 0) Line(16.dp); RowItem(name, about, trail = { if (k == id) Icon24(Ico.check, pal.accent) }) { k = id } } }
    Spacer(Modifier.height(14.dp)); Btn("Make it", Modifier.fillMaxWidth(), on = n.isNotBlank()) { onMain { if (!Engine.linuxReady()) { Nav.go("harnesses"); return@onMain }; val f = "${Proj.HOME}/" + n.trim().replace(Regex("[^\\p{L}\\d._-]+"), "-"); withContext(Dispatchers.IO) { val d = Engine.file(f); if (d.exists()) return@withContext Nav.say("There is already one with this name"); d.mkdirs(); begin(k, n.trim()).forEach { (p, t) -> File(d, p).apply { parentFile?.mkdirs() }.writeText(t) } }; Nav.back(); Talk.new(f); Editor.root = f; Nav.go(if (k == "empty") "chat" else "code", f) } }
    Spacer(Modifier.height(12.dp)); Panel { RowItem("An Android app", "Arin's own builder makes it, step by step, and gives you the APK", icon = Ico.box, arrow = true) { Nav.go("build") } }
}
private val starts = listOf(Triple("empty", "Nothing", "An empty folder"), Triple("page", "Web page", "One page with styles and a script"), Triple("app", "Phone web app", "Works offline and can be put on the home screen"), Triple("node", "Server in Node.js", "Answers at localhost:3000, no packages needed"), Triple("python", "Python program", "With a test"), Triple("flask", "Web server in Python", "Flask, at localhost:5000"), Triple("game", "Small game", "On a canvas, with touch"))
private fun begin(k: String, n: String): Map<String, String> {
    val t = n.replace("<", "").replace("&", "and")
    val css = ":root { color-scheme: light dark; --main: #0e9f92; }\n* { box-sizing: border-box; }\nbody { margin: 0 auto; max-width: 42rem; padding: 1.5rem; font: 1.05rem/1.6 system-ui, sans-serif; }\nbutton { min-height: 48px; padding: 0 1.4rem; border: 0; border-radius: 24px; background: var(--main); color: white; font: inherit; }\n"
    val html = "<!doctype html>\n<html lang=\"en\">\n<head>\n  <meta charset=\"utf-8\">\n  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n  <title>$t</title>\n  <link rel=\"stylesheet\" href=\"style.css\">\n%HEAD%</head>\n<body>\n  <h1>$t</h1>\n  <p id=\"text\">Tapped 0 times.</p>\n  <button id=\"go\">Tap me</button>\n  <script src=\"app.js\"></script>\n</body>\n</html>\n"
    val js = "let n = 0;\ndocument.querySelector(\"#go\").addEventListener(\"click\", () => {\n  n += 1;\n  document.querySelector(\"#text\").textContent = `Tapped \${n} times.`;\n});\n"
    return when (k) {
        "page" -> mapOf("index.html" to html.replace("%HEAD%", ""), "style.css" to css, "app.js" to js)
        "app" -> mapOf("index.html" to html.replace("%HEAD%", "  <link rel=\"manifest\" href=\"app.webmanifest\">\n  <meta name=\"theme-color\" content=\"#0e9f92\">\n"), "style.css" to css, "app.js" to js + "\nif (\"serviceWorker\" in navigator) navigator.serviceWorker.register(\"sw.js\");\n", "sw.js" to "const FILES = [\"./\", \"index.html\", \"style.css\", \"app.js\"];\nself.addEventListener(\"install\", (e) => e.waitUntil(caches.open(\"v1\").then((c) => c.addAll(FILES))));\nself.addEventListener(\"fetch\", (e) => e.respondWith(caches.match(e.request).then((r) => r || fetch(e.request))));\n", "app.webmanifest" to json("name" to t, "short_name" to t.take(12), "start_url" to ".", "display" to "standalone", "background_color" to "#ffffff", "theme_color" to "#0e9f92", "icons" to jarr(listOf(json("src" to "icon.svg", "sizes" to "any", "type" to "image/svg+xml")))).toString(2), "icon.svg" to "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 100\"><rect width=\"100\" height=\"100\" rx=\"22\" fill=\"#0e9f92\"/><path d=\"M22 72 50 26l28 46\" fill=\"none\" stroke=\"#fff\" stroke-width=\"9\" stroke-linecap=\"round\" stroke-linejoin=\"round\"/></svg>\n")
        "node" -> mapOf("server.js" to "import { createServer } from \"node:http\";\n\nconst port = process.env.PORT || 3000;\n\ncreateServer((req, res) => {\n  res.setHeader(\"Content-Type\", \"text/html; charset=utf-8\");\n  res.end(`<h1>$t</h1><p>You asked for \${req.url}</p>`);\n}).listen(port, () => console.log(`Open http://localhost:\${port}`));\n", "package.json" to json("name" to t.lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-').ifBlank { "server" }, "version" to "1.0.0", "type" to "module", "scripts" to json("start" to "node server.js", "test" to "node --test")).toString(2), "server.test.js" to "import test from \"node:test\";\nimport assert from \"node:assert\";\n\ntest(\"adding works\", () => assert.equal(1 + 1, 2));\n")
        "python" -> mapOf("main.py" to "def greet(name: str) -> str:\n    return f\"Hello, {name}!\"\n\n\nif __name__ == \"__main__\":\n    print(greet(\"$t\"))\n", "test_main.py" to "import unittest\n\nfrom main import greet\n\n\nclass GreetTest(unittest.TestCase):\n    def test_name(self):\n        self.assertEqual(greet(\"Arin\"), \"Hello, Arin!\")\n\n\nif __name__ == \"__main__\":\n    unittest.main()\n")
        "flask" -> mapOf("app.py" to "from flask import Flask\n\napp = Flask(__name__)\n\n\n@app.get(\"/\")\ndef home():\n    return \"<h1>$t</h1>\"\n\n\nif __name__ == \"__main__\":\n    app.run(port=5000)\n", "requirements.txt" to "flask\n")
        "game" -> mapOf("index.html" to "<!doctype html>\n<html lang=\"en\">\n<head>\n  <meta charset=\"utf-8\">\n  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1, user-scalable=no\">\n  <title>$t</title>\n  <style>html, body { margin: 0; height: 100%; background: #0e1117; overflow: hidden; } canvas { display: block; touch-action: none; }</style>\n</head>\n<body>\n  <canvas id=\"c\"></canvas>\n  <script src=\"game.js\"></script>\n</body>\n</html>\n", "game.js" to "// Move the bar with a finger and keep the ball up.\nconst c = document.querySelector(\"#c\"), g = c.getContext(\"2d\");\nlet w, h, bar, ball, points;\n\nfunction size() { w = c.width = innerWidth; h = c.height = innerHeight; }\nfunction start() { points = 0; bar = w / 2; ball = { x: w / 2, y: h / 3, dx: 3, dy: 4 }; }\naddEventListener(\"resize\", size);\naddEventListener(\"pointermove\", (e) => { bar = e.clientX; });\n\nfunction frame() {\n  ball.x += ball.dx; ball.y += ball.dy;\n  if (ball.x < 12 || ball.x > w - 12) ball.dx *= -1;\n  if (ball.y < 12) ball.dy *= -1;\n  if (ball.dy > 0 && ball.y > h - 92 && ball.y < h - 74 && Math.abs(ball.x - bar) < 60) { ball.dy *= -1.04; points += 1; }\n  if (ball.y > h) start();\n  g.fillStyle = \"#0e1117\"; g.fillRect(0, 0, w, h);\n  g.fillStyle = \"#2ec4b6\"; g.fillRect(bar - 50, h - 80, 100, 14);\n  g.fillStyle = \"#8b7cf6\"; g.beginPath(); g.arc(ball.x, ball.y, 12, 0, 7); g.fill();\n  g.fillStyle = \"#e6edf3\"; g.font = \"24px system-ui\"; g.fillText(points, 20, 44);\n  requestAnimationFrame(frame);\n}\nsize(); start(); frame();\n")
        else -> emptyMap()
    }
}
