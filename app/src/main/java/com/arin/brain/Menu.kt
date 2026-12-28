package com.arin.brain

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arin.chat.ChatViewModel
import com.arin.design.ArinMark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar

fun clock(at: Long): String {
    val now = Calendar.getInstance(); val c = Calendar.getInstance().apply { timeInMillis = at }
    fun f(s: String) = java.text.SimpleDateFormat(s, java.util.Locale.getDefault()).format(at)
    return when { System.currentTimeMillis() - at < 60_000 -> "now"; now.get(Calendar.DAY_OF_YEAR) == c.get(Calendar.DAY_OF_YEAR) && now.get(Calendar.YEAR) == c.get(Calendar.YEAR) -> f("H:mm"); System.currentTimeMillis() - at < 6 * 86_400_000L -> f("EEE"); else -> f("d MMM") }
}

/** The side menu: every chat, old and new, with search and filters. */
@Composable
fun SideMenu(vm: ChatViewModel) {
    val p = pal; var q by remember { mutableStateOf("") }; var f by remember { mutableStateOf("all") }; var chosen by remember { mutableStateOf(setOf<String>()) }
    val list = Talk.chats.filter { !it.id.startsWith("test-") && (if (f == "archive") it.archived else !it.archived) && (f in setOf("all", "archive", "classic") || (if (f in Hands.ids) it.way == "one" && it.hand == f else it.way == f)) && (q.isBlank() || it.title.contains(q, true) || deep(it, q)) }
    val old = if (f == "classic" || f == "all" && Prefs.sideOld) vm.chats.filter { q.isBlank() || it.title.contains(q, true) } else emptyList()
    Column(Modifier.fillMaxHeight().widthIn(max = 340.dp).fillMaxWidth(.87f).background(p.bg).pointerInput(Unit) { detectTapGestures { } }) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) { ArinMark(27.dp, p.accent, p.second); Spacer(Modifier.width(11.dp)); Head("Sessions", 21f, Modifier.weight(1f)); if (Talk.working.isNotEmpty()) IconBtn(Ico.stop, "Stop all work", p.warn) { Nav.confirm("Stop all work?", "${Talk.working.size} chats are at work.", "Stop", danger = true) { Talk.working.toList().forEach { Talk.stop(it) } } }; IconBtn(Ico.edit, "New chat") { Talk.new(); Nav.go("chat") } }
        Column(Modifier.padding(horizontal = 14.dp)) { Field(q, { q = it }, "Search chats", icon = Ico.search) }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(8.dp)) { (listOf("all" to "All", "brain" to "One Brain", "all " to "All at once") + Hands.all.map { it.first to Hands.short(it.first) } + listOf("team" to "Teams", "classic" to "Arin's own chats", "archive" to "Archive")).forEach { (k, n) -> Chip(n, f.trim() == k.trim() && f == k) { f = k } } }
        if (chosen.isNotEmpty()) Row(Modifier.fillMaxWidth().background(p.card).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) { T("${chosen.size} chosen", 14f, modifier = Modifier.weight(1f)); IconBtn(Ico.box, "Archive them") { Talk.chats.filter { it.id in chosen }.forEach { it.archived = true }; chosen = emptySet(); Talk.saveIndex() }; IconBtn(Ico.bin, "Delete them", p.warn) { val s = chosen; Nav.confirm("Delete ${s.size} chats?", "This can't be undone.", "Delete", danger = true) { Talk.chats.filter { it.id in s }.forEach(Talk::delete); chosen = emptySet() } }; IconBtn(Ico.x, "Choose none") { chosen = emptySet() } }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 8.dp)) {
            items(if (f == "all ") Talk.chats.filter { it.way == "all" && !it.archived } else list, key = { it.id }) { c ->
                val on = c === Talk.now; val mark = c.id in chosen
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(if (mark) p.card2 else if (on) p.panel2 else p.bg).tap(hold = { chosen = if (mark) chosen - c.id else chosen + c.id }) { if (chosen.isNotEmpty()) chosen = if (mark) chosen - c.id else chosen + c.id else Talk.show(c) }.padding(horizontal = 10.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Box(Modifier.size(5.dp, 28.dp).clip(CircleShape).background(if (c.way == "one") p.hand(c.hand) else if (c.way == "team") p.second else p.accent))
                    Column(Modifier.weight(1f)) { T(c.title, 15f, lines = 1, weight = if (c.unread) FontWeight.SemiBold else FontWeight.Normal); T(if (c.waiting != null) c.label + " needs you" else if (c.busy) c.label + " at work" else c.label + if (c.pinned) ", pinned" else "", 13f, if (c.waiting != null) p.second else if (c.busy) p.accent else p.muted, lines = 1) }
                    if (c.busy) Busy(15.dp) else T(clock(c.at), 12.5f, p.muted)
                }
            }
            if (old.isNotEmpty()) { item { Label("Arin's own chats") }; items(old, key = { "old" + it.id }) { o -> Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).tap { vm.open(o.id); Nav.go("old") }.padding(horizontal = 10.dp, vertical = 9.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { Box(Modifier.size(5.dp, 22.dp).clip(CircleShape).background(p.line2)); T(o.title, 14.5f, lines = 1, modifier = Modifier.weight(1f)) } } }
            if (list.isEmpty() && old.isEmpty()) item { Hint(if (q.isBlank()) "No chats here yet." else "Nothing found.") }
            item { RowItem("Bring back a saved chat", "A .json file from Export", icon = Ico.again) { Nav.pick("*/*", false) { u -> onMain { val s = withContext(Dispatchers.IO) { runCatching { u.firstOrNull()?.let { Nav.activity.get()!!.contentResolver.openInputStream(it)!!.use { i -> i.readBytes().decodeToString() } } }.getOrNull() }; if (s != null && Talk.bringBack(s)) { Nav.go("chat"); Nav.say("The chat is back") } else Nav.say("That file is not a chat of Arin") } } } }
        }
        Line(); Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(8.dp)) { Tile("All pages", Ico.pages, Modifier.weight(1f)) { Nav.go("pages") }; Tile("Themes", Ico.paint, Modifier.weight(1f)) { Nav.go("themes") }; Tile("Settings", Ico.tune, Modifier.weight(1f)) { Nav.go("settings") } }
        val a = remember(Nav.menu, Engine.saved) { Engine.brain().first }
        Row(Modifier.fillMaxWidth().tap { Nav.go("apis") }.navigationBarsPadding().padding(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 14.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) { Box(Modifier.size(8.dp).clip(CircleShape).background(if (a != null || Prefs.brainLogin.isNotEmpty()) p.accent else p.warn)); T(if (Prefs.brainLogin.isNotEmpty()) "On your ${if (Prefs.brainLogin == "codex") "ChatGPT" else "Claude"} login" else a?.let { "${it.name} is connected" } ?: "No API yet", 13.5f, p.soft, lines = 1) }
    }
}
private fun deep(c: Chat, q: String): Boolean = q.length >= 3 && (if (c.loaded) c.msgs.any { it.text.contains(q, true) } else runCatching { File(Prefs.app.filesDir, "brain/chats/${c.id}.json").let { it.length() < 3_000_000 && it.readText().contains(q, true) } }.getOrDefault(false))

class Door(val name: String, val icon: String, val fresh: Boolean, val to: String, val arg: String = "", val about: String = "")
val doors: List<Triple<String, String, List<Door>>> get() = listOf(
    Triple("Make", "accent", listOf(Door("Build an app", Ico.box, false, "build"), Door("Games", Ico.game, false, "games"), Door("Movie Maker", Ico.movie, false, "movie"), Door("Mini apps", Ico.mini, true, "mini-apps"))),
    Triple("Code", "blue", listOf(Door("Code editor", Ico.code, true, "code"), Door("Terminal", Ico.term, true, "term"), Door("Run", Ico.play, true, "run"), Door("Git", Ico.git, true, "git"), Door("Browser", Ico.globe, true, "browser"), Door("Open an APK", Ico.file, false, "apk"), Door("Projects", Ico.bag, false, "projects"), Door("Linux desktop", Ico.screen, true, "desktop"))),
    Triple("AI", "second", listOf(Door("Teams", Ico.team, true, "teams"), Door("Harnesses", Ico.hub, true, "harnesses"), Door("Web AI", Ico.star, false, "webai"), Door("Voice", Ico.wave, false, "voice-mode"), Door("Plugins", Ico.plug, true, "plugins"), Door("Skills", Ico.book, true, "skills"), Door("Memory", Ico.mark, true, "memory"), Door("Undo points", Ico.undo, true, "points"), Door("Arin's own chat", Ico.chat, false, "old"), Door("Claude Code", Ico.bolt, false, "cc"), Door("Free tokens", Ico.heart, false, "free"), Door("Use and traffic", Ico.chart, true, "usage"))),
    Triple("Phone and safety", "amber", listOf(Door("Files", Ico.folder, true, "files"), Door("Notes", Ico.note, true, "notes"), Door("Private Space", Ico.lock, true, "private"), Door("Floating chat", Ico.float, true, "floating"), Door("Network", Ico.wifi, true, "network"), Door("Security", Ico.shield, false, "security"), Door("Backup", Ico.load, true, "backup"), Door("Arin Update", Ico.again, false, "update"), Door("Scripts", Ico.bolt, true, "scripts"), Door("Reader", Ico.book, true, "reader"), Door("Timers", Ico.clock, true, "timers"), Door("Help", Ico.help, true, "help"))))
@Composable fun tint(k: String) = pal.let { when (k) { "accent" -> it.accent; "blue" -> it.blue; "second" -> if (it.dark) mix(it.second, androidx.compose.ui.graphics.Color.White, .35f) else it.second; else -> it.amber } }

@Composable
fun AllPages() = Page("All pages", bar = true, back = null, actions = { Row(Modifier.padding(end = 12.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) { Box(Modifier.size(7.dp).clip(CircleShape).background(pal.second)); T("New in Arin", 13f, tint("second")) } }) {
    doors.forEach { (name, color, l) ->
        T(name, 14f, pal.soft, FontWeight.Medium, modifier = Modifier.padding(start = 4.dp, top = 12.dp, bottom = 7.dp))
        l.chunked(4).forEach { row -> Row(Modifier.fillMaxWidth().padding(bottom = 6.dp).height(IntrinsicSize.Min), Arrangement.spacedBy(6.dp)) { row.forEach { d -> Tile(d.name, d.icon, Modifier.weight(1f).fillMaxHeight(), tint(color), d.fresh, tall = true, hold = { Pins.pin("page-" + d.to, d.name, d.to, d.arg, Pins.picture(d.icon, 0xFF1C222B.toInt())) }) { open(d) } }; repeat(4 - row.size) { Spacer(Modifier.weight(1f)) } } }
    }
    Hint("Hold a page to put its icon on your home screen.")
}
fun open(d: Door) { when (d.to) { "voice-mode" -> { com.arin.app.Launch.voicePending = true; Overlay.aside = true }; "apk" -> { Vm.vm?.openReverseEngineering(); Nav.go("old") }; "points" -> Nav.go("points", Talk.now.id); "run", "git" -> Nav.go(d.to, Talk.now.folder); else -> Nav.go(d.to, d.arg) } }

@Composable
fun ProjectSheet(c: Chat) = Column(Modifier.padding(horizontal = 14.dp).verticalScroll(rememberScrollState())) {
    Head("Project of this chat", 20f, Modifier.padding(horizontal = 4.dp)); Hint("The harnesses work in this folder.")
    fun set(s: String) { c.project = s; Nav.closeSheet(); if (c in Talk.chats) Talk.save(c) }
    val all = remember { mutableStateListOf<String>() }; LaunchedEffect(Unit) { all += withContext(Dispatchers.IO) { Proj.all() } }
    Panel(color = pal.panel2) {
        RowItem("Only this chat", "A folder of its own", icon = Ico.chat, trail = { if (c.project.isBlank()) Icon24(Ico.check, pal.accent) }) { set("") }
        all.forEach { f -> Line(16.dp); RowItem(f.substringAfterLast('/'), f, icon = Ico.folder, trail = { if (c.project == f) Icon24(Ico.check, pal.accent) }) { set(f) } }
    }
    Spacer(Modifier.height(10.dp))
    Panel(color = pal.panel2) {
        RowItem("New project", icon = Ico.plus) { Nav.go("new-project") }; Line(16.dp)
        RowItem("Get one from GitHub or GitLab", icon = Ico.git) { Nav.go("clone") }; Line(16.dp)
        RowItem("Another folder in Linux", icon = Ico.term) { Nav.prompt("Folder", c.project.ifBlank { "/root/" }) { if (it.startsWith("/")) set(it) else Nav.say("Write the whole path, beginning with /") } }
    }
    Spacer(Modifier.height(16.dp))
}

@Composable
fun NotePick(then: (String) -> Unit) = Column(Modifier.padding(8.dp).verticalScroll(rememberScrollState())) { val n = Notes.all(); if (n.isEmpty()) Hint("There are no notes yet."); n.take(60).forEach { x -> RowItem(x.text.lineSequence().first().take(80), icon = if (x.todo) Ico.check else Ico.note) { Nav.closeSheet(); then(x.text) } } }

@Composable
fun AppPick(then: (String) -> Unit) = Column(Modifier.padding(horizontal = 12.dp).fillMaxHeight(.8f)) {
    var all by remember { mutableStateOf<List<Triple<String, String, androidx.compose.ui.graphics.ImageBitmap?>>>(emptyList()) }; var q by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { all = withContext(Dispatchers.IO) { val pm = Prefs.app.packageManager; pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0).distinctBy { it.activityInfo.packageName }.map { r -> Triple(r.loadLabel(pm).toString(), r.activityInfo.packageName, runCatching { val d = r.loadIcon(pm); val b = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888); d.setBounds(0, 0, 96, 96); d.draw(android.graphics.Canvas(b)); b.asImageBitmap() }.getOrNull()) }.sortedBy { it.first.lowercase() } } }
    Field(q, { q = it }, "Search your apps", icon = Ico.search)
    LazyColumn(Modifier.weight(1f)) { if (all.isEmpty()) item { Row(Modifier.padding(16.dp)) { Busy() } }; items(all.filter { it.first.contains(q, true) || it.second.contains(q, true) }) { (n, k, i) -> Row(Modifier.fillMaxWidth().tap { Nav.closeSheet(); then(k) }.padding(10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) { if (i != null) androidx.compose.foundation.Image(i, null, Modifier.size(38.dp)); Column { T(n, 15f, lines = 1); T(k, 12.5f, pal.muted, lines = 1) } } } }
}

// ------------------------------------------------------------------------------------------------ settings

class Setting(val group: String, val name: String, val about: String, val value: @Composable () -> String, val sw: (() -> Boolean)? = null, val go: () -> Unit)

private fun to(id: String, arg: String = ""): () -> Unit = { Nav.go(id, arg) }
private fun settings(): List<Setting> = listOf(
    Setting("AI", "Who does the work", "One Brain, all at once or one harness", { Talk.now.label }) { Nav.sheet { Picker(Talk.now) } }, Setting("AI", "Harnesses", "Install, log in, model, test", { "${Hands.on.size} on" }, null, to("harnesses")), Setting("AI", "Token saver", "Shortest, lean, original or off", { when (Prefs.saver) { "shared" -> "Shortest"; "lean" -> "Lean"; "own" -> "Original"; "full" -> "Off"; else -> "Auto" } }) { Nav.sheet { Picker(Talk.now) } },
    Setting("AI", "What the AI may do", "Full access, or ask before commands", { when (Prefs.ask) { "always" -> "Ask me first"; "risky" -> "Ask when risky"; else -> "Full access" } }) { Nav.sheet { AskSheet() } }, Setting("AI", "How hard it thinks", "Effort of the model", { Prefs.effort.ifBlank { "Normal" } }) { Nav.sheet { EffortSheet() } }, Setting("AI", "Instructions for every AI", "Your standing words, with today's date and more", { if (Prefs.contextOn && Prefs.context.isNotBlank()) "On" else "Off" }, null, to("standing")),
    Setting("AI", "Memory", "Facts Arin remembers about you", { if (Prefs.useFacts) "On" else "Off" }, null, to("memory")), Setting("AI", "Skills", "Short instructions for one kind of work", { "${Skills.on().size} on" }, null, to("skills")), Setting("AI", "Plugins", "MCP servers", { Plugins.count() }, null, to("plugins")), Setting("AI", "Teams", "Members, routines, goals", { "${Teams.list.size}" }, null, to("teams")), Setting("AI", "Main, middle and helper models", "For Arin's own chat", { "" }, null, to("arin-settings")), Setting("AI", "Offline models", "Models that run on the phone, for Arin's own chat", { "" }, null, to("arin-settings")),
    Setting("AI", "Use and traffic", "Tokens, requests and what was saved", { "" }, null, to("usage")), Setting("AI", "Wait for a slow API", "Minutes before a request is given up", { "${Prefs.timeout} min" }) { Nav.prompt("Minutes to wait", "${Prefs.timeout}") { it.toIntOrNull()?.let { m -> Prefs.timeout = m.coerceIn(1, 240) } } },
    Setting("Look", "Themes", "24 themes, or one the AI makes for you", { Prefs.theme }, null, to("themes")), Setting("Look", "Text size and fonts", "App, headings, chat, code, your own font files", { "${(Prefs.sizeApp * 100).toInt()}%" }, null, to("fonts")), Setting("Look", "Wallpaper and glass", "A picture behind the pages", { if (Prefs.wallpaper == "none") "None" else "On" }, null, to("wallpaper")), Setting("Look", "Follow light and dark of the phone", "Uses your light theme by day", { "" }, { Prefs.followPhone }) { Prefs.followPhone = !Prefs.followPhone },
    Setting("Look", "Bar at the bottom", "Chat, Code, Terminal, Files, All pages", { "" }, { Prefs.bottomBar }) { Prefs.bottomBar = !Prefs.bottomBar }, Setting("Look", "Pet", "A small friend on the screen", { Prefs.pet }, null, to("pet")), Setting("Look", "Classic Arin", "Arin's own screens, exactly as before. A small button at the edge brings you back.", { "" }) { Nav.stack.clear(); Nav.stack += Nav.At("chat"); Prefs.look = "classic"; Nav.activity.get()?.let(Overlay::sync) },
    Setting("Chat", "Enter key sends", "Otherwise it makes a new line", { "" }, { Prefs.enterSends }) { Prefs.enterSends = !Prefs.enterSends }, Setting("Chat", "Fold the steps when done", "The list of jobs closes after the work", { "" }, { Prefs.foldSteps }) { Prefs.foldSteps = !Prefs.foldSteps }, Setting("Chat", "Show the tokens under answers", "", { "" }, { Prefs.showUse }) { Prefs.showUse = !Prefs.showUse }, Setting("Chat", "One-tap prompts", "Your own words after /", { "${Slash.mine().size}" }, null, to("prompts")), Setting("Chat", "Read answers aloud", "", { "" }, { Prefs.readAloud }) { Prefs.readAloud = !Prefs.readAloud },
    Setting("Chat", "Notice when work is done", "Or when Arin needs you", { "" }, { Prefs.alerts }) { Prefs.alerts = !Prefs.alerts }, Setting("Voice", "Voice, dictation and reading", "Voices, sending words, language, wake word", { "" }, null, to("voices")), Setting("Voice", "Reader", "Reads any text aloud", { "" }, null, to("reader")),
    Setting("Code", "Linux", "Install, update, tools", { if (Engine.linuxReady()) "Ready" else "Not installed" }, null, to("arin-settings")), Setting("Code", "GitHub and GitLab", "Tokens for private projects", { "" }, null, to("tokens")), Setting("Code", "SSH computers", "Log in to other machines", { "" }, null, to("ssh")), Setting("Code", "One-tap scripts", "Also as icons and in the widget", { "${Scripts.all().size}" }, null, to("scripts")),
    Setting("Phone", "Floating chat", "A small chat over other apps", { "" }, null, to("floating")), Setting("Phone", "Work with the screen off", "Battery settings of Android and Samsung", { "" }, null, to("battery")), Setting("Phone", "Keep every harness running", "Android's limit on helper programs", { "" }, null, to("helpers")), Setting("Phone", "Keep the screen on", "While Arin is open", { "" }, { Prefs.keepScreen }) { Prefs.keepScreen = !Prefs.keepScreen; Nav.activity.get()?.window?.let { w -> val k = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON; if (Prefs.keepScreen) w.addFlags(k) else w.clearFlags(k) } },
    Setting("Phone", "Timers", "Routines, reminders, scripts at set times", { "${Timers.all().size}" }, null, to("timers")), Setting("Phone", "Phone actions and screen control", "Arin's own settings", { "" }, null, to("arin-settings")), Setting("Safety", "Private Space", "Locked notes, passwords and codes", { "" }, null, to("private")), Setting("Safety", "Backup", "Save everything to a file and bring it back", { "" }, null, to("backup")),
    Setting("Safety", "Uninstall protection", "Android asks before Arin is removed. Off unless you want it.", { "" }, { KeepArin.on() }) { KeepArin.set(!KeepArin.on()) }, Setting("Safety", "Network", "See what goes out", { "" }, null, to("network")), Setting("About", "All of Arin's own settings", "Every setting Arin had before", { "" }, null, to("arin-settings")), Setting("About", "What is new", "", { version() }, null, to("news")),
    Setting("About", "Something doesn't work", "Checks and repairs", { "" }, null, to("trouble")), Setting("About", "Help", "What everything does", { "" }, null, to("help")), Setting("About", "Open libraries", "Licences of what comes from others", { "" }, null, to("licences")))

@Composable
fun SettingsPage() = Column(Modifier.fillMaxSize()) {
    val p = pal; var q by remember { mutableStateOf("") }; var tick by remember { mutableIntStateOf(0) }
    TopBar("Settings"); Column(Modifier.padding(horizontal = 14.dp)) { Field(q, { q = it }, "Search every setting", icon = Ico.search) }
    val all = remember(tick) { settings() }; val shown = all.filter { q.isBlank() || q.trim().split(' ').all { w -> (it.name + " " + it.about + " " + it.group).contains(w, true) } }
    LazyColumn(Modifier.weight(1f).padding(horizontal = 14.dp)) {
        if (q.isBlank()) item {
            Row(Modifier.fillMaxWidth().padding(top = 14.dp).clip(RoundedCornerShape(20.dp)).background(p.fill).tap { Nav.go("apis") }.padding(18.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) { Icon24(Ico.link, p.accent, 25.dp); Column(Modifier.weight(1f)) { T("Your Custom APIs", 16f, weight = FontWeight.Medium); T(Engine.apis().size.let { if (it == 0) "None yet. Add one, or use your Claude or ChatGPT login." else "$it saved. One Brain and every harness use these." }, 13.5f, p.soft) }; Icon24(Ico.next, p.text, 19.dp) }
        }
        shown.groupBy { it.group }.forEach { (g, l) ->
            item(g) { Label(g, tint(when (g) { "Look", "Chat" -> "second"; "Code", "Voice" -> "blue"; "Phone", "Safety" -> "amber"; else -> "accent" })) }
            item(g + "list") { Panel { l.forEachIndexed { i, s -> if (i > 0) Line(16.dp); val sw = s.sw; if (sw != null) TogRow(s.name, s.about, sw()) { s.go(); tick++ } else RowItem(s.name, s.about.takeIf { q.isNotBlank() || s.name == "Classic Arin" }, s.value(), arrow = true) { s.go() } } } }
        }
        if (shown.isEmpty()) item { Empty(Ico.search, "No such setting here", "Arin's own settings have more.", "Open them") { Nav.go("arin-settings") } }
        item { Spacer(Modifier.height(30.dp).navigationBarsPadding().imePadding()) }
    }
}

@Composable
private fun AskSheet() = Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { Head("What the AI may do", 20f); Spacer(Modifier.height(10.dp)); Panel(color = pal.panel2) { listOf(Triple("never", "Full access", "It never asks. This is how Arin always was."), Triple("risky", "Ask before risky steps", "Deleting, sending, installing"), Triple("always", "Ask me first", "You allow each command")).forEachIndexed { i, (k, n, s) -> if (i > 0) Line(16.dp); RowItem(n, s, trail = { if (Prefs.ask == k) Icon24(Ico.check, pal.accent) }) { Prefs.ask = k; Nav.closeSheet() } } }; Spacer(Modifier.height(18.dp)) }
@Composable
private fun EffortSheet() = Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { Head("How hard it thinks", 20f); Hint("Low is quick and cheap. High is for hard work."); Seg(listOf("" to "Normal", "low" to "Low", "medium" to "Medium", "high" to "High"), Prefs.effort) { Prefs.effort = it }; Spacer(Modifier.height(24.dp)) }
