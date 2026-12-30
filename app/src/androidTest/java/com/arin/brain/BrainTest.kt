package com.arin.brain

import android.graphics.Bitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.MainActivity
import com.arin.terminal.Linux
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The new pages on a real Android: every page opens and is photographed, then the real work is done in Arin's own Linux with the
 * real harness programs, against the small stand-in API that runs beside the emulator (.github/one-brain-api.py).
 * Every line of the result is written to files/brain-check.txt, so one failure does not hide the others.
 */
@RunWith(AndroidJUnit4::class)
class BrainTest {
    private val ins = InstrumentationRegistry.getInstrumentation(); private val c = ins.targetContext
    private val out = File(c.filesDir, "brain-check.txt"); private val shots = File(c.filesDir, "shots").apply { deleteRecursively(); mkdirs() }; private var bad = 0; private var n = 0
    /** Which parts to run (all of them unless -e part is given), and how many times slower than a phone this one is (-e slow 6). */
    private val args = InstrumentationRegistry.getArguments(); private val only = args.getString("part")?.split(','); private val slow = args.getString("slow")?.toLongOrNull() ?: 1L
    private fun on(p: String) = only == null || p in only
    private fun say(s: String) { out.appendText(s + "\n"); android.util.Log.i("BrainTest", s) }
    private fun check(name: String, ok: Boolean, more: String = "") { if (!ok) bad++; say((if (ok) "ok   " else "BAD  ") + name + if (more.isNotBlank()) "  [" + more.replace("\n", " / ").take(400) + "]" else "") }
    private suspend fun <T> ui(f: suspend () -> T): T = withContext(Dispatchers.Main) { f() }
    private suspend fun shot(name: String, wait: Long = 900) { delay(wait * slow); ins.waitForIdleSync(); runCatching { val b = ins.uiAutomation.takeScreenshot(); val s = Bitmap.createScaledBitmap(b, b.width * 2 / 5, b.height * 2 / 5, true); File(shots, "%02d-%s.jpg".format(++n, name)).outputStream().use { s.compress(Bitmap.CompressFormat.JPEG, 88, it) } }.onFailure { say("no picture of $name: $it") } }
    private suspend fun page(id: String, arg: String = "", name: String = id, wait: Long = 900) { runCatching { ui { Nav.go(id, arg) } }.onFailure { check("page $name", false, it.toString()) }; shot(name, wait) }
    private suspend fun until(sec: Int, f: () -> Boolean): Boolean { val end = System.currentTimeMillis() + sec * 1000L * slow; while (System.currentTimeMillis() < end) { if (ui { f() }) return true; delay(200) }; return false }
    private suspend fun part(name: String, f: suspend () -> Unit) { say("--- $name"); val t = System.currentTimeMillis(); try { withTimeout(25 * 60_000L * slow) { f() } } catch (e: Throwable) { check(name, false, e.stackTraceToString().take(900)) }; say("     ${(System.currentTimeMillis() - t) / 1000} s") }
    private suspend fun ask(chat: Chat, text: String, sec: Int = 240): Msg { ui { Talk.send(chat, text) }; until(5) { chat.busy }; until(sec) { !chat.busy }; return chat.last!! }

    @Test fun everything() = runBlocking {
        out.delete(); Prefs.load(c)
        ActivityScenario.launch(MainActivity::class.java).use {
            delay(4000 * slow); shot("first-start")
            part("API") { com.arin.data.Settings(c).savedApis = emptyList(); val id = Engine.saveApi("My API 1", "http://127.0.0.1:9101/v1", "sk-test", "OpenAI", "your-model"); ui { Prefs.brainApi = id; Prefs.brainModel = "your-model"; Prefs.alerts = true }; check("saved in Arin's own list", com.arin.data.Settings(c).savedApis.any { it.name == "My API 1" }); check("models listed", Engine.models(Engine.apis().first()).contains("your-model")) }
            part("a plain question" + if (Engine.linuxReady()) "" else ", without Linux") { ui { Talk.new("") }; val m = ask(Talk.now, "Hello", 60); check("answered", m.state == "done" && m.text.startsWith("Hello"), m.text); shot("answer") }
            if (on("pages")) part("every page") { pages() }
            if (on("settings")) part("settings in AntiGem's order") { settings() }
            if (on("vault")) part("vault and codes") { assertEquals("287082", Vault.code("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 59_000)); assertEquals("081804", Vault.code("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 1111111109_000)); check("two-step codes as in RFC 6238", true)
                ui { Vault.make("1234"); Vault.put(Vault.Item("a", "login", "Mail", "me@example.com", "secret", "", 1)); Vault.lock() }; check("locked", !Vault.open && Vault.items.isEmpty()); check("wrong PIN stays out", !Vault.unlock("9999")); check("right PIN opens", Vault.unlock("1234") && until(3) { Vault.items.size == 1 }); check("nothing readable on the disk", !String(File(c.filesDir, "brain/private/items").readBytes(), Charsets.ISO_8859_1).contains("example.com"))
                ui { Nav.go("private") }; delay(500); ui { Vault.unlock("1234") }; shot("private-open"); ui { Nav.go("chat") }; check("locks itself when left", until(10) { !Vault.open }) }
            if (on("linux")) part("Linux") { Hands.linux { l -> if (l.length < 200) android.util.Log.i("BrainTest", l) }; check("installed", Linux.installed(c)); check("the progress card is gone", !com.arin.selffix.InstallProgress.active); val t = System.currentTimeMillis(); Engine.up(); check("engine starts", Engine.alive(), "${System.currentTimeMillis() - t} ms") }
            if (Engine.linuxReady()) { if (on("work")) { work(); handed() }; if (on("tools")) tools(); if (on("harnesses")) harnesses(); if (on("together")) together() }
            if (on("connect") && Engine.linuxReady()) part("computer, plugins, tools for the original chat") { connect() }
            if (on("outside")) outside()
            if (on("backup")) part("backup") { ui { Talk.saveAll() }; delay(1500); val f = Backup.make(true); check("backup made", f.length() > 2000, bytes(f.length())); val names = java.util.zip.ZipFile(f).use { z -> z.entries().asSequence().map { it.name }.toList() }; check("chats, notes and projects are in it", names.any { it.startsWith("brain/chats/") } && names.contains("brain/notes.json"), names.take(12).joinToString()); val s = java.util.zip.ZipFile(f).use { z -> z.getInputStream(z.getEntry("arin.json")).readBytes().decodeToString() }; check("no key in it", !s.contains("sk-test")) }
            if (on("classic")) part("classic") { ui { Prefs.look = "classic"; Nav.activity.get()?.let(Overlay::sync) }; shot("classic", 1500); ui { Prefs.look = "new"; Nav.activity.get()?.let(Overlay::sync) }; shot("back-in-new") }
        }
        say("=== $bad bad"); assertEquals("see brain-check.txt", 0, bad)
    }

    private suspend fun pages() {
        ui { Notes.add("The weather page needs my town: Guwahati"); Notes.add("Call the electrician", true); Notes.add("Buy a longer cable", true).also { it.done = true }; Teams.new("Weather team", "They make the weather page together.", Teams.ready[0].third); Slash.keep("fix", "Find out why this fails and fix it."); Timers.set("ask", System.currentTimeMillis() + 86_400_000, "daily", "Tell me what is new in AI") ; Talk.new("") }
        page("chat", name = "new-chat"); ui { Talk.now.way = "all" }; shot("new-chat-all"); ui { Talk.now.way = "one"; Talk.now.hand = "codex" }; shot("new-chat-one"); ui { Talk.now.way = "brain"; Nav.sheet { Picker(Talk.now) } }; shot("picker"); ui { Talk.now.way = "all" }; shot("picker-all"); ui { Talk.now.way = "one" }; shot("picker-one"); ui { Nav.closeSheet(); Nav.sheet { HandSheet("codex") } }; shot("hand-sheet"); ui { Nav.closeSheet(); Talk.now.way = "brain"; Nav.menu = true }; shot("menu"); ui { Nav.menu = false }
        for (id in listOf("pages", "settings", "apis", "harnesses", "themes", "fonts", "wallpaper", "pet", "voices", "notes", "skills", "plugins", "teams", "memory", "standing", "prompts", "usage", "network", "private", "backup", "battery", "timers", "help", "tools-help", "news", "licences", "mini-apps", "floating", "desktop", "files", "storage", "browser", "tokens", "clone", "new-project", "ssh", "scripts", "helpers", "code", "term")) page(id)
        page("harness", "codex"); page("team", Teams.list.first().id); ui { Reader.page = "Arin reads this aloud. One sentence after another. You can tap any of them." }; page("reader")
        for (t in listOf("First Light", "Deep Sea", "Marigold")) { ui { Prefs.theme = t }; page("chat", name = "theme-$t"); if (t == "First Light") { page("settings", name = "light-settings"); page("harness", "claude", name = "light-harness"); page("pages", name = "light-pages") } }; ui { Prefs.theme = "Night Peak" }
        for (id in listOf("arin-settings", "build", "games", "movie", "webai", "security", "update", "cc", "projects", "free", "logs")) page(id, name = "arin-$id", wait = 1500)
        ui { Nav.go("chat") }; check("every page opened", true)
    }

    private suspend fun work() = part("the built-in harness, One Brain, notes, questions, stop") {
        ui { Hands.ids.forEach { h -> Prefs.setOff(h, true) } }
        val a = ui { Talk.new("").also { it.way = "one"; it.hand = "arin" } }; var m = ask(a, "Write the word ready into the file ready.txt"); check("built-in harness works", m.state == "done" && Engine.file(a.folder + "/ready.txt").let { it.exists() && it.readText() == "ready" }, m.text + " " + m.lanes.joinToString { it.state + it.note }); check("few tokens", (m.use?.optDouble("kb") ?: 999.0) < 12, m.use.toString()); check("Arin adds the summary the AI forgot", "Summary — what I did" in m.end && "What to do next" in m.end, m.end); page("chat", name = "summary-by-arin", wait = 1200)
        val b = ui { Talk.new("").also { it.way = "brain" } }; m = ask(b, "Use the phone: tell me the battery and keep a note"); check("arin command works for a harness", m.state == "done" && Notes.all().any { it.text == "Buy milk" }, m.text + " | " + m.lanes.flatMap { it.steps }.joinToString { it.title + "=" + it.out }.take(300))
        val w = ui { Talk.new("").also { it.way = "brain" } }; ui { Talk.send(w, "Hello, the server has a fault") }; check("a fault of the server is told", until(30) { w.last?.notes?.any { "520" in it } == true }, w.last?.notes?.joinToString().orEmpty()); shot("fault-520"); until(60) { !w.busy }; check("and Arin goes on by itself", w.last!!.state == "done" && w.last!!.text.isNotBlank() && w.last!!.notes.none { "Waiting" in it }, w.last!!.text + w.last!!.notes)
        val q = ui { Talk.new("").also { it.way = "brain" } }; ui { Talk.send(q, "Do the weather in the unit I like, ask me first") }; check("a harness can ask", until(60) { q.waiting != null }); shot("question"); ui { q.waiting?.let { Talk.answer(q, it, "Celsius") } }; check("and goes on", until(60) { !q.busy } && q.last!!.state == "done", q.last!!.text)
        val s = ui { Talk.new("").also { it.way = "brain" } }; ui { Talk.send(s, "Do the slow work") }; until(40) { s.last?.lanes?.any { l -> l.steps.isNotEmpty() } == true }; delay(1500); shot("working"); ui { Talk.send(s, "And then say hello", queue = true) }; check("queue", s.queue.size == 1); val t = System.currentTimeMillis(); ui { s.queue.clear(); Talk.stop(s) }; check("stop", until(30) { !s.busy }, "${System.currentTimeMillis() - t} ms"); check("a stopped task has its summary", "You stopped it" in s.last!!.end && "go on" in s.last!!.end, s.last!!.end); shot("summary-stopped")
        val r = ui { Talk.new("").also { it.way = "brain" } }; val x = ask(r, "Show me maths and a diagram", 60); check("words come once", x.text.split("The area of a circle").size == 2, x.text.take(120)); shot("maths", 5000)
        ui { Prefs.ask = "always" }; val k = ui { Talk.new("").also { it.way = "one"; it.hand = "arin" } }; ui { Talk.send(k, "Write the word ready into the file ready.txt") }; check("asks when switched on", until(60) { k.waiting?.kind == "command" }); shot("may-it-run"); ui { k.waiting?.let { Talk.answer(k, it, "yes") } }; check("runs after yes", until(60) { !k.busy } && k.last!!.state == "done"); ui { Prefs.ask = "never" }
    }

    /** An app that was built must reach the owner, whatever the AI says. */
    private suspend fun handed() = part("the app under the answer") {
        ui { Talk.new("") }; val chat = Talk.now; val apk = File(Engine.file(chat.folder), "app/build/outputs/apk/debug/app-debug.apk").apply { parentFile!!.mkdirs() }; val given = { m: Msg -> m.files.map { it.name } }
        withContext(Dispatchers.IO) { File(c.applicationInfo.sourceDir).copyTo(apk, true) }; apk.setLastModified(System.currentTimeMillis() + 3000)
        val a = ask(chat, "Hello"); check("a built app gets its card by itself", until(20) { given(a) == listOf("app-debug.apk") }, given(a).toString()); shot("apk-card")
        apk.setLastModified(System.currentTimeMillis() - 7_200_000)
        val b = ask(chat, "Give me the updated apk"); check("asked for, it comes, with its age", until(20) { given(b) == listOf("app-debug.apk") && b.notes.any { "2 hours ago" in it } }, given(b).toString() + b.notes); shot("apk-asked")
        val d = ask(chat, "Change the colour of the app"); delay(4000); check("not pushed when it was not asked for", d.files.isEmpty(), given(d).toString())
        ui { Talk.new("") }; val o = ask(Talk.now, "Give me the apk"); delay(4000); check("never from another chat", o.files.isEmpty(), given(o).toString())
        ui { Talk.new("") }; val q = Talk.now; val base = Engine.file(q.folder); withContext(Dispatchers.IO) { listOf("attached/mine.apk", "copy.apk").forEach { apk.copyTo(File(base, it).apply { parentFile!!.mkdirs() }, true) } }
        val w = ask(q, "Give me the apk"); delay(4000); check("an app the owner attached is not given back as the result", w.files.isEmpty(), given(w).toString())
        val r = withContext(Dispatchers.IO) { runCatching { Out.download(apk) }.getOrElse { it.toString() } }; check("Download saves it on the phone", r.startsWith("Saved in Downloads"), r)
    }

    private suspend fun tools() = part("terminal, run, editor, git, search, browser, mini app") {
        val t = Terms.open("", "/root", "test"); page("term", name = "terminal", wait = 3500); Terms.type(t, "echo sum-\$((20+22)); python3 --version; ls /\n"); delay(3000); shot("terminal-used"); val s = t.view?.ask("Te.text()").orEmpty(); check("terminal", "sum-42" in s, s.takeLast(200)); val tall = t.view?.ask("[document.querySelectorAll('.xterm-rows>div').length,innerHeight].join(' ')").orEmpty(); check("the terminal fills its page", (tall.substringBefore(' ').toIntOrNull() ?: 0) > 14, tall)
        val d = "${Proj.HOME}/demo"; withContext(Dispatchers.IO) { Engine.file(d).mkdirs(); File(Engine.file(d), "app.js").writeText("// Seven days, one card each\nconst days = [\n  { name: \"Mon\", high: 19 },\n];\n\nfunction card(day) {\n  return `\${day.name} \${day.high}`;\n}\nconsole.log(days.map(card));\n"); File(Engine.file(d), "index.html").writeText("<h1>Hello</h1><button id=b onclick=\"this.textContent='Pressed'\">Press me</button><input placeholder=Name>") }
        ui { Editor.root = d }; page("code", "$d/app.js", "editor", 4000); val code = Editor.view?.ask("Ed.get(${q("$d/app.js")})").orEmpty(); check("editor opens a file", code.startsWith("// Seven days"), code.take(80)); val high = Editor.view?.ask("[document.querySelector('.cm-editor').clientHeight,document.querySelectorAll('.cm-line').length].join(' ')").orEmpty(); check("the editor fills its page", (high.substringBefore(' ').toIntOrNull() ?: 0) > 250 && (high.substringAfter(' ').toIntOrNull() ?: 0) > 7, high); ui { Editor.js("Ed.type('let x = 1; ')") }; delay(2500); check("editor saves by itself", withContext(Dispatchers.IO) { Engine.file("$d/app.js").readText() }.contains("let x = 1;")); withContext(Dispatchers.IO) { Engine.file("$d/app.js").appendText("// changed outside\n") }; delay(3500); check("editor sees outside changes", Editor.view?.ask("Ed.get(${q("$d/app.js")})").orEmpty().contains("changed outside")); shot("editor-changed")
        ui { Runs.start("node app.js && python3 -c 'print(6*7)'", d, "node app.js"); Nav.go("run", d) }; check("run page", until(60) { Runs.all.firstOrNull()?.code != null } && Runs.all.first().let { it.code == 0 && "42" in it.out }, Runs.all.firstOrNull()?.out.orEmpty()); shot("run")
        Git.must(d, "init -b main"); Git.must(d, "config user.email a@b.c"); Git.must(d, "config user.name Arin"); Git.must(d, "add -A"); Git.must(d, "commit -m First"); withContext(Dispatchers.IO) { Engine.file("$d/new.txt").writeText("x\n") }; page("git", d, wait = 3500); check("git", Git.must(d, "log --oneline").contains("First"))
        val f = Engine.call("find", json("root" to d, "text" to "name")); check("find in files", f.optJSONArray("hits").objects().size >= 2, f.toString().take(200))
        Engine.sh("setsid nohup python3 -m http.server 8123 --directory $d >/dev/null 2>&1 < /dev/null & sleep 1"); ui { Nav.go("browser") }; val pg = Web.go("http://localhost:8123/index.html"); check("the AI reads a page", "[1] button: Press me" in pg, pg); val after = Web.tap(1); check("the AI presses a button", "Pressed" in after, after); Web.type(2, "Arin"); check("the AI writes", Web.js("document.querySelector('input').value") == "Arin"); shot("browser-used")
        ui { MiniApps.make("count my glasses of water") }; check("mini app made", until(60) { MiniApps.busy.isEmpty() && MiniApps.all().isNotEmpty() }, MiniApps.all().joinToString { it.name }); page("mini-apps", name = "mini-apps-one"); MiniApps.all().firstOrNull()?.let { a -> ui { MiniApps.open(Nav.activity.get()!!, a.id) }; shot("mini-app-open", 4000); ins.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK); delay(1500) }
        ui { ThemeMaker.make("calm forest at dusk"); Nav.go("themes") }; check("theme made by the AI", until(30) { Themes.trying?.name == "Dusk Forest" }); shot("theme-tried"); ui { Themes.trying = null; Nav.go("chat") }
        page("trouble", wait = 9000); page("files", "/", "files-root")
    }

    private suspend fun settings() {
        page("settings", name = "set-home", wait = 1500)
        val all = ui { sets.all() }; val top = ui { sets.kids.flatten().map { it.name } }
        val video = listOf("Themes", "Language", "Appearance", "Pets", "Home screen", "Files in other apps", "STEM & diagrams", "Where agents run", "Connect to PC", "Agents", "Antigravity", "OpenCode", "Teams", "Jarvis", "Custom Plugins", "Slash Commands", "Project checkpoints", "Terminal")
        check("the rows and their order are those of the video", top.filter { it in video } == video, top.joinToString()); check("no two rows share an id", all.map { it.second.id }.let { it.size == it.toSet().size }, all.groupBy { it.second.id }.filter { it.value.size > 1 }.keys.joinToString())
        var opened = 0; for ((_, s) in all) if (s.go == null) { ui { Nav.go("set", s.id) }; delay(350 * slow); opened++; if (ui { Nav.asking != null || Nav.sheets.isNotEmpty() || Nav.menu || Overlay.aside || Nav.now.arg != s.id }) { check("opening ${s.id} does nothing by itself", false, "${Nav.now.id} ${Nav.now.arg}"); ui { Nav.asking = null; Nav.menu = false; Overlay.aside = false } }; if (s.id in setOf("language", "appearance", "chat-nav", "pets", "servers", "pc", "agents", "agy", "commands", "claude", "jarvis", "terminal", "utilities", "pills", "chat-header", "recovery", "about")) shot("set-" + s.id, 500) }
        check("every settings page opens", opened > 40, "$opened pages, ${all.size} rows"); check("no row leads nowhere", all.all { it.second.go != null || it.second.body != null || it.second.kids.isNotEmpty() })
        page("mcp"); page("kits"); ui { Nav.go("chat"); Nav.sheet { } }; ui { Nav.closeSheet() }
        ui { Prefs.home = "peaks"; Talk.new("") }; shot("home-mountains"); ui { Prefs.home = "ask"; Prefs.theme = "Porcelain" }; shot("home-porcelain"); page("settings", name = "set-porcelain"); ui { Prefs.theme = "Night Peak"; Nav.menu = true }; shot("sessions"); ui { Nav.menu = false }
        ui { Tr.make("Testish") }; check("a language is made by the AI", until(90) { Tr.busy.isEmpty() && Tr.map.size == Tr.words().size }, "${Tr.map.size} of ${Tr.words().size}"); page("settings", name = "set-translated"); ui { Tr.drop("Testish") }; check("and back to English", Prefs.uiLang == "" && Tr.of("Themes") == "Themes")
        Share.set(false); check("files in other apps: off", !Share.on()); Share.set(true); check("files in other apps: on", Share.on())
        ui { Prefs.petSize = 90; Prefs.motion = false; Prefs.reset() }; check("reset", Prefs.petSize == 62 && Prefs.motion && Prefs.brainModel == "your-model")
        // the original screens, and the new tools in them
        ui { Overlay.original(true) }; shot("original", 1800); check("original screens", Prefs.look == "classic" && !Overlay.visiting)
        ui { Overlay.visiting = true; Nav.go("notes") }; shot("original-with-tool"); check("a new tool opens over them", Overlay.visiting && Nav.now.id == "notes"); ui { Nav.back() }; check("back returns to the original", !Overlay.visiting && Prefs.look == "classic"); shot("original-again")
        val ua = ins.uiAutomation; fun seek(n: android.view.accessibility.AccessibilityNodeInfo?, d: String): android.graphics.Rect? { if (n == null) return null; if (n.contentDescription?.toString() == d || n.text?.toString() == d) return android.graphics.Rect().also(n::getBoundsInScreen); for (i in 0 until n.childCount) seek(n.getChild(i), d)?.let { return it }; return null }
        suspend fun press(d: String): Boolean { repeat(20) { seek(ua.rootInActiveWindow, d)?.let { r -> ua.executeShellCommand("input tap ${r.centerX()} ${r.centerY()}").close(); delay(1300 * slow); return true }; delay(300 * slow) }; return false }
        check("the button at the edge opens the tools", press("All new tools")); shot("original-tools"); check("change to the AntiGem style", press("Change to the AntiGem style") && ui { Prefs.look } == "new"); shot("new-again")
        check("the floating button", press("Quick pages")); shot("quick-pages"); ui { Nav.closeSheet() }
    }

    private suspend fun connect() {
        val o = runCatching { Pc.put(true); "" }.getOrElse { it.message ?: "?" }; check("Connect to PC starts", Pc.on, o)
        val hello = withContext(Dispatchers.IO) { runCatching { java.net.Socket("127.0.0.1", Pc.PORT).use { s -> s.soTimeout = 8000; s.getInputStream().bufferedReader().readLine() } }.getOrElse { it.toString() } }; check("a computer is answered", hello.startsWith("SSH-2.0"), hello)
        val (code, said) = Engine.sh("command -v sshpass >/dev/null || apt-get install -y --no-install-recommends sshpass openssh-client >/dev/null 2>&1; sshpass -p '${Pc.pass}' ssh -p ${Pc.PORT} -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null root@127.0.0.1 'echo in as $(whoami)' 2>&1; echo; sshpass -p wrong ssh -p ${Pc.PORT} -o StrictHostKeyChecking=no -o UserKnownHostsFile=/dev/null root@127.0.0.1 'echo SHOULD-NOT' 2>&1 | tail -1", timeout = 400); check("it can log in with the password, and not without", "in as root" in said && "SHOULD-NOT" !in said, "$code $said"); page("set", "pc", "pc-on"); Pc.put(false); check("and it goes off", !Pc.on)
        val l = runCatching { Kits.load("antigem/antigem_plugins") }.getOrElse { check("plugins from GitHub", false, it.toString()); emptyList() }; check("plugins are listed", l.any { it.skills.isNotEmpty() }, l.joinToString { it.name + " " + it.version + " " + it.skills.size })
        l.firstOrNull { it.skills.isNotEmpty() }?.let { k -> Kits.install(k); check("a plugin installs", Skills.list.any { it.from.startsWith("kit:") } && Kits.got().length() == 1, k.name); page("kits", name = "kits-in"); Kits.remove(Kits.got().keys().next()); check("and goes away", Skills.list.none { it.from.startsWith("kit:") }) }
        ui { Overlay.original(true) }; val vm = ui { Vm.vm!! }; check("Arin's own chat gets the tools", until(30) { vm.mcpServers.any { it.name == ClassicTools.NAME } }); ui { vm.checkServer(vm.mcpServers.first { it.name == ClassicTools.NAME }) }; check("and reaches them", until(30) { vm.serverStatus[ClassicTools.NAME]?.startsWith("Connected") == true }, vm.serverStatus[ClassicTools.NAME].orEmpty())
        val r = com.arin.mcp.Mcp.call(c, "arin", kotlinx.serialization.json.JsonObject(mapOf("cmd" to kotlinx.serialization.json.JsonPrimitive("notes add \"from the original chat\"")))); check("a tool works from there", !r.isError && Notes.all().any { it.text == "from the original chat" }, r.text)
        val h = com.arin.mcp.Mcp.call(c, "arin", kotlinx.serialization.json.JsonObject(mapOf("cmd" to kotlinx.serialization.json.JsonPrimitive("harness brain \"Hello\"")))); check("an agent works from there", h.text.startsWith("Hello"), h.text); ui { Overlay.original(false) }
        ui { Prefs.classicTools = false }; ui { ClassicTools.join(vm) }; check("and it can be switched off", vm.mcpServers.none { it.name == ClassicTools.NAME }); ui { Prefs.classicTools = true }
    }

    /** What shows outside Arin: the floating chat and the pet over the home screen, the widget, the ways in from other places. */
    private suspend fun outside() = part("floating chat, widget, doors") {
        val ua = ins.uiAutomation; ua.serviceInfo = ua.serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        fun seek(n: android.view.accessibility.AccessibilityNodeInfo?, d: String): android.graphics.Rect? { if (n == null) return null; if (n.contentDescription?.toString() == d || n.text?.toString() == d) return android.graphics.Rect().also(n::getBoundsInScreen); for (i in 0 until n.childCount) seek(n.getChild(i), d)?.let { return it }; return null }
        suspend fun find(d: String): android.graphics.Rect? { repeat(20) { ua.windows.firstNotNullOfOrNull { w -> seek(w.root, d) }?.let { return it }; delay(300 * slow) }; return null }
        suspend fun press(r: android.graphics.Rect) { ua.executeShellCommand("input tap ${r.centerX()} ${r.centerY()}").close(); delay(1200 * slow) }
        ui { Talk.new(""); Prefs.pet = "fox"; FloatService.set(true); FloatService.pet(true) }; delay(1500 * slow); ua.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME); shot("float-over-home", 2500)
        val b = find("Open the floating chat"); check("the round button is over the home screen", b != null); b?.let { press(it) }; val f = find("Message"); check("the floating chat opens", f != null); shot("float-chat"); check("the pet is there", find("Arin's pet") != null); find("Close")?.let { press(it) }
        ui { FloatService.set(false); FloatService.pet(false); Prefs.pet = "none" }; delay(1000); check("both go away", ui { ua.windows.none { seek(it.root, "Open the floating chat") != null } })
        // the pet goes away in every way one would try
        fun shown(d: String) = ua.windows.any { seek(it.root, d) != null }
        c.startActivity(DoorActivity.intent("pet", "")); until(12) { Nav.now.id == "pet" }
        ui { FloatService.choose("robot"); FloatService.pet(true) }; check("a pet over other apps", find("Arin's pet") != null); shot("pet-page"); find("No pet")?.let { press(it) }; delay(900 * slow); check("No pet removes it everywhere", ui { Prefs.pet == "none" && !Prefs.petOver && !FloatService.petShown } && !shown("Arin's pet"), ui { "${Prefs.pet} ${Prefs.petOver} ${FloatService.petShown}" })
        find("Cat")?.let { press(it) }; check("a pet inside Arin", ui { Prefs.pet } == "cat"); find("Cat")?.let { press(it) }; check("tapping it again removes it", ui { Prefs.pet } == "none")
        ui { FloatService.choose("owl"); FloatService.pet(true) }; delay(900 * slow); find("Arin's pet")?.let { r -> ua.executeShellCommand("input swipe ${r.centerX()} ${r.centerY()} ${r.centerX()} ${r.centerY()} 1500").close(); delay(2600 * slow) }; check("holding it removes it", ui { Prefs.pet } == "none" && !shown("Arin's pet"))
        ui { FloatService.choose("fox"); FloatService.pet(true) }; delay(900 * slow); find("Arin's pet")?.let { r -> val m = c.resources.displayMetrics; ua.executeShellCommand("input swipe ${r.centerX()} ${r.centerY()} ${m.widthPixels / 2} ${m.heightPixels - 10} 900").close(); delay(2200 * slow) }; check("dragging it to the bottom removes it", ui { Prefs.pet } == "none" && !shown("Arin's pet"), ui { Prefs.pet + " " + Prefs.raw("float_pet_y") })
        val pic = ui { val box = android.widget.FrameLayout(c); val v = ChatsWidget.draw(c).apply(c, box); val w = 900; val h = 520; v.measure(android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)); v.layout(0, 0, w, h); Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { v.draw(android.graphics.Canvas(it)) } }; File(shots, "%02d-widget.jpg".format(++n)).outputStream().use { pic.compress(Bitmap.CompressFormat.JPEG, 90, it) }; check("the widget is drawn", pic.getPixel(450, 260) != 0)
        for (d in listOf("notes", "term", "files")) { c.startActivity(DoorActivity.intent(d, "").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); check("the door to $d", until(12) { Nav.now.id == d }, ui { Nav.now.id }) }
        ui { Nav.go("chat") }
    }

    private suspend fun harnesses() = part("install the harnesses") {
        ui { Hands.ids.forEach { h -> Prefs.setOff(h, false) }; Prefs.saver = "auto" }
        val z = ui { Talk.new("").also { it.way = "one"; it.hand = "opencode" } }; ui { Nav.go("chat"); Talk.send(z, "Do it in two steps") }; delay(9000); shot("installs-itself"); until(14 * 60) { !z.busy }; val zm = z.last!!; check("the chosen harness installs itself and works", zm.state == "done" && Hands.installed("opencode"), zm.text.take(200)); check("steps in order", zm.flow.count { it.kind == "step" } == 2 && zm.lanes.all { it.hand == "opencode" }, zm.flow.joinToString { it.kind + ":" + (it.step?.title ?: it.text).take(40) }); check("one answer", zm.text.split("Both steps are done").size == 2 && zm.flow.none { "Both steps" in it.text }, zm.text); shot("one-harness-chat")
        val pic = File(c.cacheDir, "house.png"); Bitmap.createBitmap(900, 400, Bitmap.Config.ARGB_8888).also { b -> android.graphics.Canvas(b).apply { drawColor(-1); drawText("BLUE HOUSE 42", 60f, 220f, android.graphics.Paint(1).apply { textSize = 96f }) }; pic.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        val f = Talk.bring(z, android.net.Uri.fromFile(pic))!!; ui { Talk.send(z, "Here is my picture", listOf(f)) }; until(5) { z.busy }; until(120) { !z.busy }; val pm = ask(z, "Read the earlier picture"); check("a later message knows the picture", "HOUSE" in pm.text, pm.text.take(200)); shot("earlier-picture")
        for (h in listOf("opencode", "codex", "claude", "agy", "dsh")) { val t = System.currentTimeMillis(); ui { Hands.install(h) }; if (h == "opencode") { page("harnesses", name = "installing", wait = 4000) }; val ok = until(14 * 60) { Hands.installing.isEmpty() }; check("install ${Hands.name(h)}", ok && Hands.installed(h), "${(System.currentTimeMillis() - t) / 1000} s, version ${Hands.info[h]?.version} ${Hands.failed}") }
        page("harnesses", name = "harnesses-ready")
        for (h in Hands.ids.filter(Hands::installed)) { val k = ui { Talk.new("").also { it.way = "one"; it.hand = h } }; val t = System.currentTimeMillis(); for (level in listOf("own", "full", "lean")) { ui { Prefs.saver = level }; withContext(Dispatchers.IO) { Engine.file(k.folder + "/ready.txt").delete() }; val m = ask(k, "Write the word ready into the file ready.txt", 300); check("${Hands.name(h)}, $level", m.state == "done" && Engine.file(k.folder + "/ready.txt").exists(), "${m.secs} s, ${m.use?.optInt("requests")} requests, ${m.use?.optDouble("kb")} KB; ${m.text.take(160)}") } }
        ui { Prefs.saver = "auto" }
    }

    private suspend fun together() = part("One Brain and all at once with the real harnesses") {
        val b = ui { Talk.new("").also { it.way = "brain" } }; ui { Nav.go("chat"); Talk.send(b, "Make a one-page weather site with a 7-day forecast, then test it.") }; until(60) { b.last?.lanes?.isNotEmpty() == true }; shot("one-brain-working"); until(300) { !b.busy }; val m = b.last!!; check("One Brain", m.state == "done" && Engine.file(b.folder + "/index.html").exists() && Engine.file(b.folder + "/test_page.py").exists(), m.lanes.joinToString { it.who + " " + it.state + " " + it.note } + " " + m.text.take(100)); check("the AI's summary", listOf("What I made", "Suggestions", "Summary — what I did", "What to do next").all { it in m.text } && m.end.isBlank(), m.text.takeLast(200)); shot("one-brain-done"); page("preview", b.folder + "/index.html", wait = 3000); page("diff", "${b.id}|points|${m.from}|${m.to}", wait = 2500); page("points", b.id, wait = 2500); page("lane", m.id + "/" + (m.lanes.firstOrNull()?.n ?: 1))
        val w = "${Proj.HOME}/login"; withContext(Dispatchers.IO) { Engine.file(w).mkdirs(); Engine.file("$w/login.py").writeText("class Login:\n    def __init__(self):\n        self.password = \"\"\n\n    def turn(self):\n        self.__init__()\n"); Engine.file("$w/test_login.py").writeText("import unittest\nfrom login import Login\n\n\nclass T(unittest.TestCase):\n    def test_keeps(self):\n        l = Login(); l.password = 'secret'; l.turn(); self.assertEqual(l.password, 'secret')\n\n    def test_new(self):\n        self.assertEqual(Login().password, '')\n") }
        ui { Prefs.firstWins = false }; val a = ui { Talk.new(w).also { it.way = "all" } }; ui { Nav.go("chat"); Talk.send(a, "The login screen closes when I turn the phone. Find out why and fix it.") }; until(60) { (a.last?.lanes?.size ?: 0) >= 2 }; delay(1500); shot("all-working"); val done = until(400) { !a.busy }; val x = a.last!!; check("all at once", done && x.state == "done" && x.pick == "codex", "${x.secs} s, picked ${x.pick}, " + x.lanes.joinToString { it.who + " " + it.state + " " + it.tests } + ", " + x.use); check("one summary for all of them", x.text.split("Summary — what I did").size == 2 && x.end.isBlank(), x.text.takeLast(200)); shot("all-done"); check("the fix is in the project", withContext(Dispatchers.IO) { Engine.file("$w/login.py").readText() }.contains("pass"))
        ui { Talk.use(a, x, "claude") }; check("another result instead", until(20) { x.pick == "claude" } && withContext(Dispatchers.IO) { Engine.file("$w/state.py").exists() }); ui { Talk.undo(a, x) }; check("undo", until(20) { x.undone } && withContext(Dispatchers.IO) { Engine.file("$w/login.py").readText() }.contains("self.__init__()\n") && !Engine.file("$w/state.py").exists()); page("usage", wait = 2500); ui { Prefs.firstWins = true; Nav.go("chat"); Nav.menu = true }; shot("menu-full"); ui { Nav.menu = false }
        val mem = runCatching { Engine.sh("ps -A -o pid= | wc -l; free -m | sed -n 2p").second.trim() }.getOrDefault(""); say("     programs and memory: $mem")
    }
}
