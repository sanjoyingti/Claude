package com.arin.brain

import android.content.Intent
import android.provider.MediaStore
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

private fun rows(key: String) = runCatching { JSONArray(Prefs.raw(key).ifBlank { "[]" }).objects() }.getOrDefault(emptyList())
private fun id() = UUID.randomUUID().toString().take(8)

/** Commands after "/", and the owner's own one-tap prompts. */
object Slash {
    class Cmd(val name: String, val about: String, val text: String? = null, val more: Boolean = false)
    private val own = mutableStateListOf<Cmd>().also { l -> l += rows("prompts").map { Cmd(it.optString("n"), it.optString("t").take(60), it.optString("t")) } }
    fun mine(): List<Cmd> = own
    fun keep(n: String, t: String) { val k = n.trim().lowercase().replace(Regex("\\s+"), "-"); if (k.isEmpty()) return; own.removeAll { it.name == k }; own += Cmd(k, t.take(60), t); save() }
    fun drop(c: Cmd) { own.remove(c); save() }
    private fun save() = Prefs.raw("prompts", jarr(own.map { json("n" to it.name, "t" to it.text) }).toString())
    fun all() = own + listOf(
        Cmd("brain", "One Brain does this chat"), Cmd("all", "All at once: the same job for every harness"), Cmd("split", "All at once: each makes its own part"), Cmd("one", "One harness: /one codex", more = true), Cmd("mission", "Keep going until the goal is reached: /mission <goal>", more = true), Cmd("review", "Critics look at a plan: /review <plan>", more = true),
        Cmd("stop", "Stop the work"), Cmd("again", "Try the last message again"), Cmd("undo", "Take the last change back"), Cmd("note", "Keep a note: /note <text>", more = true), Cmd("todo", "Add to the list: /todo <text>", more = true), Cmd("remember", "Remember a fact in this chat", more = true), Cmd("run", "Run a command: /run npm test", more = true),
        Cmd("tests", "Run the project's own tests"), Cmd("files", "Files of this chat"), Cmd("terminal", "Terminal in this chat's folder"), Cmd("theme", "Let the AI make a theme: /theme calm forest", more = true), Cmd("new", "New chat"), Cmd("export", "Share this chat as text"), Cmd("saver", "How many tokens are saved: /saver shared", more = true), Cmd("pet", "Show or hide the pet"), Cmd("help", "All commands"))
    /** Returns true if the text was a command. */
    fun run(c: Chat, text: String): Boolean {
        if (!text.startsWith("/")) return false
        val n = text.drop(1).substringBefore(' ').lowercase().trim(); val x = text.substringAfter(' ', "").trim()
        when (n) {
            "brain" -> { c.way = "brain"; Nav.say("One Brain") }; "all" -> { c.way = "all"; c.share = "same"; if (x.isNotEmpty()) Talk.send(c, x) else Nav.say("All at once") }; "split" -> { c.way = "all"; c.share = "split"; if (x.isNotEmpty()) Talk.send(c, x) else Nav.say("All at once, split") }
            "one" -> { val h = Hands.all.firstOrNull { it.first.startsWith(x.lowercase().substringBefore(' ')) || it.second.startsWith(x.substringBefore(' '), true) }; if (x.isEmpty() || h == null) Nav.say("Write /one claude, codex, opencode, deepseek or antigravity") else { c.way = "one"; c.hand = h.first; Nav.say("Only ${h.second}") } }
            "mission" -> { c.way = "mission"; if (x.isNotEmpty()) Talk.send(c, x) }; "review" -> { c.way = "review"; if (x.isNotEmpty()) Talk.send(c, x) }
            "stop" -> Talk.stop(c); "again" -> Talk.again(c); "undo" -> c.msgs.lastOrNull { it.from.isNotEmpty() && !it.undone }?.let { Talk.undo(c, it) } ?: Nav.say("There is nothing to undo")
            "note" -> { Notes.add(x); Nav.say("Kept in Notes") }; "todo" -> { Notes.add(x, true); Nav.say("On the list") }; "remember" -> { com.arin.data.MemoryStore(Prefs.app).add(x, c.id); Nav.say("Remembered in this chat") }
            "run" -> { Runs.start(x, c.folder, x); Nav.go("run", c.folder) }; "tests" -> { Runs.tests(c.folder); Nav.go("run", c.folder) }; "files" -> Nav.go("code", c.folder); "terminal" -> { Terms.wanted = "" to c.folder; Nav.go("term") }
            "theme" -> { Nav.go("themes"); if (x.isNotEmpty()) ThemeMaker.make(x) }; "new" -> { Talk.new(); Nav.go("chat") }; "export" -> Out.shareText(c.title + ".md", Talk.markdown(c)); "saver" -> { if (x in setOf("auto", "shared", "lean", "full")) Prefs.saver = x; Nav.say("Token saver: ${Prefs.saver}") }
            "pet" -> Prefs.pet = if (Prefs.pet == "none") "fox" else "none"; "help" -> Nav.go("help")
            else -> { val o = own.firstOrNull { it.name == n } ?: return false; Talk.send(c, o.text + if (x.isEmpty()) "" else "\n$x") }
        }
        return true
    }
}

/** Notes and to-do lists. The owner's, and open to the harnesses through `arin notes`. */
object Notes {
    class Note(val id: String, text: String, var todo: Boolean, done: Boolean, var at: Long, pin: Boolean, var remind: Long) { var text by mutableStateOf(text); var done by mutableStateOf(done); var pin by mutableStateOf(pin); fun json() = json("id" to id, "t" to text, "td" to todo, "d" to done, "a" to at, "p" to pin, "r" to remind) }
    private val list = mutableStateListOf<Note>(); private var ready = false
    private val f get() = File(Prefs.app.filesDir, "brain/notes.json")
    @Synchronized fun all(): List<Note> { if (!ready) { ready = true; list += runCatching { JSONArray(f.readText()) }.getOrNull().objects().map { Note(it.optString("id"), it.optString("t"), it.optBoolean("td"), it.optBoolean("d"), it.optLong("a"), it.optBoolean("p"), it.optLong("r")) } }; return list }
    fun add(t: String, todo: Boolean = false): Note { all(); val n = Note(id(), t.trim(), todo, false, System.currentTimeMillis(), false, 0); onMain { list.add(0, n); write() }; return n }
    fun save(n: Note) { n.at = System.currentTimeMillis(); onMain { write() } }
    fun drop(n: Note) { list.remove(n); write() }
    private fun write() { val s = jarr(list.map { it.json() }).toString(); bg.launch(Dispatchers.IO) { synchronized(this@Notes) { f.parentFile?.mkdirs(); f.writeText(s) } } }
}

/** Teams: members with a role, a character, a harness and a memory; one goal, one shared folder, routines and an optional limit. */
object Teams {
    class Member(var name: String, var hand: String, var role: String, var character: String, var memory: String, var good: Int = 0, var bad: Int = 0) { fun json() = json("name" to name, "hand" to hand, "role" to role, "character" to character, "memory" to memory, "good" to good, "bad" to bad) }
    class Team(val id: String, var name: String, var about: String, var project: String, val members: MutableList<Member>, var limit: Int = 0) { fun json() = json("id" to id, "name" to name, "about" to about, "project" to project, "members" to jarr(members.map { it.json() }), "limit" to limit) }
    val list = mutableStateListOf<Team>().also { l -> l += rows("teams").map { j -> Team(j.optString("id"), j.optString("name"), j.optString("about"), j.optString("project"), j.optJSONArray("members").objects().map { Member(it.optString("name"), it.optString("hand"), it.optString("role"), it.optString("character"), it.optString("memory"), it.optInt("good"), it.optInt("bad")) }.toMutableList(), j.optInt("limit")) } }
    fun find(id: String) = list.firstOrNull { it.id == id }
    fun save() { Prefs.raw("teams", jarr(list.map { it.json() }).toString()); if (list.isNotEmpty()) { val l = list.toList(); list.clear(); list += l } }
    fun new(name: String, about: String, members: List<Member>): Team { val i = id(); val t = Team(i, name, about, "/root/arin-projects/team-" + name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { i }, members.toMutableList()); list += t; save(); return t }
    val ready = listOf(
        Triple("App builders", "They make small apps and web pages together.", listOf(Member("Builder", "claude", "writes the code", "calm and thorough", ""), Member("Designer", "agy", "screens, colours and words", "likes simple, friendly pages", ""), Member("Checker", "codex", "tests and finds mistakes", "strict but fair", ""))),
        Triple("Fix-it team", "They find out why something is broken and mend it.", listOf(Member("Finder", "codex", "finds the cause", "asks why three times", ""), Member("Fixer", "opencode", "makes the smallest fix", "quick and careful", ""), Member("Tester", "dsh", "tries odd cases", "never takes it on trust", ""))),
        Triple("Writers", "They write texts together.", listOf(Member("Writer", "claude", "writes the first draft", "warm and plain", ""), Member("Editor", "codex", "makes it shorter and clearer", "cuts every needless word", ""))))
    /** Thumbs up or down: the lesson goes into the memory of the members who did the work. */
    fun thumb(c: Chat, m: Msg, good: Boolean, why: String = "") {
        val t = find(c.team) ?: return; val who = m.lanes.map { it.who }.toSet()
        t.members.filter { it.name in who || who.isEmpty() }.forEach { x -> if (good) x.good++ else { x.bad++; if (why.isNotBlank()) x.memory = (x.memory + "; " + why.trim()).trim(';', ' ').takeLast(700) } }
        save(); Nav.say(if (good) "Noted" else "They will remember it")
    }
    /** Lets the brain put a team together from one sentence. */
    suspend fun make(wish: String): Team {
        val s = Engine.think("Put together a small team of AI agents for this wish: $wish\nAnswer with JSON only: {\"name\":\"\",\"about\":\"one sentence\",\"members\":[{\"name\":\"one word\",\"hand\":\"claude|codex|opencode|dsh|agy\",\"role\":\"\",\"character\":\"\"}]} with 2 to 5 members. claude is best at big builds, codex at precise fixes and checks, opencode at quick simple changes, dsh at tests, agy at screens and web pages.", max = 1200)
        val j = JSONObject(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1))
        return withContext(Dispatchers.Main) { new(j.optString("name", "Team"), j.optString("about"), j.optJSONArray("members").objects().map { Member(it.optString("name"), it.optString("hand").takeIf { h -> h in Hands.ids } ?: "claude", it.optString("role"), it.optString("character"), "") }) }
    }
}

/** Skills: short instructions for one kind of work. They only go to the AI when they are on and the message is about them, so they cost little. */
object Skills {
    class Skill(val id: String, var name: String, var about: String, var text: String, var on: Boolean, val from: String) { fun json() = json("id" to id, "name" to name, "about" to about, "text" to text, "on" to on, "from" to from) }
    val list = mutableStateListOf<Skill>().also { l ->
        l += rows("skills").map { Skill(it.optString("id"), it.optString("name"), it.optString("about"), it.optString("text"), it.optBoolean("on"), it.optString("from")) }
        ready.forEach { r -> if (l.none { it.id == r.id }) l += r }
    }
    private val ready get() = listOf(
        Skill("web-page", "Good web pages", "web page, website, html, css, landing page", "Make pages that work on a 360 px wide phone first. One clear main action per page. Text contrast at least 4.5 to 1, touch targets at least 44 px. Real words, no filler text. No needless libraries. Look at the page in a browser or check its HTML before you say it is done.", false, "Arin"),
        Skill("android-app", "Android apps", "android, apk, kotlin, compose, gradle", "Kotlin and Jetpack Compose unless the project does it differently. Handle rotation, dark mode, back and the keyboard. Ask for a permission only when it is needed, and work without it. Build before you say it is done, and fix every warning you caused.", false, "Arin"),
        Skill("bug-hunt", "Finding a bug", "bug, crash, error, broken, does not work, fix", "First make it happen again and write down how. Read the error to its end. Find the cause before changing anything, and say it in one sentence. Make the smallest change that removes the cause. Add or run a test that fails without the fix.", false, "Arin"),
        Skill("clear-writing", "Clear writing", "write, text, letter, email, article, translate", "Short sentences, plain words, active voice. The most important thing first. No empty phrases. Keep the writer's own voice. Numbers and names exactly as given.", false, "Arin"),
        Skill("data", "Working with data", "csv, excel, table, chart, data, numbers", "Look at the first rows and the types before computing. Never estimate a figure: compute it with code and show the code. Name how many rows were left out and why. Give the answer in one sentence, then the table.", false, "Arin"),
        Skill("safe-git", "Careful with Git", "git, commit, branch, merge, push", "Look at git status first. Small commits with a message that says why. Never rewrite pushed history. Say which branch you are on.", false, "Arin"))
    fun on() = list.filter { it.on }
    fun save() { Prefs.raw("skills", jarr(list.map { it.json() }).toString()); val l = list.toList(); list.clear(); list += l }
    fun add(name: String, about: String, text: String, from: String = "you") { list += Skill(id(), name, about, text, true, from); save() }
    /** The skills this message is about. A name written as @skill always counts. */
    fun text(msg: String): String {
        val low = msg.lowercase()
        val hit = on().filter { s -> s.about.split(',').any { w -> w.isNotBlank() && low.contains(w.trim().lowercase()) } || low.contains(s.name.lowercase()) }.take(3)
        return if (hit.isEmpty()) "" else "\n\n" + hit.joinToString("\n\n") { "SKILL: ${it.name}\n${it.text.take(3000)}" }
    }
    /** Reads a skill in the common SKILL.md form: a head with name and description, then the text. */
    fun read(md: String, from: String): Skill? {
        val m = Regex("^---\\s*\\n([\\s\\S]*?)\\n---\\s*\\n([\\s\\S]*)$").find(md.replace("\r", "").trimStart())
        val head = m?.groupValues?.get(1).orEmpty(); val body = m?.groupValues?.get(2) ?: md
        fun word(k: String) = Regex("(?m)^$k:\\s*(.*)$").find(head)?.groupValues?.get(1)?.trim()?.trim('"', '\'').orEmpty()
        val n = word("name").ifBlank { Regex("(?m)^#\\s+(.+)$").find(md)?.groupValues?.get(1).orEmpty() }
        return if (n.isBlank() || body.isBlank()) null else Skill(id(), n, word("description").ifBlank { n }.take(400), body.trim(), true, from)
    }
    /** Finds SKILL.md files in a public GitHub repository. */
    suspend fun fromGitHub(repo: String): List<Skill> = withContext(Dispatchers.IO) {
        val r = Regex("github\\.com/([^/\\s]+/[^/\\s#?]+)").find(repo)?.groupValues?.get(1)?.removeSuffix(".git") ?: repo.trim().trim('/')
        fun get(u: String) = java.net.URL(u).openConnection().apply { setRequestProperty("User-Agent", "Arin"); connectTimeout = 15000; readTimeout = 30000 }.getInputStream().use { it.readBytes().decodeToString() }
        val b = JSONObject(get("https://api.github.com/repos/$r")).optString("default_branch", "main")
        JSONObject(get("https://api.github.com/repos/$r/git/trees/$b?recursive=1")).optJSONArray("tree").objects().map { it.optString("path") }.filter { it.endsWith("SKILL.md") }.take(60).mapNotNull { p -> runCatching { read(get("https://raw.githubusercontent.com/$r/$b/" + p.replace(" ", "%20")), r) }.getOrNull() }
    }
}

/** Plugins: MCP servers. Arin's own saved ones count too. They reach a harness only in the lean and full saver levels. */
object Plugins {
    class Plug(val id: String, var name: String, var url: String, var command: String, var key: String, var on: Boolean) { fun json() = json("id" to id, "name" to name, "url" to url, "command" to command, "key" to key, "on" to on) }
    val list = mutableStateListOf<Plug>().also { l -> l += rows("plugins").map { Plug(it.optString("id"), it.optString("name"), it.optString("url"), it.optString("command"), it.optString("key"), it.optBoolean("on", true)) } }
    fun save() { Prefs.raw("plugins", jarr(list.map { it.json() }).toString()); val l = list.toList(); list.clear(); list += l }
    fun add(name: String, url: String, command: String, key: String) { list += Plug(id(), name.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').ifBlank { "plugin" }, url.trim(), command.trim(), key.trim(), true); save() }
    fun count() = list.count { it.on }.let { if (it == 0) "None on" else "$it on" }
    fun forHarness(): JSONObject? { val on = list.filter { it.on }; if (on.isEmpty()) return null
        return JSONObject().apply { on.forEach { p -> put(p.name, if (p.url.isNotBlank()) json("type" to "http", "url" to p.url, "headers" to if (p.key.isBlank()) JSONObject() else json("Authorization" to "Bearer " + p.key)) else { val w = p.command.split(Regex("\\s+")); json("command" to w.first(), "args" to jarr(w.drop(1))) }) } } }
    val known = listOf(Triple("context7", "Up-to-date documentation of code libraries", "https://mcp.context7.com/mcp"), Triple("deepwiki", "Questions about public GitHub projects", "https://mcp.deepwiki.com/mcp"), Triple("huggingface", "Models and data sets on Hugging Face", "https://huggingface.co/mcp"), Triple("playwright", "A browser of its own for testing pages (runs in Linux)", "npx -y @playwright/mcp@latest --headless"), Triple("filesystem", "Read and write other folders (runs in Linux)", "npx -y @modelcontextprotocol/server-filesystem /root"), Triple("memory", "A small memory of facts (runs in Linux)", "npx -y @modelcontextprotocol/server-memory"))
}

/** Pictures from the camera and the APK of an installed app, as files for a chat. */
object Shots {
    fun camera(then: (android.net.Uri) -> Unit) = Nav.need(android.Manifest.permission.CAMERA) { ok ->
        if (!ok) return@need Nav.say("Allow the camera first")
        val f = File(File(Prefs.app.cacheDir, "exports").apply { mkdirs() }, "photo-${System.currentTimeMillis()}.jpg"); val u = androidx.core.content.FileProvider.getUriForFile(Prefs.app, Prefs.app.packageName + ".files", f)
        Nav.result(Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, u).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)) { if (f.length() > 0) then(u) }
    }
    suspend fun apk(c: Chat, pkg: String) { val src = Prefs.app.packageManager.getApplicationInfo(pkg, 0); val name = Prefs.app.packageManager.getApplicationLabel(src).toString().replace(Regex("[^\\w.-]+"), "_") + ".apk"; val f = File(File(Prefs.app.cacheDir, "exports").apply { mkdirs() }, name); withContext(Dispatchers.IO) { File(src.sourceDir).copyTo(f, true) }; Talk.bring(c, android.net.Uri.fromFile(f))?.let { c.draftFiles += it } }
}
