package com.arin.brain

import android.net.Uri
import androidx.compose.runtime.*
import com.arin.data.MemoryStore
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** One step of a harness: a command, an edit, a file it read. */
class Step(val id: String, val kind: String, title: String) {
    var title by mutableStateOf(title); var state by mutableStateOf("run"); var code by mutableStateOf<Int?>(null); var out by mutableStateOf(""); var diff by mutableStateOf(""); var secs by mutableStateOf(0.0); val born = System.currentTimeMillis()
    fun json() = json("id" to id, "k" to kind, "t" to title, "s" to state, "c" to code, "o" to out.take(6000), "d" to diff.take(20000), "x" to secs)
    companion object { fun of(j: JSONObject) = Step(j.optString("id"), j.optString("k"), j.optString("t")).apply { state = j.optString("s"); code = if (j.has("c")) j.optInt("c") else null; out = j.optString("o"); diff = j.optString("d"); secs = j.optDouble("x", 0.0) } }
}

/** A piece of a chat with one harness, in the order it came: its words, its thoughts, or a step. */
class Bit(val kind: String, text: String = "", val step: Step? = null) { var text by mutableStateOf(text) }

/** One harness at work on one job. */
class Lane(val n: Int) {
    var hand by mutableStateOf(""); var who by mutableStateOf(""); var state by mutableStateOf("working"); var note by mutableStateOf(""); var job by mutableStateOf(""); var login by mutableStateOf(false); var model by mutableStateOf("")
    var secs by mutableStateOf(0.0); var files by mutableStateOf(0); var tests by mutableStateOf(""); var pass by mutableStateOf<Boolean?>(null); var said by mutableStateOf(""); var thought by mutableStateOf(""); val steps = mutableStateListOf<Step>()
    fun json() = json("n" to n, "h" to hand, "w" to who, "s" to state, "t" to note, "j" to job, "l" to login, "m" to model, "x" to secs, "f" to files, "e" to tests, "p" to pass, "d" to said.take(12000), "st" to jarr(steps.map { it.json() }))
    companion object { fun of(j: JSONObject) = Lane(j.optInt("n")).apply { hand = j.optString("h"); who = j.optString("w"); state = j.optString("s"); note = j.optString("t"); job = j.optString("j"); login = j.optBoolean("l"); model = j.optString("m"); secs = j.optDouble("x", 0.0); files = j.optInt("f"); tests = j.optString("e"); pass = if (j.has("p")) j.optBoolean("p") else null; said = j.optString("d"); steps += j.optJSONArray("st").objects().map(Step::of) } }
}

/** A question the engine waits for: may it run a command, take a change, or which of two answers. */
class Quest(val id: String, val kind: String, val title: String, val ref: String, val options: List<String>, val body: String) {
    /** "Codex wants to run a command": the command itself is the title. */
    fun wish() = body.lineSequence().first().ifBlank { "A harness" } + if (title.startsWith("Edit ")) " wants to change files" else " wants to run a command"
    var answer by mutableStateOf("")
    fun json() = json("id" to id, "k" to kind, "t" to title, "r" to ref, "o" to jarr(options), "b" to body.take(3000), "a" to answer)
    companion object { fun of(j: JSONObject) = Quest(j.optString("id"), j.optString("k"), j.optString("t"), j.optString("r"), j.optJSONArray("o").strings(), j.optString("b")).apply { answer = j.optString("a") } }
}

class FileIn(val name: String, val path: String, val mime: String, val size: Long) {
    val image get() = mime.startsWith("image/")
    fun json() = json("n" to name, "p" to path, "m" to mime, "s" to size)
    companion object { fun of(j: JSONObject) = FileIn(j.optString("n"), j.optString("p"), j.optString("m"), j.optLong("s")) }
}

class Msg(val id: String, val mine: Boolean, text: String = "", val at: Long = System.currentTimeMillis()) {
    var text by mutableStateOf(text); var state by mutableStateOf("done"); var by by mutableStateOf(""); var way by mutableStateOf("")
    val files = mutableStateListOf<FileIn>(); val lanes = mutableStateListOf<Lane>(); val plan = mutableStateListOf<Pair<String, String>>(); val notes = mutableStateListOf<String>(); val quests = mutableStateListOf<Quest>()
    var pick by mutableStateOf(""); var why by mutableStateOf(""); val tries = mutableStateListOf<String>(); val changed = mutableStateListOf<Pair<String, String>>(); var from by mutableStateOf(""); var to by mutableStateOf(""); var undone by mutableStateOf(false)
    var tests by mutableStateOf(""); var pass by mutableStateOf<Boolean?>(null); var testOut by mutableStateOf(""); var secs by mutableStateOf(0.0); var thought by mutableStateOf(""); var use by mutableStateOf<JSONObject?>(null); var clear by mutableStateOf(false)
    val flow = mutableStateListOf<Bit>() // with one harness: everything in the order it happened
    var said by mutableStateOf("") // what the brain said before it gave out work
    var end by mutableStateOf("") // the summary Arin itself adds when the AI wrote none
    /** The answer with its summary: what is copied, read aloud, exported and kept. */
    val full get() = if (end.isBlank()) text else (text.trimEnd() + "\n\n" + end).trim()
    fun lane(n: Int) = lanes.firstOrNull { it.n == n } ?: Lane(n).also { lanes += it }
    fun json() = json("id" to id, "m" to mine, "t" to text, "a" to at, "s" to state, "b" to by, "w" to way, "f" to jarr(files.map { it.json() }), "l" to jarr(lanes.map { it.json() }), "pl" to jarr(plan.map { jarr(listOf(it.first, it.second)) }), "no" to jarr(notes), "q" to jarr(quests.map { it.json() }),
        "pi" to pick, "wy" to why, "tr" to jarr(tries), "ch" to jarr(changed.map { jarr(listOf(it.first, it.second)) }), "fr" to from, "to" to to, "un" to undone, "te" to tests, "pa" to pass, "x" to secs, "u" to use, "sa" to said, "en" to end, "fl" to jarr(flow.map { b -> jarr(listOf(b.kind, b.step?.id ?: b.text.take(20000))) }))
    companion object {
        private fun pairs(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONArray(it)?.let { r -> r.optString(0) to r.optString(1) } }
        fun of(j: JSONObject) = Msg(j.optString("id"), j.optBoolean("m"), j.optString("t"), j.optLong("a")).apply {
            state = j.optString("s", "done"); by = j.optString("b"); way = j.optString("w"); files += j.optJSONArray("f").objects().map(FileIn::of); lanes += j.optJSONArray("l").objects().map(Lane::of); plan += pairs(j.optJSONArray("pl")); notes += j.optJSONArray("no").strings(); quests += j.optJSONArray("q").objects().map(Quest::of)
            pick = j.optString("pi"); why = j.optString("wy"); tries += j.optJSONArray("tr").strings(); changed += pairs(j.optJSONArray("ch")); from = j.optString("fr"); to = j.optString("to"); undone = j.optBoolean("un"); tests = j.optString("te"); pass = if (j.has("pa")) j.optBoolean("pa") else null; secs = j.optDouble("x", 0.0); use = j.optJSONObject("u"); end = j.optString("en"); said = j.optString("sa")
            val steps = lanes.flatMap { it.steps }.associateBy { it.id }; flow += pairs(j.optJSONArray("fl")).mapNotNull { (k, t) -> if (k == "step") steps[t]?.let { Bit(k, step = it) } else Bit(k, t) }
        }
    }
}

class Queued(val text: String, val files: List<FileIn>)

/** One chat of the new look. Nothing in it is shared with another chat. */
class Chat(val id: String) {
    var title by mutableStateOf("New chat"); var project by mutableStateOf(""); var pinned by mutableStateOf(false); var archived by mutableStateOf(false); var at by mutableStateOf(System.currentTimeMillis()); var team by mutableStateOf(""); var unread by mutableStateOf(false)
    var way by mutableStateOf(Prefs.way); var hand by mutableStateOf(Prefs.hand); var share by mutableStateOf(Prefs.share); var draft by mutableStateOf(""); val draftFiles = mutableStateListOf<FileIn>()
    val msgs = mutableStateListOf<Msg>(); val queue = mutableStateListOf<Queued>(); var busy by mutableStateOf(false); var from = 0; var since by mutableStateOf(0L); var loaded = false; var named = false; var temp by mutableStateOf(false)
    var job: Job? = null
    val last get() = msgs.lastOrNull { !it.mine }
    val waiting get() = msgs.lastOrNull()?.quests?.firstOrNull { it.answer.isEmpty() }
    /** The folder the harnesses work in, as Linux sees it. */
    val folder get() = project.ifBlank { "/root/.arin/brain/chats/${id}/work" }
    val label get() = when (way) { "all" -> if (share == "split") "All at once, split" else "All at once"; "one" -> Hands.name(hand); "mission" -> "Mission"; "review" -> "Design review"; "team" -> Teams.find(team)?.name ?: "Team"; else -> "One Brain" }
    fun head() = json("id" to id, "title" to title, "project" to project, "pinned" to pinned, "archived" to archived, "at" to at, "team" to team, "way" to way, "hand" to hand, "share" to share, "draft" to draft, "busy" to busy, "from" to from, "since" to since, "named" to named, "unread" to unread)
}

/** The harnesses as the app shows them. */
object Hands {
    val all = listOf("claude" to "Claude Code", "codex" to "Codex", "opencode" to "OpenCode", "dsh" to "DeepSeek Harness", "agy" to "Antigravity")
    val ids = all.map { it.first }
    fun name(h: String) = all.firstOrNull { it.first == h }?.second ?: "Arin"
    fun short(h: String) = when (h) { "claude" -> "Claude"; "dsh" -> "DeepSeek"; else -> name(h) }
    class Info(val id: String, val installed: Boolean, val version: String, val tested: String, val size: String, val good: String, val login: String, val loggedIn: Boolean)
    val info = mutableStateMapOf<String, Info>()
    var log by mutableStateOf(""); var installing by mutableStateOf(""); val waiting = mutableStateListOf<String>(); var failed by mutableStateOf("")
    val on get() = ids.filter { !Prefs.isOff(it) }
    fun installed(h: String) = info[h]?.installed ?: Prefs.raw("has_$h").isNotEmpty()

    suspend fun refresh() {
        if (!Engine.linuxReady()) return
        val rows = Engine.call("hands").optJSONArray("hands").objects()
        withContext(Dispatchers.Main) { rows.forEach { j -> val i = Info(j.optString("id"), j.optBoolean("installed"), j.optString("version"), j.optString("tested"), j.optString("size"), j.optString("good"), j.optString("login"), j.optBoolean("loggedIn")); info[i.id] = i; Prefs.raw("has_" + i.id, if (i.installed) "1" else "") } }
    }

    /** Arin's own Linux, installed by Arin's own code, with Arin's own progress card, which goes away at the end. */
    suspend fun linux(say: (String) -> Unit = {}) {
        if (Engine.linuxReady()) return
        val card = com.arin.selffix.InstallProgress
        withContext(Dispatchers.Main) { card.begin(Prefs.app, "Installing Arin's Linux") }
        try { com.arin.terminal.Linux.install(Prefs.app) { l -> card.onLine(l); say(l.trim().lines().last().take(140)) } }
        finally { withContext(NonCancellable + Dispatchers.Main) { delay(300); card.end() } }
        if (!Engine.linuxReady()) throw BrainError("Linux could not be installed. Look at Arin's settings, Linux, for the reason.")
    }

    /** The harness this chat is with is put in by itself when it isn't there yet. */
    suspend fun ready(h: String, m: Msg) {
        runCatching { refresh() }
        if (installed(h)) return
        failed = ""; install(h)
        while (true) {
            delay(400)
            if (installed(h) && installing != h) break
            if (failed.isNotEmpty() && installing != h && h !in waiting) throw BrainError(failed)
            m.lane(0).let { it.hand = h; it.who = name(h); it.note = "Installing it once. " + log }
        }
        m.lanes.removeAll { it.n == 0 }
    }

    /** Installs one after another; Linux is installed first if it's missing. */
    fun install(h: String, newest: Boolean = false) {
        if (installing.isNotEmpty()) { if (h != installing && h !in waiting) waiting += h; return }
        installing = h; log = "Starting"; failed = ""
        bg.launch(Dispatchers.IO) {
            BrainService.hold("install")
            try {
                if (!Engine.linuxReady()) say("Installing Arin's Linux first")
                linux(::say)
                var from = Engine.call("install", json("hand" to h, "newest" to newest)).optInt("from")
                while (true) {
                    val r = Engine.call("events", json("chat" to "_install", "from" to from, "wait" to 20)); from = r.optInt("next", from)
                    var end = false
                    r.optJSONArray("events").objects().forEach { e -> when (e.optString("t")) { "log" -> say(e.optString("d")); "failed" -> throw BrainError(e.optString("d")); "installed" -> end = true } }
                    if (end) break
                }
                refresh(); say(""); Nav.say("${name(h)} is ready")
            } catch (e: Throwable) { onMain { failed = "${name(h)}: ${e.message ?: "it could not be installed"}" } }
            finally { withContext(NonCancellable + Dispatchers.Main) { installing = ""; BrainService.release("install"); waiting.removeFirstOrNull()?.let { install(it) } } }
        }
    }
    private fun say(s: String) { onMain { log = s } }
    fun remove(h: String) { bg.launch(Dispatchers.IO) { runCatching { Engine.call("remove", json("hand" to h)); refresh() }.onFailure { Nav.say(it.message ?: "It could not be removed") } } }
}

/** All chats of the new look: kept on the phone, running on the engine. */
object Talk {
    val chats = mutableStateListOf<Chat>()
    var now by mutableStateOf(Chat(newId()))
    private var ready = false
    private val dir get() = File(Prefs.app.filesDir, "brain/chats").apply { mkdirs() }
    private fun newId() = "c" + UUID.randomUUID().toString().replace("-", "").take(12)
    val working get() = chats.filter { it.busy }

    fun load() {
        if (ready) return
        ready = true
        val rows = runCatching { JSONArray(File(dir, "index.json").readText()) }.getOrNull().objects()
        chats += rows.map { j -> Chat(j.optString("id")).apply {
            title = j.optString("title"); project = j.optString("project"); pinned = j.optBoolean("pinned"); archived = j.optBoolean("archived"); at = j.optLong("at"); team = j.optString("team"); way = j.optString("way", "brain"); hand = j.optString("hand", "claude"); share = j.optString("share", "same"); draft = j.optString("draft"); from = j.optInt("from"); since = j.optLong("since"); named = j.optBoolean("named"); unread = j.optBoolean("unread")
            if (j.optBoolean("busy")) { busy = true; open(this); job = follow(this, this.last ?: Msg("x", false)) }
        } }
        onMain { sort() }
    }

    fun open(c: Chat) {
        if (c.loaded) return
        c.loaded = true
        c.msgs += runCatching { JSONArray(File(dir, c.id + ".json").readText()) }.getOrNull().objects().map(Msg::of)
    }

    private fun sort() { val s = chats.sortedWith(compareByDescending<Chat> { it.pinned }.thenByDescending { it.at }); if (s != chats.toList()) { chats.clear(); chats += s } }

    private val saving = HashMap<String, Job>()
    fun save(c: Chat) {
        if (c.temp) return
        saving[c.id]?.cancel()
        saving[c.id] = bg.launch(Dispatchers.Main) { delay(900); write(c) }
    }
    private fun write(c: Chat) {
        if (c.temp || !c.loaded) return
        val body = jarr(c.msgs.map { it.json() }).toString(); val index = jarr(chats.filter { !it.temp }.map { it.head() }).toString()
        bg.launch(Dispatchers.IO) { synchronized(this@Talk) { put(File(dir, c.id + ".json"), body); put(File(dir, "index.json"), index) } }
    }
    private fun put(f: File, s: String) { val t = File(f.path + ".tmp"); t.writeText(s); t.renameTo(f) }
    fun saveAll() { if (ready) { chats.filter { it.loaded && (it.busy || it === now) }.forEach(::write) } }
    fun saveIndex() { val s = jarr(chats.filter { !it.temp }.map { it.head() }).toString(); bg.launch(Dispatchers.IO) { synchronized(this@Talk) { put(File(dir, "index.json"), s) } } }

    fun new(project: String = now.project, temp: Boolean = false): Chat { now = Chat(newId()).also { it.project = project; it.loaded = true; it.temp = temp }; return now }
    fun show(c: Chat) { open(c); now = c; c.unread = false; Nav.go("chat"); saveIndex() }
    fun find(id: String) = chats.firstOrNull { it.id == id }
    fun delete(c: Chat) {
        c.job?.cancel(); chats.remove(c); if (now === c) new("")
        File(dir, c.id + ".json").delete(); saveIndex()
        bg.launch(Dispatchers.IO) { if (Engine.linuxReady()) runCatching { Engine.call("forget", json("chat" to c.id)) } }
    }
    fun branch(c: Chat, upTo: Msg? = null): Chat {
        val n = Chat(newId()).apply { loaded = true; named = true; title = c.title + " (copy)"; project = c.project; way = c.way; hand = c.hand; share = c.share; team = c.team }
        for (m in c.msgs) { n.msgs += Msg.of(JSONObject(m.json().toString())); if (m === upTo) break }
        chats.add(0, n); now = n; write(n); return n
    }

    // ---------------------------------------------------------------- sending

    /** The owner tapped Send. While work goes on: a word to the harnesses at work, or the next message in the row. */
    fun send(c: Chat, text: String, files: List<FileIn> = emptyList(), queue: Boolean = false) {
        if (text.isBlank() && files.isEmpty()) return
        if (Slash.run(c, text)) return
        if (c.busy) {
            if (queue || !Prefs.steer || files.isNotEmpty()) c.queue += Queued(text, files) else steer(c, text)
            return
        }
        go(c, text, files)
    }

    private fun steer(c: Chat, text: String) {
        bg.launch(Dispatchers.IO) {
            val n = runCatching { Engine.call("steer", json("chat" to c.id, "text" to text)).optInt("reached") }.getOrDefault(0)
            if (n == 0) withContext(Dispatchers.Main) { c.queue += Queued(text, emptyList()); Nav.say("It's next in the row") }
        }
    }

    fun go(c: Chat, text: String, files: List<FileIn> = emptyList(), show: Boolean = true) {
        open(c)
        if (c !in chats) chats.add(0, c)
        c.at = System.currentTimeMillis(); c.since = c.at; c.archived = false; sort()
        if (show) c.msgs += Msg(newId(), true, text).also { it.files += files }
        val m = Msg(newId(), false).apply { state = "working"; way = c.way; by = c.label }
        c.msgs += m; c.busy = true
        if (!c.named) { c.named = true; c.title = title(text, files) }
        BrainService.hold(c.id)
        c.job = bg.launch(Dispatchers.Main) {
            try {
                val words = text + if (Engine.linuxReady()) "" else seen(m, files)
                val pics = if (Engine.linuxReady()) seen(m, attached(c, files)) else ""
                m.lanes.removeAll { it.n == 0 }
                if (!Engine.linuxReady()) plain(c, m, words, files)
                else {
                    if (c.way == "one" && c.hand in Hands.ids) Hands.ready(c.hand, m)
                    else if (c.way != "one" && Hands.on.isNotEmpty() && Hands.on.none(Hands::installed)) Hands.ready(Hands.on.first(), m)
                    val body = withContext(Dispatchers.IO) { Engine.find(Engine.apis()); request(c, text, files, pics) }
                    c.from = Engine.call("run", body).optInt("from"); save(c)
                    follow(c, m).join()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) { m.text = e.message ?: "It didn't work."; m.state = "failed"; done(c, m) }
        }
        save(c)
    }

    private fun title(text: String, files: List<FileIn>) = text.trim().lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.trimEnd('.', '?', '!')?.let { if (it.length > 46) it.take(46).substringBeforeLast(' ') + "…" else it } ?: files.firstOrNull()?.name ?: "New chat"

    /**
     * Pictures for a model that can't see: Arin's own reader ([com.arin.selffix.VisionBridge]) reads them on the phone, and the
     * words go along. The picture is still sent too, for a model that can see after all. Videos are read for every model.
     */
    /** The files of this message, and the last pictures of the chat: "build it" after a picture means that picture. */
    private fun attached(c: Chat, files: List<FileIn>): List<FileIn> = (files + c.msgs.filter { it.mine }.flatMap { it.files.toList() }.filter { it.image }.takeLast(3).reversed()).distinctBy { it.path }.filter { File(it.path).exists() }

    private suspend fun seen(m: Msg, files: List<FileIn>): String {
        val (_, model) = Engine.brain(); val kind = com.arin.llm.Provider.Custom
        val look = files.map { com.arin.data.Attachment(it.name, kind = if (it.image) com.arin.data.Attachment.IMAGE else com.arin.data.Attachment.TEXT, path = it.path, mime = it.mime, size = it.size) }
            .filter { a -> com.arin.selffix.VisionBridge.isVideo(a) || a.kind == com.arin.data.Attachment.IMAGE && Prefs.brainLogin.isEmpty() && !com.arin.selffix.VisionBridge.canSee(kind, model) }
        if (look.isEmpty()) return ""
        return runCatching { com.arin.selffix.VisionBridge.prepareFiles(Prefs.app, kind, model, look) { s -> bg.launch(Dispatchers.Main) { if (m.state == "working") m.lane(0).let { it.hand = "arin"; it.who = "Arin"; it.note = s } } }.second }.getOrDefault("")
    }

    /** Without Linux only the brain can answer: a straight answer from the owner's API. */
    private suspend fun plain(c: Chat, m: Msg, text: String, files: List<FileIn>) {
        val turns = c.msgs.dropLast(2).filter { it.text.isNotBlank() }.takeLast(16).map { it.mine to it.text.take(6000) }
        val pics = withContext(Dispatchers.IO) { files.filter { it.image }.mapNotNull { Pics.small(File(it.path)) } }
        val words = files.filter { !it.image }.joinToString("\n\n") { f -> "FILE ${f.name}\n" + runCatching { File(f.path).readText().take(60_000) }.getOrDefault("") }
        val sys = "You are Arin, the assistant in the owner's Android app. Answer clearly, and as fully as the question needs." + standing()
        val buf = StringBuilder(); var shown = 0L
        Engine.think(listOf(text, words).filter { it.isNotBlank() }.joinToString("\n\n"), sys, 8000, { s -> synchronized(buf) { buf.append(s) }; val t = System.currentTimeMillis(); if (t - shown > 60) { shown = t; val now = synchronized(buf) { buf.toString() }; onMain { if (m.state == "working") m.text = now } } }, turns, pics).also { m.text = it }
        m.state = "done"; done(c, m)
    }

    private fun standing(): String {
        val s = com.arin.data.Settings(Prefs.app)
        val said = listOf(if (Prefs.contextOn) Prefs.context else "", s.aboutYou.takeIf { it.isNotBlank() }?.let { "About the owner: $it" }.orEmpty(), s.howToAnswer).filter { it.isNotBlank() }
        val own = if (Prefs.stemHint) said + "The app shows formulas written as \$…\$ or \$\$…\$\$ and diagrams in ```mermaid blocks. Use them where they help." else said
        return if (own.isEmpty()) "" else "\n\n" + own.joinToString("\n")
    }

    /** The same words the original Claude tab gives to Claude Code: the owner's own rules, and the tools once they are installed. */
    private fun ownRules(): String { val l = com.arin.terminal.Linux; return com.arin.selffix.TaskSummary.RULE + if (l.androidBuildReady(Prefs.app) || l.apkToolkitReady(Prefs.app)) l.TOOLS_NOTE else "" }

    /** Everything the engine needs to know for this message. */
    private fun request(c: Chat, text: String, files: List<FileIn>, more: String = ""): JSONObject {
        val s = com.arin.data.Settings(Prefs.app)
        val apis = Engine.apis(); val (api, model) = Engine.brain()
        val names = if (files.isEmpty()) "" else "\n(Attached, in the folder attached/: " + files.joinToString { it.name } + ")"
        val saver = when (Prefs.saver) { "auto" -> if (c.way == "one") "own" else "shared"; else -> Prefs.saver }
        val team = Teams.find(c.team).takeIf { c.way == "team" }
        val skills = Skills.text(text)
        val use = if (team != null) team.members.map { it.hand }.distinct() else Hands.on.filter(Hands::installed).ifEmpty { listOf("arin") }
        return json("chat" to c.id, "text" to (text + names + Made.hint(c, text)).trim(), "way" to c.way, "project" to c.project.ifBlank { null }, "use" to jarr(use), "hand" to c.hand, "share" to c.share, "saver" to saver, "look" to Prefs.second, "rules" to if (saver == "own" || saver == "full") ownRules() else null, "first" to Prefs.firstWins, "apply" to Prefs.apply, "ask" to Prefs.ask,
            "effort" to Prefs.effort.ifBlank { null }, "timeout" to Prefs.timeout * 60, "context" to (standing().trim() + skills + more).ifBlank { null }, "phone" to (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL),
            "facts" to if (Prefs.useFacts && s.memoryOn) jarr(MemoryStore(Prefs.app).list().filter { it.visibleIn(c.id) }.takeLast(24).map { it.text }) else null,
            "brain" to json("api" to api?.id, "model" to if (Prefs.brainLogin.isNotEmpty()) Prefs.raw("login_model_" + Prefs.brainLogin) else model, "login" to Prefs.brainLogin.ifBlank { null }),
            "apis" to jarr(apis.map { it.json() }), "hands" to JSONObject().apply { Hands.ids.forEach { h -> put(h, Prefs.handCfg(h)) } },
            "images" to jarr(files.filter { it.image }.mapNotNull { f -> Pics.small(File(f.path))?.let { (m, d) -> json("mime" to m, "data" to d) } }), "mcp" to Plugins.forHarness(), "persona" to team?.about?.ifBlank { null },
            "members" to team?.let { t -> jarr(t.members.map { it.json() }) }, "critics" to 3)
    }

    /** Follows the engine's events of one chat until its work is over. Works again after Arin was closed. */
    private fun follow(c: Chat, m: Msg): Job = bg.launch(Dispatchers.IO) {
        BrainService.hold(c.id)
        var misses = 0
        while (true) {
            val r = try { Engine.call("events", json("chat" to c.id, "from" to c.from, "wait" to 20)).also { misses = 0 } } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                if (++misses < 4) { delay(1500L * misses); continue }
                withContext(Dispatchers.Main) { if (m.text.isBlank()) m.text = "The engine stopped: " + (e.message ?: "no answer"); m.state = "failed"; done(c, m) }
                break
            }
            val ev = r.optJSONArray("events").objects(); var over = false
            withContext(Dispatchers.Main) {
                ev.forEach { e -> if (take(c, m, e)) over = true }
                c.from = r.optInt("next", c.from)
                if (!over && !r.optBoolean("busy") && ev.isEmpty()) { if (m.state == "working") { m.state = "stopped"; if (m.text.isBlank()) m.text = "This was cut off, because Android closed Arin's Linux. Send it again to go on." }; over = true; }
                if (over) done(c, m) else save(c)
            }
            if (over) break
        }
    }

    /** One event of the engine. Returns true at the end. */
    private fun take(c: Chat, m: Msg, e: JSONObject): Boolean {
        val n = e.optInt("n", -1); val d = e.optString("d")
        if (e.optString("t") in listOf("text", "think", "say", "step", "plan", "answer", "end")) m.notes.removeAll { it.startsWith("Waiting:") }  // the line to the API is back
        when (e.optString("t")) {
            "start" -> m.way = e.optString("way", m.way)
            "text" -> { if (m.clear) { m.text = ""; m.clear = false }; m.text += d }
            "said" -> { m.said = e.optString("text"); m.text = ""; m.clear = false }
            "think" -> if (n <= 0) m.thought = (m.thought + d).takeLast(6000) else if (m.way == "one") flow(m, "think", d) else m.lane(n).let { it.thought = (it.thought + d).takeLast(4000) }
            "say" -> { m.lane(n).let { it.said = (it.said + d).takeLast(14000) }; if (m.way == "one") flow(m, "text", d) }
            "plan" -> { m.plan.clear(); e.optJSONArray("jobs").objects().forEach { m.plan += it.optString("to") to it.optString("job") } }
            "all" -> { m.by = if (e.optString("share") == "split") "All at once, split" else if (e.optString("share") == "review") "Design review" else "All at once" }
            "lane" -> m.lane(n).apply {
                if (e.has("hand")) hand = e.optString("hand"); if (e.has("who")) who = e.optString("who"); if (e.has("state")) state = e.optString("state"); if (e.optString("note").isNotEmpty()) note = e.optString("note"); if (e.has("job")) job = e.optString("job")
                if (e.has("login")) login = e.optBoolean("login"); if (e.has("model")) model = e.optString("model"); if (e.has("secs")) secs = e.optDouble("secs"); if (e.has("files")) files = e.optInt("files"); if (e.has("text")) said = e.optString("text")
                if (state != "working") steps.forEach { if (it.state == "run") it.state = "ok" }
            }
            "step" -> m.lane(n).let { l ->
                if (l.note == "Starting") l.note = "At work"
                val id = e.optString("id"); val s = l.steps.firstOrNull { it.id == id } ?: Step(id, e.optString("kind"), e.optString("title")).also { l.steps += it; if (m.way == "one") m.flow += Bit("step", step = it) }
                if (e.optString("title").isNotEmpty()) s.title = e.optString("title"); if (e.has("state")) s.state = e.optString("state"); if (e.has("code") && !e.isNull("code")) s.code = e.optInt("code"); if (e.has("out")) s.out = e.optString("out"); if (e.has("diff")) s.diff = e.optString("diff"); if (e.has("secs")) s.secs = e.optDouble("secs")
            }
            "tests" -> { val t = "${e.optInt("ok")} of ${e.optInt("all")}"; if (n > 0 && m.lanes.any { it.n == n }) m.lane(n).apply { tests = t; pass = e.optBoolean("pass") }; m.tests = t; m.pass = e.optBoolean("pass"); m.testOut = e.optString("cmd") + "\n" + e.optString("out") }
            "pick" -> { m.pick = e.optString("hand"); m.why = e.optString("why"); m.tries.clear(); m.tries += e.optJSONArray("tries").objects().map { it.optString("hand") } }
            "applied" -> { if (e.optString("hand").isNotEmpty()) m.pick = e.optString("hand"); val x = e.optJSONArray("clash").strings(); if (x.isNotEmpty()) m.notes += "Settled where two parts met: " + x.joinToString() }
            "changed" -> { m.changed.clear(); e.optJSONArray("files")?.let { a -> for (i in 0 until a.length()) a.optJSONArray(i)?.let { r -> m.changed += r.optString(0) to r.optString(1) } }; m.from = e.optString("from"); m.to = e.optString("to"); m.undone = false }
            "ask" -> { m.quests += Quest(e.optString("id"), e.optString("kind"), e.optString("title"), e.optString("ref"), e.optJSONArray("options").strings(), e.optString("body")); BrainService.show(); BrainService.askOutside(c, m.quests.last()) }
            "asked" -> m.quests.firstOrNull { it.id == e.optString("id") }?.let { it.answer = e.optString("note").ifBlank { e.optString("answer", "no") }; BrainService.show() }
            "note" -> { if (d.startsWith("Waiting:")) m.notes.removeAll { it.startsWith("Waiting:") }; m.notes += d }
            "steer" -> m.notes += "You: $d"
            "missing" -> m.notes += "Not installed yet: " + e.optJSONArray("hands").strings().joinToString { Hands.name(it) }
            "undone" -> {}
            "total" -> m.use = e
            "answer" -> { val t = e.optString("text"); if (t.isNotBlank()) { m.text = t; m.flow.lastOrNull()?.let { b -> if (b.kind == "text" && t.trim().startsWith(b.text.trim())) m.flow.removeAt(m.flow.lastIndex) } }; m.state = if (e.optBoolean("ok")) "done" else if (m.text.isBlank() || m.notes.lastOrNull() == "Stopped.") "stopped" else "failed" }
            "end" -> { m.secs = e.optDouble("secs"); if (m.state == "working") m.state = if (e.optBoolean("ok")) "done" else "stopped"; return true }
        }
        return false
    }

    private fun flow(m: Msg, kind: String, d: String) {
        val l = m.flow.lastOrNull()
        if (l != null && l.kind == kind) l.text += d else if (d.isNotBlank()) m.flow += Bit(kind, d.trimStart())
    }

    private fun done(c: Chat, m: Msg) {
        Ending.close(m)
        m.lanes.forEach { if (it.state == "working") it.state = "stopped" }
        m.quests.forEach { if (it.answer.isEmpty()) it.answer = "stopped" }
        c.busy = false; c.at = System.currentTimeMillis()
        if (now !== c || !com.arin.ArinApp.inForeground) { c.unread = true; if (Prefs.alerts) BrainService.finished(c, m) }
        if (Prefs.readAloud && now === c && m.state == "done") Reader.speak(m.id, m.full)
        Made.hand(c, m) { write(c) }
        write(c); BrainService.release(c.id); sort(); ChatsWidget.refresh()
        if (m.state == "done" || m.state == "failed") c.queue.removeFirstOrNull()?.let { go(c, it.text, it.files) }
    }

    fun stop(c: Chat, n: Int = 0) {
        val m = c.last
        if (!Engine.linuxReady()) { c.job?.cancel(); if (m != null) { m.state = "stopped"; done(c, m) }; return }
        bg.launch(Dispatchers.IO) { runCatching { Engine.call("stop", json("chat" to c.id, "n" to if (n > 0) n else null)) }.onFailure { withContext(Dispatchers.Main) { c.job?.cancel(); if (m != null && m.state == "working") { m.state = "stopped"; done(c, m) } } } }
    }
    fun enough(c: Chat) { bg.launch(Dispatchers.IO) { runCatching { Engine.call("enough", json("chat" to c.id)) } } }
    fun answer(c: Chat, q: Quest, a: String, note: String = "") { q.answer = note.ifBlank { a }; bg.launch(Dispatchers.IO) { runCatching { Engine.call("answer", json("chat" to c.id, "id" to q.id, "answer" to a, "note" to note)) }.onFailure { Nav.say(it.message ?: "No answer") } } }
    fun undo(c: Chat, m: Msg) { bg.launch(Dispatchers.IO) { runCatching { Engine.call("undo", json("chat" to c.id, "project" to c.project.ifBlank { null }, "to" to if (m.undone) m.to else m.from)) }.onSuccess { onMain { m.undone = !m.undone; save(c); Nav.say(if (m.undone) "Taken back" else "Back again") } }.onFailure { Nav.say(it.message ?: "It could not be undone") } } }
    fun use(c: Chat, m: Msg, h: String) { bg.launch(Dispatchers.IO) { runCatching { Engine.call("pick", json("chat" to c.id, "hand" to h, "project" to c.project.ifBlank { null })) }.onSuccess { r -> onMain { m.pick = h; m.why = "You picked it."; m.changed.clear(); m.changed += r.optJSONArray("files").let { a -> if (a == null) emptyList() else (0 until a.length()).map { i -> a.optJSONArray(i)?.let { x -> x.optString(0) to x.optString(1) } ?: ("" to a.optString(i)) } }; save(c); Nav.say("${Hands.name(h)}'s result is in your project now") } }.onFailure { Nav.say(it.message ?: "That result is gone") } } }
    fun again(c: Chat) { if (c.busy) return; val i = c.msgs.indexOfLast { it.mine }; if (i < 0) return; val q = c.msgs[i]; while (c.msgs.size > i + 1) c.msgs.removeAt(c.msgs.lastIndex); go(c, q.text, q.files.toList(), show = false) }

    // ---------------------------------------------------------------- files put into a chat

    /** Copies a file into the chat's own folder, where every harness can open it. Documents also get their plain text next to them. */
    suspend fun bring(c: Chat, uri: Uri): FileIn? = withContext(Dispatchers.IO) {
        runCatching {
            val r = Prefs.app.contentResolver
            var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
            runCatching { r.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { q -> if (q.moveToFirst()) name = q.getString(0) ?: name } }
            name = name.replace(Regex("[\\\\/:*?\"<>|\\n]"), "_").takeLast(120)
            val mime = r.getType(uri) ?: android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
            val d = (if (Engine.linuxReady()) Engine.file(c.folder + "/attached") else File(Prefs.app.filesDir, "brain/attached/${c.id}")).apply { mkdirs() }
            val f = generateSequence(0) { it + 1 }.map { File(d, if (it == 0) name else name.substringBeforeLast('.') + "-$it" + name.substringAfterLast('.', "").let { x -> if (x.isEmpty() || x == name) "" else ".$x" }) }.first { !it.exists() }
            r.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it, 1 shl 16) } }
            if (Regex("(?i)\\.(pdf|docx?|xlsx?|pptx?|odt|rtf|epub)$").containsMatchIn(f.name)) runCatching {
                val a = com.arin.data.Attachments.read(Prefs.app, uri)
                val t = if (a.textPath.isNotEmpty()) File(a.textPath).readText() else a.text
                if (t.isNotBlank()) File(d, f.name + ".txt").writeText(t)
            }
            FileIn(f.name, f.path, mime, f.length())
        }.getOrElse { Nav.say("That file could not be read"); null }
    }

    /** A job from Arin's original chat, or from the terminal, for one harness. It is an ordinary chat in the list. */
    fun start(text: String, who: String, project: String): Chat {
        load()
        val c = Chat(newId()).apply { loaded = true; this.project = project; if (who in Hands.ids) { way = "one"; hand = who } else way = who }
        val here = now; go(c, text); if (here !== c) now = here; return c
    }

    /** Takes over a chat from the engine's side: words come from a widget, a tile, the floating chat or a routine. */
    fun quick(text: String, way: String = Prefs.way, title: String = "", project: String = "", team: String = ""): Chat {
        load()
        val c = Chat(newId()).apply { loaded = true; this.way = way; this.project = project; this.team = team; if (title.isNotBlank()) { this.title = title; named = true } }
        go(c, text); return c
    }

    // ---------------------------------------------------------------- taking a chat out of Arin

    fun markdown(c: Chat): String { open(c); return "# ${c.title}\n\n" + c.msgs.joinToString("\n\n") { m -> if (m.mine) "**You**\n\n${m.text}" else "**${m.by.ifBlank { "Arin" }}**\n\n" + (if (m.lanes.isNotEmpty()) m.lanes.joinToString("\n") { "- ${it.who}: ${it.note}" } + "\n\n" else "") + m.full } + "\n" }
    fun jsonOf(c: Chat): String { open(c); return json("arin" to 1, "head" to c.head(), "msgs" to jarr(c.msgs.map { it.json() })).toString(1) }
    /** Brings back a chat that was saved as a file. */
    fun bringBack(s: String): Boolean = runCatching {
        val j = JSONObject(s); val h = j.getJSONObject("head"); val n = Chat(newId()).apply { loaded = true; named = true; title = h.optString("title", "Chat"); way = h.optString("way", "brain"); hand = h.optString("hand", "claude") }
        n.msgs += j.getJSONArray("msgs").objects().map(Msg::of); chats.add(0, n); now = n; write(n); true
    }.getOrDefault(false)
}

/** Pictures made small enough to send. */
object Pics {
    fun small(f: File, side: Int = 1400): Pair<String, String>? = runCatching {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, o)
        var k = 1; while (maxOf(o.outWidth, o.outHeight) / (k * 2) >= side) k *= 2
        var b = android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = k })!!
        val turn = when (android.media.ExifInterface(f.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) { 3 -> 180f; 6 -> 90f; 8 -> 270f; else -> 0f }
        val z = minOf(1f, side.toFloat() / maxOf(b.width, b.height))
        if (z < 1f || turn != 0f) b = android.graphics.Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postScale(z, z); postRotate(turn) }, true)
        val out = java.io.ByteArrayOutputStream(); b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 84, out)
        "image/jpeg" to android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }.getOrNull()
}
