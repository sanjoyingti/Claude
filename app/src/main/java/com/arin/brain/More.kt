package com.arin.brain

import android.content.Intent
import android.net.Uri
import android.provider.Settings as Droid
import androidx.compose.foundation.background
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.arin.chat.ChatViewModel
import com.arin.data.MemoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Calendar

@Composable
fun NewPages(vm: ChatViewModel, at: Nav.At) {
    when (at.id) {
        "settings" -> SetHome(); "set" -> SetPage(at.arg); "arin-list" -> SettingsPage(); "apis" -> ApisPage(); "harnesses" -> HarnessesPage(); "harness" -> HarnessPage(at.arg); "helpers" -> HelpersPage(); "themes" -> ThemesPage(); "fonts" -> FontsPage(); "wallpaper" -> WallpaperPage(); "pet" -> PetPage(); "voices" -> VoicesPage(); "reader" -> ReaderPage(); "diagram" -> DiagramPage(at.arg)
        "run" -> RunPage(at.arg); "find" -> FindPage(at.arg); "diff" -> DiffPage(at.arg); "points" -> PointsPage(at.arg.ifBlank { Talk.now.id }); "lane" -> LanePage(at.arg); "preview" -> PreviewPage(at.arg); "git" -> GitPage(at.arg); "tokens" -> TokensPage(); "clone" -> ClonePage(); "new-project" -> NewProjectPage(); "ssh" -> SshPage(); "scripts" -> ScriptsPage(); "browser" -> BrowserPage(at.arg); "open" -> OpenPage(at.arg); "storage" -> StoragePage()
        "notes" -> NotesPage(); "skills" -> SkillsPage(); "plugins" -> PluginsPage(); "teams" -> TeamsPage(); "team" -> TeamPage(at.arg); "memory" -> MemoryPage(vm); "standing" -> StandingPage(); "prompts" -> PromptsPage(); "usage" -> UsagePage(); "network" -> NetworkPage(); "private" -> PrivatePage(); "backup" -> BackupPage(); "battery" -> BatteryPage(); "timers" -> TimersPage(); "help" -> HelpPage(); "tools-help" -> ToolsHelp(); "news" -> NewsPage(); "trouble" -> TroublePage(); "licences" -> LicencesPage()
        "mini-apps" -> MiniAppsPage(); "floating" -> FloatingPage(); "desktop" -> DesktopPage(); "find-chat" -> FindChatPage(at.arg); "chat-notes" -> ChatNotesPage(at.arg)
        "kits" -> KitsPage(); "mcp" -> McpPage()
        else -> Page("Not here") { Empty(Ico.info, "This page is not here", at.id) }
    }
}

@Composable
fun NotesPage() {
    val p = pal; var q by remember { mutableStateOf("") }; var todo by remember { mutableStateOf(false) }; var new by remember { mutableStateOf("") }; val all = Notes.all()
    val l = all.filter { it.todo == todo && it.text.contains(q, true) }.sortedWith(compareBy<Notes.Note> { it.done }.thenByDescending { it.pin }.thenByDescending { it.at })
    fun add() { if (new.isNotBlank()) { Notes.add(new, todo); new = "" } }
    Column(Modifier.fillMaxSize()) {
        TopBar("Notes") { IconBtn(Ico.phone, "Icon on the home screen") { Pins.pin("notes", "Notes", "notes", "", Pins.picture(Ico.note, 0xFF7A5A1C.toInt())) } }
        Column(Modifier.padding(horizontal = 14.dp), Arrangement.spacedBy(10.dp)) { Seg(listOf(false to "Notes", true to "To do"), todo) { todo = it }; if (all.size > 6) Field(q, { q = it }, "Search", icon = Ico.search); Field(new, { new = it }, if (todo) "Something to do" else "A new note", min = if (todo) 1 else 2, onDone = ::add, trail = { IconBtn(Ico.plus, "Add", p.accent, 22.dp, 42.dp, onClick = ::add) }) }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 14.dp), contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(if (todo) 2.dp else 8.dp)) {
            if (l.isEmpty()) item { Empty(if (todo) Ico.check else Ico.note, if (todo) "Nothing to do" else "No notes yet", "The harnesses can read and write them too, with “arin notes”.") }
            items(l, key = { it.id }) { n ->
                if (todo) Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).tap(hold = { Nav.sheet { NoteMenu(n) } }) { n.done = !n.done; Notes.save(n) }.padding(horizontal = 8.dp, vertical = 11.dp), Arrangement.spacedBy(13.dp)) { Icon24(if (n.done) Ico.check else Ico.square, if (n.done) p.ok else p.muted, 22.dp); androidx.compose.material3.Text(n.text, Modifier.weight(1f), if (n.done) p.muted else p.text, textDecoration = if (n.done) TextDecoration.LineThrough else null, style = androidx.compose.ui.text.TextStyle(fontSize = androidx.compose.ui.unit.TextUnit(15.5f, androidx.compose.ui.unit.TextUnitType.Sp), fontFamily = Fonts.of(Prefs.fontApp))) }
                else Panel(Modifier.tap(hold = { Nav.sheet { NoteMenu(n) } }) { Nav.prompt("Note", n.text, lines = 8) { n.text = it; Notes.save(n) } }, pad = 15.dp) { Rich(n.text.take(700)); T(clock(n.at) + (if (n.pin) ", pinned" else "") + if (n.remind > System.currentTimeMillis()) ", reminds you ${clock(n.remind)}" else "", 12.5f, p.muted, modifier = Modifier.padding(top = 6.dp)) }
            }
        }
        Spacer(Modifier.navigationBarsPadding().imePadding())
    }
}
@Composable
private fun NoteMenu(n: Notes.Note) = Column(Modifier.padding(8.dp)) {
    RowItem("Change it", icon = Ico.edit) { Nav.closeSheet(); Nav.prompt("Note", n.text, lines = 8) { n.text = it; Notes.save(n) } }; RowItem("Ask the AI about it", icon = Ico.chat) { Nav.closeSheet(); Talk.new(""); Talk.now.draft = n.text + "\n\n"; Nav.go("chat") }
    RowItem("Remind me", icon = Ico.bell) { Nav.closeSheet(); Nav.sheet { WhenSheet("Remind me") { at, rep -> n.remind = at; Notes.save(n); Timers.set("note", at, rep, n.text, title = "Reminder"); Nav.say("I will") } } }
    RowItem(if (n.pin) "Unpin" else "Pin", icon = Ico.pin) { Nav.closeSheet(); n.pin = !n.pin; Notes.save(n) }; RowItem(if (n.todo) "Make it a note" else "Make it something to do", icon = Ico.check) { Nav.closeSheet(); n.todo = !n.todo; Notes.save(n) }; RowItem("Copy", icon = Ico.copy) { Nav.closeSheet(); Out.copy(n.text) }; RowItem("Share", icon = Ico.share) { Nav.closeSheet(); Out.share(emptyList(), n.text) }; RowItem("Delete", icon = Ico.bin, tint = pal.warn) { Nav.closeSheet(); Notes.drop(n) }
}

/** Day, time and how often. */
@Composable
fun WhenSheet(title: String, then: (Long, String) -> Unit) = Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
    var day by remember { mutableIntStateOf(0) }; val now = remember { Calendar.getInstance() }; var h by remember { mutableStateOf("%02d:%02d".format((now.get(Calendar.HOUR_OF_DAY) + 1) % 24, 0)) }; var rep by remember { mutableStateOf("none") }
    Head(title, 20f); Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { (0..7).forEach { d -> Chip(when (d) { 0 -> "Today"; 1 -> "Tomorrow"; else -> java.text.SimpleDateFormat("EEE d", java.util.Locale.getDefault()).format(System.currentTimeMillis() + d * 86_400_000L) }, day == d, line = true) { day = d } } }
    Field(h, { h = it }, "Time, for example 07:30", mono = true); Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { listOf("none" to "Once", "daily" to "Every day", "weekdays" to "Monday to Friday", "weekly" to "Every week", "hourly" to "Every hour").forEach { (k, n) -> Chip(n, rep == k, line = true) { rep = k } } }
    Btn("Set", Modifier.fillMaxWidth().padding(vertical = 10.dp)) { val m = Regex("^(\\d{1,2})[:.](\\d{2})$").find(h.trim()); if (m == null || m.groupValues[1].toInt() > 23 || m.groupValues[2].toInt() > 59) Nav.say("Write the time as 07:30") else { val c = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, day); set(Calendar.HOUR_OF_DAY, m.groupValues[1].toInt()); set(Calendar.MINUTE, m.groupValues[2].toInt()); set(Calendar.SECOND, 0) }; if (c.timeInMillis < System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1); Nav.closeSheet(); then(c.timeInMillis, rep) } }
}

@Composable
fun TimersPage() = Page("Timers", actions = { IconBtn(Ico.plus, "New") { Nav.prompt("What should Arin do?", hint = "for example: tell me what is new in AI", lines = 2, yes = "Next") { t -> if (t.isNotBlank()) Nav.sheet { WhenSheet("When?") { at, rep -> Timers.set("ask", at, rep, t); Nav.say("It is set") } } } } }) {
    var tick by remember { mutableIntStateOf(0) }; val l = remember(tick, Nav.sheets.size) { Timers.all().sortedBy { it.optLong("at") } }
    Hint("Work at set times: questions, routines of a team, scripts, reminders. They also run while Arin is closed.")
    if (l.isEmpty()) Empty(Ico.clock, "Nothing is planned", "Add a question with +, or set a routine in a team.") else Panel { l.forEachIndexed { i, t -> if (i > 0) Line(16.dp); RowItem(t.optString("text").take(120), java.text.SimpleDateFormat("EEE d MMM, H:mm", java.util.Locale.getDefault()).format(t.optLong("at")) + when (t.optString("repeat")) { "daily" -> ", every day"; "weekdays" -> ", Monday to Friday"; "weekly" -> ", every week"; "hourly" -> ", every hour"; else -> "" }, icon = when (t.optString("kind")) { "team" -> Ico.team; "script" -> Ico.bolt; "ask" -> Ico.chat; else -> Ico.bell }, trail = { IconBtn(Ico.bin, "Remove", pal.muted, 19.dp) { Timers.remove(t.optString("id")); tick++ } }) } }
    Spacer(Modifier.height(10.dp)); Panel { RowItem("Exact times", "Newer Android versions ask you to allow this once", icon = Ico.clock, arrow = true) { if (android.os.Build.VERSION.SDK_INT >= 31) Nav.open(Intent(Droid.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + Prefs.app.packageName))) else Nav.say("This phone needs no permission for it") } }
}

@Composable
fun SkillsPage() = Page("Skills", actions = { IconBtn(Ico.plus, "Add a skill") { Nav.sheet { Column(Modifier.padding(8.dp)) { RowItem("Write one", icon = Ico.edit) { Nav.closeSheet(); Nav.sheet { SkillEdit(null) } }; RowItem("Let the AI write one", icon = Ico.star) { Nav.closeSheet(); Nav.prompt("What should it be good at?", hint = "for example: answers in Assamese and Hindi", lines = 2) { w -> onMain { Nav.say("Writing it"); runCatching { val s = Engine.think("Write a skill for an AI agent: short, concrete instructions for this kind of work: $w\nAnswer in this form only:\n---\nname: two or three words\ndescription: comma separated words that appear in messages about it\n---\nthe instructions, at most 150 words", max = 700); Skills.read(s.trim().removePrefix("```").removePrefix("markdown").trim(), "AI") ?: throw BrainError("The answer had no skill in it") }.onSuccess { Skills.list += it; Skills.save() }.onFailure { Nav.say(it.message ?: "It didn't work") } } } }; RowItem("Get skills from GitHub", "Any public project with SKILL.md files", icon = Ico.git) { Nav.closeSheet(); Nav.prompt("Project on GitHub", hint = "name/project") { r -> onMain { Nav.say("Looking"); runCatching { Skills.fromGitHub(r) }.onSuccess { l -> if (l.isEmpty()) Nav.say("No skills found there") else Nav.sheet { FoundSkills(l) } }.onFailure { Nav.say("That project can't be read") } } } }; RowItem("From a file", "SKILL.md", icon = Ico.file) { Nav.closeSheet(); Nav.pick { u -> onMain { u.forEach { x -> val s = withContext(Dispatchers.IO) { runCatching { Prefs.app.contentResolver.openInputStream(x)!!.use { it.readBytes().decodeToString() } }.getOrNull() }; Skills.read(s.orEmpty(), "a file")?.let { Skills.list += it; Skills.save() } ?: Nav.say("That is not a skill file") } } } } } } } }) {
    val p = pal; Hint("Short instructions for one kind of work. A skill only goes to the AI when your message is about it, so it costs little.")
    Panel { Skills.list.toList().forEachIndexed { i, s -> if (i > 0) Line(16.dp); RowItem(s.name, "For: ${s.about.take(90)}" + if (s.from == "Arin") "" else "\nFrom ${s.from}", trail = { Tog(s.on, s.name) { s.on = it; Skills.save() } }) { Nav.sheet { SkillEdit(s) } } } }
}
@Composable
private fun FoundSkills(l: List<Skills.Skill>) = Column(Modifier.padding(horizontal = 12.dp)) { var on by remember { mutableStateOf(l.map { it.id }.toSet()) }; Head("${l.size} skills found", 20f); Hint("Others wrote them. Read a skill before you use it."); LazyColumn(Modifier.weight(1f, false).heightIn(max = 460.dp)) { items(l) { s -> RowItem(s.name, s.about.take(140), icon = if (s.id in on) Ico.check else Ico.square) { on = if (s.id in on) on - s.id else on + s.id } } }; Btn("Add ${on.size}", Modifier.fillMaxWidth().padding(vertical = 12.dp)) { Skills.list += l.filter { it.id in on }; Skills.save(); Nav.closeSheet() } }
@Composable
private fun SkillEdit(s: Skills.Skill?) = Column(Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) { var n by remember { mutableStateOf(s?.name.orEmpty()) }; var a by remember { mutableStateOf(s?.about.orEmpty()) }; var t by remember { mutableStateOf(s?.text.orEmpty()) }
    Head(if (s == null) "New skill" else s.name, 20f); Field(n, { n = it }, "Name"); Field(a, { a = it }, "Words that call it, with commas", min = 2); Field(t, { t = it }, "What the AI should do", min = 8)
    Row(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(10.dp)) { if (s != null) Btn("Delete", Modifier.weight(1f), Kind.Warn) { Skills.list.remove(s); Skills.save(); Nav.closeSheet() }; Btn("Save", Modifier.weight(1.4f), on = n.isNotBlank() && t.isNotBlank()) { if (s == null) Skills.add(n, a.ifBlank { n }, t) else { s.name = n; s.about = a; s.text = t; Skills.save() }; Nav.closeSheet() } } }

@Composable
fun PluginsPage() = Page("Plugins", actions = { IconBtn(Ico.plus, "Add a plugin") { Nav.sheet { PlugEdit(null) } } }) {
    Hint("Plugins are MCP servers: tools from elsewhere. The harnesses get them in every level of the credit saver but the shortest. In the shortest level they stay out, because their descriptions cost many tokens.")
    if (Plugins.list.isNotEmpty()) Panel { Plugins.list.toList().forEachIndexed { i, x -> if (i > 0) Line(16.dp); RowItem(x.name, x.url.ifBlank { x.command }, icon = Ico.plug, trail = { Tog(x.on, x.name) { x.on = it; Plugins.save() } }) { Nav.sheet { PlugEdit(x) } } } }
    Label("Well known ones"); Panel { Plugins.known.filter { k -> Plugins.list.none { it.name == k.first } }.forEachIndexed { i, (n, a, u) -> if (i > 0) Line(16.dp); RowItem(n, a, trail = { T("Add", 14f, pal.accent, FontWeight.Medium) }) { Plugins.add(n, if (u.startsWith("http")) u else "", if (u.startsWith("http")) "" else u, "") } } }
    Spacer(Modifier.height(10.dp)); Panel { RowItem("Arin's own plugins", "Those of the Claude Code page are kept there", icon = Ico.link, arrow = true) { Nav.go("cc-settings") } }
}
@Composable
fun PlugEdit(x: Plugins.Plug?) = Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) { var n by remember { mutableStateOf(x?.name.orEmpty()) }; var u by remember { mutableStateOf(x?.url?.ifBlank { x.command }.orEmpty()) }; var k by remember { mutableStateOf("") }
    Head(if (x == null) "New plugin" else x.name, 20f); Field(n, { n = it }, "Name"); Field(u, { u = it }, "https:// address, or a command such as npx -y …", mono = true); Field(k, { k = it }, if (x?.key.isNullOrBlank()) "Key, if it needs one" else "Key saved. Type here to change it", secret = true)
    Row(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(10.dp)) { if (x != null) Btn("Remove", Modifier.weight(1f), Kind.Warn) { Plugins.list.remove(x); Plugins.save(); Nav.closeSheet() }; Btn("Save", Modifier.weight(1.4f), on = n.isNotBlank() && u.isNotBlank()) { val web = u.trim().startsWith("http"); if (x == null) Plugins.add(n, if (web) u else "", if (web) "" else u, k) else { x.name = n; x.url = if (web) u.trim() else ""; x.command = if (web) "" else u.trim(); if (k.isNotBlank()) x.key = k; Plugins.save() }; Nav.closeSheet() } } }

@Composable
fun TeamsPage() = Page("Teams") {
    var wish by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }; val p = pal
    Hint("A team is One Brain with named members. Each has a role, a character, a harness and a memory of what you liked.")
    Teams.list.toList().forEach { t -> Panel(Modifier.padding(vertical = 5.dp).tap { Nav.go("team", t.id) }, pad = 14.dp) { Row(verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { T(t.name, 16f, weight = FontWeight.Medium); T(t.about, 13f, p.muted, lines = 2) }; Row { t.members.take(5).forEach { Face(it, 34.dp) } } } } }
    Label("Make one from a sentence"); Field(wish, { wish = it }, "for example: a team that plans my shop", min = 2); Btn(if (busy) "Putting it together" else "Make the team", Modifier.fillMaxWidth().padding(vertical = 10.dp), on = wish.isNotBlank() && !busy) { busy = true; onMain { runCatching { Teams.make(wish) }.onSuccess { Nav.go("team", it.id) }.onFailure { Nav.say(it.message ?: "It didn't work") }; busy = false } }
    Label("Ready-made"); Panel { Teams.ready.forEachIndexed { i, (n, a, m) -> if (i > 0) Line(16.dp); RowItem(n, a + " " + m.joinToString { it.name }, trail = { T("Add", 14f, p.accent, FontWeight.Medium) }) { Nav.go("team", Teams.new(n, a, m.map { x -> Teams.Member(x.name, x.hand, x.role, x.character, "") }).id) } } }
}
@Composable
fun Face(m: Teams.Member, size: androidx.compose.ui.unit.Dp = 36.dp) = Box(Modifier.padding(horizontal = 2.dp).size(size).clip(CircleShape).background(pal.hand(m.hand)), Alignment.Center) { T(m.name.take(1).uppercase(), size.value * .42f, androidx.compose.ui.graphics.Color(0xFF10151C), FontWeight.SemiBold) }

@Composable
fun TeamPage(id: String) {
    val t = Teams.find(id); val p = pal; var tick by remember { mutableIntStateOf(0) }
    if (t == null) { Page("Team") { Empty(Ico.team, "This team is gone", "") }; return }
    val chats = Talk.chats.filter { it.team == id }; val live = chats.firstOrNull { it.busy }?.last?.lanes.orEmpty()
    Page(t.name, actions = { IconBtn(Ico.addUser, "Add a member") { Nav.sheet { MemberEdit(t, null) { tick++ } } }; IconBtn(Ico.dots, "Team menu") { Nav.sheet { Column(Modifier.padding(8.dp)) { RowItem("Name", icon = Ico.edit) { Nav.closeSheet(); Nav.prompt("Name of the team", t.name) { t.name = it.ifBlank { t.name }; Teams.save() } }; RowItem("What it is for", t.about, icon = Ico.flag) { Nav.closeSheet(); Nav.prompt("What is this team for?", t.about, lines = 3) { t.about = it; Teams.save() } }; RowItem("Project folder", t.project, icon = Ico.folder) { Nav.closeSheet(); Nav.prompt("Folder", t.project) { if (it.startsWith("/")) { t.project = it; Teams.save() } } }; RowItem("Delete the team", "Its chats and files stay", icon = Ico.bin, tint = p.warn) { Nav.closeSheet(); Nav.confirm("Delete ${t.name}?", yes = "Delete", danger = true) { Teams.list.remove(t); Teams.save(); Nav.back() } } } } } },
        foot = { Btn("Give it work", Modifier.fillMaxWidth(), height = 50.dp) { Talk.new(t.project); Talk.now.team = t.id; Talk.now.way = "team"; Nav.go("chat") } }) {
        Hint(t.about); key(tick, Teams.list.size) { t.members.toList().chunked(3).forEach { row -> Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), Arrangement.spacedBy(8.dp)) { row.forEach { m -> val l = live.lastOrNull { it.who == m.name }; Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(if (l?.state == "working") mix(p.bg, p.hand(m.hand), .22f) else p.panel).tap { Nav.sheet { MemberEdit(t, m) { tick++ } } }.padding(13.dp), Arrangement.spacedBy(5.dp)) { Face(m); T(m.name, 14.5f, weight = FontWeight.Medium, lines = 1); T(l?.takeIf { it.state == "working" }?.note ?: m.role, 12.5f, p.muted, lines = 2); if (m.good + m.bad > 0) T("${m.good} good, ${m.bad} not", 12f, p.muted) } }; repeat(3 - row.size) { Spacer(Modifier.weight(1f)) } } } }
        if (chats.isNotEmpty()) { Label("Its work"); Panel { chats.take(12).forEachIndexed { i, c -> if (i > 0) Line(16.dp); val w = c.last?.state; RowItem(c.title, icon = if (c.busy) Ico.play else if (w == "done") Ico.check else Ico.chat, tint = if (c.busy) p.blue else if (w == "done") p.ok else p.muted, value = if (c.busy) "Working" else if (w == "done") "Done" else clock(c.at)) { Talk.show(c) } } } }
        Label("Routines"); Panel { val r = Timers.all().filter { it.optString("kind") == "team" && it.optString("arg") == id }; r.forEach { x -> RowItem(x.optString("text"), x.optString("repeat") + ", next " + clock(x.optLong("at")).let { if (it == "now") "soon" else java.text.SimpleDateFormat("EEE H:mm", java.util.Locale.getDefault()).format(x.optLong("at")) }, icon = Ico.clock, trail = { IconBtn(Ico.bin, "Remove", p.muted, 18.dp) { Timers.remove(x.optString("id")); tick++ } }); Line(16.dp) }; RowItem("Add a routine", "Work the team does by itself at set times", icon = Ico.plus) { Nav.prompt("What should the team do?", lines = 2, yes = "Next") { w -> if (w.isNotBlank()) Nav.sheet { WhenSheet("When?") { at, rep -> Timers.set("team", at, rep, w, id); tick++ } } } } }
        Label("Meeting"); Panel { RowItem("Let them talk about something", "Everyone says what they think, then the brain sums it up", icon = Ico.chat, arrow = true) { Nav.prompt("What is the question?", lines = 2, yes = "Start") { w -> if (w.isNotBlank()) { Talk.show(Talk.quick("Hold a short meeting of the team about this question. Ask every member once for their view from their own role, without changing files, then give me the decision and the reasons in a few lines: $w", "team", "Meeting: " + w.take(30), t.project, t.id)) } } } }
    }
}
@Composable
private fun MemberEdit(t: Teams.Team, m: Teams.Member?, then: () -> Unit) = Column(Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
    var n by remember { mutableStateOf(m?.name.orEmpty()) }; var h by remember { mutableStateOf(m?.hand ?: "claude") }; var r by remember { mutableStateOf(m?.role.orEmpty()) }; var c by remember { mutableStateOf(m?.character.orEmpty()) }; var e by remember { mutableStateOf(m?.memory.orEmpty()) }
    Head(m?.name ?: "New member", 20f); Field(n, { n = it }, "Name"); Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { (Hands.all + ("arin" to "Arin, built in")).forEach { (k, x) -> Chip(x, h == k, line = true) { h = k } } }; Field(r, { r = it }, "Role: what this member does"); Field(c, { c = it }, "Character: how it works", min = 2); Field(e, { e = it }, "Memory: what it has learned", min = 2)
    Row(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(10.dp)) { if (m != null) Btn("Remove", Modifier.weight(1f), Kind.Warn) { t.members.remove(m); Teams.save(); Nav.closeSheet(); then() }; Btn("Save", Modifier.weight(1.4f), on = n.isNotBlank()) { if (m == null) t.members += Teams.Member(n.trim(), h, r, c, e) else { m.name = n.trim(); m.hand = h; m.role = r; m.character = c; m.memory = e }; Teams.save(); Nav.closeSheet(); then() } }
}

@Composable
fun MemoryPage(vm: ChatViewModel) = Page("Memory") {
    var new by remember { mutableStateOf("") }; val l = vm.memories.toList(); fun add() { if (new.isNotBlank()) { vm.addMemory(new.trim()); new = "" } }
    Panel { TogRow("Use my facts in the new chats", "The brain and the harnesses get those that fit", Prefs.useFacts) { Prefs.useFacts = it }; Line(16.dp); TogRow("Remember at all", "Arin's own switch, for every chat", vm.memoryOn) { vm.toggleMemory(it) } }
    Spacer(Modifier.height(12.dp)); Field(new, { new = it }, "A fact for every chat", onDone = ::add, trail = { IconBtn(Ico.plus, "Add", pal.accent, 22.dp, 42.dp, onClick = ::add) })
    Label("For every chat"); val own = l.filter { it.owner || it.chat.isEmpty() }; if (own.isEmpty()) Hint("Nothing yet. Write for example: I live in Assam. My phone is a Galaxy S25 Ultra.") else Panel { own.forEachIndexed { i, m -> if (i > 0) Line(16.dp); RowItem(m.text, trail = { IconBtn(Ico.x, "Forget it", pal.muted, 17.dp) { vm.forget(m) } }) } }
    val rest = MemoryStore(Prefs.app).list().filter { !it.owner && it.chat.isNotEmpty() }; if (rest.isNotEmpty()) { Label("Only in one chat"); Panel { rest.forEachIndexed { i, m -> if (i > 0) Line(16.dp); RowItem(m.text, Talk.find(m.chat)?.title ?: "Another chat", trail = { IconBtn(Ico.x, "Forget it", pal.muted, 17.dp) { vm.forget(m); MemoryStore(Prefs.app).remove(m.id) } }) } } }
}

@Composable
fun StandingPage() = Page("Instructions for every AI") {
    var s by remember { mutableStateOf(Prefs.context) }; DisposableEffect(Unit) { onDispose { Prefs.context = s } }
    Panel { TogRow("Use them", "Every message, every harness", Prefs.contextOn) { Prefs.contextOn = it } }
    Spacer(Modifier.height(12.dp)); Field(s, { s = it }, "For example: Answer in simple English. Today is {date}. Always test before you say it is done.", min = 7, max = 20)
    Label("Words that fill themselves in"); @OptIn(ExperimentalLayoutApi::class) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { listOf("{date}", "{time}", "{project}", "{phone}").forEach { w -> Chip(w, line = true) { s = (s + " " + w).trim() } } }
    Hint("Keep it short: these words go along with every request, so they cost tokens every time."); Panel { RowItem("About you, and how to answer", "Arin's own instructions are used as well", icon = Ico.edit, arrow = true) { Nav.go("arin-settings") } }
}

@Composable
fun PromptsPage() = Page("One-tap prompts", actions = { IconBtn(Ico.plus, "New prompt") { Nav.prompt("Name", hint = "one word, for example: fix", yes = "Next") { n -> if (n.isNotBlank()) Nav.prompt("What should it say?", lines = 4) { t -> if (t.isNotBlank()) Slash.keep(n, t) } } } }) {
    Hint("Type / in the message box and the name. What you write after the name is added."); val l = Slash.mine().toList()
    if (l.isEmpty()) Empty(Ico.bolt, "No prompts yet", "Hold one of your own messages in a chat to keep it here.") else Panel { l.forEachIndexed { i, c -> if (i > 0) Line(16.dp); RowItem("/" + c.name, c.text, trail = { IconBtn(Ico.bin, "Delete", pal.muted, 18.dp) { Slash.drop(c) } }) { Nav.prompt("/" + c.name, c.text.orEmpty(), lines = 5) { Slash.keep(c.name, it) } } } }
}

@Composable
fun UsagePage() = Page("Use and traffic") {
    val p = pal; var j by remember { mutableStateOf<JSONObject?>(null) }; var why by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { runCatching { Engine.call("usage") }.onSuccess { j = it }.onFailure { why = it.message.orEmpty() } }
    fun k(n: Double) = if (n >= 1e6) "%.1f million".format(n / 1e6) else if (n >= 1e3) "%.0f thousand".format(n / 1e3) else "%.0f".format(n)
    val u = j; if (u == null) { if (why.isEmpty()) Busy(26.dp) else Empty(Ico.chart, "Nothing to show yet", why) } else {
        val days = u.optJSONObject("days") ?: JSONObject(); val keys = days.keys().asSequence().toList().sorted(); val t = keys.lastOrNull()?.let { days.optJSONObject(it) }
        Label("Today"); Panel(pad = 16.dp) { if (t == null) T("No work yet", 15f, p.muted) else { Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { listOf("Requests" to t.optDouble("requests"), "Tokens in" to t.optDouble("in"), "Tokens out" to t.optDouble("out")).forEach { (n, v) -> Column { T(k(v), 19f, weight = FontWeight.SemiBold); T(n, 13f, p.muted) } } }; val a = t.optDouble("alone", 0.0); val b = t.optDouble("kb", 0.0); if (a > b && a > 0) { Spacer(Modifier.height(12.dp)); Row(Modifier.fillMaxWidth().height(9.dp).clip(CircleShape).background(p.panel3)) { Box(Modifier.fillMaxHeight().fillMaxWidth((b / a).toFloat().coerceIn(.02f, 1f)).background(p.accent)) }; T("Sent ${bytes((b * 1024).toLong())}. Without the token saver it would have been about ${bytes((a * 1024).toLong())}.", 13.5f, p.muted, modifier = Modifier.padding(top = 8.dp)) } } }
        if (keys.size > 1) { Label("Tokens per day"); Panel(pad = 16.dp) { val l = keys.takeLast(14); val most = l.maxOf { days.optJSONObject(it)?.let { d -> d.optDouble("in") + d.optDouble("out") } ?: 0.0 }.coerceAtLeast(1.0); Row(Modifier.fillMaxWidth().height(110.dp), Arrangement.spacedBy(5.dp), Alignment.Bottom) { l.forEach { d -> val v = days.optJSONObject(d)?.let { it.optDouble("in") + it.optDouble("out") } ?: 0.0; Column(Modifier.weight(1f).fillMaxHeight(), Arrangement.Bottom, Alignment.CenterHorizontally) { Box(Modifier.fillMaxWidth().fillMaxHeight((v / most * .8).toFloat().coerceIn(.02f, .8f)).clip(RoundedCornerShape(5.dp)).background(p.accent)); T(d.takeLast(2), 11f, p.muted) } } } } }
        u.optJSONObject("scores")?.takeIf { it.length() > 0 }?.let { s -> Label("How the harnesses did"); Panel { s.keys().asSequence().toList().forEachIndexed { i, h -> if (i > 0) Line(16.dp); val x = s.optJSONObject(h) ?: JSONObject(); RowItem(Hands.name(h), dot = p.hand(h), value = "${x.optInt("ok")} good, ${x.optInt("bad")} not" + if (x.optInt("pick") > 0) ", picked ${x.optInt("pick")}" else "") } } }
        val last = u.optJSONArray("last").objects().reversed(); if (last.isNotEmpty()) { Label("Newest messages"); Panel { last.take(40).forEachIndexed { i, x -> if (i > 0) Line(16.dp); RowItem(Talk.find(x.optString("chat"))?.title ?: "Arin itself", "${x.optInt("requests")} requests, ${x.optDouble("kb")} KB sent, ${k(x.optDouble("in"))} tokens in, ${k(x.optDouble("out"))} out" + if (x.optInt("cached") > 0) ", ${k(x.optDouble("cached"))} from the cache" else "", value = clock(x.optLong("at") * 1000)) { Talk.find(x.optString("chat"))?.let(Talk::show) } } } }
        Hint("Arin counts what it sends itself. The bill is made by your API's own count.")
    }
}

/** The free program mitmproxy, in a folder of its own, so it never gets in the way of Linux's own Python packages. Its page opens only with the key made here. */
private object Mitm {
    private const val INSTALL = "[ -x ~/.arin/mitm/bin/mitmweb ] || pip3 install -q --break-system-packages --target ~/.arin/mitm mitmproxy"
    private const val START = "PYTHONPATH=~/.arin/mitm setsid nohup ~/.arin/mitm/bin/mitmweb --listen-host 127.0.0.1 --listen-port 8781 --web-host 127.0.0.1 --web-port 8782 --no-web-open-browser --set web_password=KEY >/tmp/mitm.log 2>&1 < /dev/null & for i in $(seq 1 60); do curl -s -o /dev/null http://127.0.0.1:8782/ && exit 0; sleep 0.5; done; tail -n 4 /tmp/mitm.log; exit 1"
    private fun key() = Prefs.raw("mitm_key").ifBlank { java.util.UUID.randomUUID().toString().replace("-", "").also { Prefs.raw("mitm_key", it) } }
    fun url() = "http://127.0.0.1:8782/?token=" + key()
    suspend fun start() {
        if (Engine.sh("[ -x ~/.arin/mitm/bin/mitmweb ]").first != 0) { Nav.say("The first time it is installed, about 80 MB"); val (c, o) = Engine.sh(INSTALL, timeout = 1200); if (c != 0) throw BrainError(o.trim().takeLast(300)) }
        val (c, o) = Engine.sh(START.replace("KEY", key()), timeout = 60); if (c != 0) throw BrainError("It did not start. " + o.trim().takeLast(300))
    }
}

@Composable
fun NetworkPage() = Page("Network") {
    val p = pal; var on by remember { mutableStateOf<Boolean?>(null) }; var busy by remember { mutableStateOf("") }; var con by remember { mutableStateOf("") }
    LaunchedEffect(busy) { if (Engine.linuxReady()) { on = runCatching { Engine.sh("pgrep -f '[m]itmweb' >/dev/null && echo yes").second.contains("yes") }.getOrDefault(false) } }
    val net = remember { val m = Prefs.app.getSystemService(android.net.ConnectivityManager::class.java); val c = m.getNetworkCapabilities(m.activeNetwork); when { c == null -> "No connection"; c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "Through a VPN"; c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"; else -> "Mobile data" } }
    Panel { RowItem("The phone is online by", net, icon = Ico.wifi); Line(16.dp); RowItem("What Arin sent to your API", "Requests, sizes, tokens", icon = Ico.chart, arrow = true) { Nav.go("usage") }; Line(16.dp); RowItem("Open connections in Linux", con.ifBlank { "Tap to look" }, icon = Ico.link) { onMain { con = runCatching { Engine.sh("(ss -tun 2>/dev/null || netstat -tun 2>/dev/null) | tail -n +2 | awk '{print \$5, \$6}' | sort | uniq -c | head -30").second.trim().ifBlank { "Android does not show them on this phone" } }.getOrElse { it.message ?: "" } } } }
    Label("Look into the traffic"); Hint("mitmproxy is a free program that shows every request of programs you point at it: your own servers and apps, in Arin's Linux or on this phone.")
    Panel { RowItem(if (on == true) "It is running" else "It is off", "Proxy address: 127.0.0.1, port 8781", icon = Ico.eye, trail = { if (busy.isNotEmpty()) Busy() else Tog(on == true, "Traffic viewer") { x -> busy = if (x) "Starting" else "Stopping"; onMain { runCatching { if (x) { Mitm.start(); Nav.go("browser", Mitm.url()) } else Engine.sh("pkill -f '[m]itmweb'") }.onFailure { Nav.say(it.message ?: "It didn't work") }; busy = "" } } }); if (on == true) { Line(16.dp); RowItem("See the requests", icon = Ico.eye, arrow = true) { Nav.go("browser", Mitm.url()) }; Line(16.dp); RowItem("Use it for this Wi-Fi", "Wi-Fi settings, this network, Proxy: Manual, 127.0.0.1 and 8781. Then open mitm.it in a browser for its certificate.", icon = Ico.wifi, arrow = true) { Nav.open(Intent(Droid.ACTION_WIFI_SETTINGS)) } } }
    Hint("Most apps from the store refuse such a certificate since Android 7. For them you only see which servers they talk to.")
}

@Composable
fun BatteryPage() = Page("Work with the screen off") {
    val p = pal; val pm = Prefs.app.getSystemService(android.os.PowerManager::class.java); var free by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(Prefs.app.packageName)) }; LaunchedEffect(Unit) { while (true) { delay(1500); free = pm.isIgnoringBatteryOptimizations(Prefs.app.packageName) } }
    Panel(color = if (free) p.fill else p.card, pad = 16.dp) { T(if (free) "Android lets Arin work in the background." else "Android may stop Arin when the screen is off.", 15.5f, weight = FontWeight.Medium); if (!free) { Spacer(Modifier.height(10.dp)); Btn("Let Arin work", kind = Kind.Violet, radius = 14.dp) { @android.annotation.SuppressLint("BatteryLife") val i = Intent(Droid.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + Prefs.app.packageName)); Nav.open(i) } } }
    Label("On a Samsung phone also"); Panel(pad = 16.dp) { listOf("Settings, Battery, Background usage limits.", "Take Arin out of “Sleeping apps” and “Deep sleeping apps”.", "Add it to “Never auto sleeping apps”.").forEachIndexed { i, s -> Row(Modifier.padding(vertical = 6.dp), Arrangement.spacedBy(12.dp)) { T("${i + 1}", 15f, p.accent, FontWeight.SemiBold); T(s, 15f) } } }
    Spacer(Modifier.height(12.dp)); Btn("Open Arin's page in Android's settings", Modifier.fillMaxWidth(), Kind.Line) { Nav.open(Intent(Droid.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + Prefs.app.packageName))) }; Hint("A few phones show their own list of apps that may start by themselves. Arin must be allowed there too.")
}

@Composable
fun TroublePage() = Page("Something doesn't work") {
    val p = pal; class C(val name: String, val ok: Boolean?, val says: String, val fix: String = "", val go: () -> Unit = {}); var l by remember { mutableStateOf<List<C>>(emptyList()) }; var tick by remember { mutableIntStateOf(0) }; var log by remember { mutableStateOf("") }
    LaunchedEffect(tick) {
        l = emptyList(); val free = withContext(Dispatchers.IO) { Prefs.app.filesDir.usableSpace }; l = l + C("Storage", free > 1_500_000_000, "${bytes(free)} free", "Free up space") { Nav.go("storage") }
        val lx = Engine.linuxReady(); l = l + C("Arin's Linux", lx, if (lx) "Installed" else "Not installed", "Install") { Nav.go("harnesses") }
        if (lx) { val t = System.currentTimeMillis(); val e = runCatching { Engine.call("health") }; l = l + C("The harness engine", e.isSuccess, e.fold({ "Answers in ${System.currentTimeMillis() - t} ms" }, { it.message ?: "No answer" }), "Start it again") { onMain { Engine.quit(); delay(500); tick++ } }; runCatching { Hands.refresh() }; val h = Hands.ids.filter(Hands::installed); l = l + C("Harnesses", h.isNotEmpty(), if (h.isEmpty()) "None yet, only the built-in one" else h.joinToString { Hands.name(it) }, "Open") { Nav.go("harnesses") } }
        val (a, m) = Engine.brain(); if (a == null || m.isBlank()) l = l + C("Your API", if (Prefs.brainLogin.isNotEmpty()) true else false, if (Prefs.brainLogin.isNotEmpty()) "You use a login" else "No API or no model chosen", "Choose") { Nav.go("apis") } else { val t = System.currentTimeMillis(); val r = runCatching { Engine.think("Answer with the word ready.", max = 40) }; l = l + C("Your API, ${a.name}", r.isSuccess, r.fold({ "$m answers in ${time((System.currentTimeMillis() - t) / 1000.0)}" }, { it.message ?: "No answer" }), "Change") { Nav.go("apis") } }
        val b = Prefs.app.getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(Prefs.app.packageName); l = l + C("Work with the screen off", b, if (b) "Allowed" else "Android may stop Arin", "Allow") { Nav.go("battery") }; l = l + C("Many harnesses at once", null, "Android 14 and newer have a switch for it", "Show me") { Nav.go("helpers") }
    }
    Panel { l.forEachIndexed { i, c -> if (i > 0) Line(16.dp); Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { Icon24(if (c.ok == true) Ico.check else if (c.ok == false) Ico.x else Ico.info, if (c.ok == true) p.ok else if (c.ok == false) p.warn else p.muted, 21.dp); Column(Modifier.weight(1f)) { T(c.name, 15f); T(c.says, 13f, p.muted, lines = 4) }; if (c.ok != true) T(c.fix, 14f, p.accent, FontWeight.Medium, modifier = Modifier.tap(onClick = c.go).padding(6.dp)) } }; if (l.size < 6) Row(Modifier.padding(16.dp)) { Busy() } }
    Spacer(Modifier.height(12.dp)); Row(Modifier, Arrangement.spacedBy(8.dp)) { Btn("Check again", Modifier.weight(1f), Kind.Line) { tick++ }; Btn("Start the engine again", Modifier.weight(1f), Kind.Line) { onMain { Engine.quit(); delay(600); tick++ } } }
    Label("Let the AI look"); Panel { RowItem("Say what doesn't work", "Arin sends these checks and the engine's last words along", icon = Ico.chat) { Nav.prompt("What doesn't work?", lines = 3, yes = "Ask") { w -> val s = l.joinToString("\n") { "${it.name}: ${it.says}" }; val e = runCatching { Engine.file("/root/.arin/brain/engine.log").readText().takeLast(1500) }.getOrDefault(""); Talk.new(""); Talk.now.way = "brain"; Nav.go("chat"); Talk.send(Talk.now, "Something in the Arin app doesn't work: $w\n\nChecks:\n$s\n\nLog of the engine:\n$e\n\nTell me the likely cause and what to tap.") } }; Line(16.dp); RowItem("The engine's log", icon = Ico.file) { log = runCatching { Engine.file("/root/.arin/brain/engine.log").readText().takeLast(6000).ifBlank { "It is empty: no faults." } }.getOrDefault("There is none") }; Line(16.dp); RowItem("Arin's own log", icon = Ico.file, arrow = true) { Nav.go("logs") } }
    if (log.isNotEmpty()) Panel(Modifier.padding(top = 10.dp), p.code, 14.dp) { androidx.compose.foundation.text.selection.SelectionContainer { Mono(log, 12f) } }
}

private val help = listOf("One Brain" to "Your main model answers itself, or gives each job to the harness that suits it. If one gets stuck, another takes over. Big changes are looked at by a second one.", "All at once" to "Every harness works on the same job at the same moment, each in its own copy. The project's own tests choose the best result; the others stay for you to look at. Or split the job: each makes its own part and Arin joins them.", "One harness" to "Only the one you pick. Hold its button on the new-chat page for its settings.", "API or login" to "The brain and each harness run on your Custom API, or on your own Claude, ChatGPT or Google login. Tap the name in the message box.", "Few tokens" to "In the shortest level all harnesses share one short text and two tools, so your API can take most of it from its cache. The numbers are under each answer.", "While it works" to "Write and tap Send: every harness at work gets your words with its next step. Hold Send: your message waits in the row. The square stops everything.", "Undo" to "Every message keeps the project's state before and after. Tap Undo under an answer, or open Undo points in the chat menu.", "Mission" to "Arin works round after round until the whole goal is reached.", "Design review" to "Critics look at your plan from different sides before anything is built.", "@ and /" to "Type @ for a file of the project (or a member of a team), / for commands and your own prompts.", "The arin command" to "Harnesses, scripts and you can use the phone from the terminal: arin help.", "Mini apps" to "Small apps from one sentence, each with its own icon.", "Private Space" to "Notes, passwords and two-step codes, locked with your PIN.", "Classic Arin" to "All of Arin's own screens are unchanged. Settings, Classic Arin. The small button at the edge brings you back.")
@Composable
fun HelpPage() = Page("Help") { var q by remember { mutableStateOf("") }; Field(q, { q = it }, "Search", icon = Ico.search); help.filter { q.isBlank() || (it.first + it.second).contains(q, true) }.forEach { (a, b) -> Label(a, pal.accent); T(b, 15f, pal.soft, modifier = Modifier.padding(horizontal = 4.dp)) }; Label("Ask"); Panel { RowItem("Ask the AI how something works", icon = Ico.chat, arrow = true) { Talk.new(""); Talk.now.draft = "How do I "; Nav.go("chat") }; Line(16.dp); RowItem("Something doesn't work", icon = Ico.info, arrow = true) { Nav.go("trouble") } }; Label("Commands"); Panel(pad = 14.dp) { Slash.all().forEach { T("/${it.name}  ${it.about}", 14f, pal.soft, modifier = Modifier.padding(vertical = 3.dp)) } } }
@Composable
fun ToolsHelp() = Page("Tools of the harnesses") { Hint("Every harness has files and a terminal. For the phone, the browser, notes and the web it uses the command “arin”. You can type the same in Arin's terminal."); Panel(color = pal.code, pad = 14.dp) { Box(Modifier.horizontalScroll(rememberScrollState())) { Mono(remember { runCatching { Prefs.app.assets.open("brain/engine/cli/arin").use { it.readBytes().decodeToString() }.substringAfter("HELP = \"\"\"").substringBefore("\"\"\"") }.getOrDefault("") }, 12.5f) } }; Hint("Seeing and touching other apps needs Arin's screen control: Arin's own settings, Phone and assistant.") }

@Composable
fun NewsPage() = Page("What is new", version()) {
    listOf("Long chats cost far less" to "A long chat was summed up again at every step, with all its old work. Now that happens once, when it is really full, and old work never takes more than a fixed size.", "Your app under the answer" to "Every app that is built in a chat now gets a card with Install and Download, and so does a file you ask for, also when the AI forgets it.", "No more empty “Done.”" to "When a model only thinks and sends no answer, Arin asks it again by itself. Long chats also send much less old work along.", "The original harness in the chat" to "One harness now works with its own instructions, tools and helpers, as in Arin's Claude tab, and with the same rules of yours. For the least credit, choose Lean under Credit saver.", "Faults of your API's server" to "Arin waits and asks again by itself, up to 10 times, when the server answers with 520 or another fault.", "Settings in AntiGem's order" to "The same rows and names, with a search. Arin's original screens are one switch away, and the button at the edge opens every new tool there.", "Language, plugins, Connect to PC" to "Your AI translates the app, plugins come from GitHub, and your computer can log in to Arin's Linux.", "Five harnesses" to "Claude Code, Codex, OpenCode, DeepSeek Harness and Antigravity, on your Custom API or on your login.", "One Brain, all at once, or one" to "You choose for every chat.", "Few tokens" to "The harnesses share one short text and one cache.", "A new look" to "24 themes, themes made by the AI, wallpapers, fonts, a pet. Classic Arin is one tap away, unchanged.", "New pages" to "Code editor, real terminals, Run, Git, browser, files with a bin, notes, teams, skills, plugins, mini apps, reader, Private Space, timers, scripts, Linux desktop, network.", "Everything Arin had" to "is still there, untouched.").forEach { (a, b) -> Label(a, pal.accent); T(b, 15f, pal.soft, modifier = Modifier.padding(horizontal = 4.dp)) }
}
@Composable
fun LicencesPage() = Page("Open libraries") { Hint("The new pages are written for Arin. These parts come from others and are free to use; their licences are below."); androidx.compose.foundation.text.selection.SelectionContainer { Mono(remember { Prefs.app.assets.open("brain/LICENSES.txt").use { it.readBytes().decodeToString() } }, 11.5f, pal.soft) } }

@Composable
fun FindChatPage(id: String) { val c = Talk.find(id) ?: Talk.now; var q by remember { mutableStateOf("") }; Column(Modifier.fillMaxSize()) { TopBar("Search in this chat", c.title); Column(Modifier.padding(horizontal = 14.dp)) { Field(q, { q = it }, "Search", icon = Ico.search) }; LazyColumn(Modifier.weight(1f)) { if (q.length > 1) items(c.msgs.filter { it.text.contains(q, true) }) { m -> val i = m.text.indexOf(q, ignoreCase = true); RowItem((if (m.mine) "You: " else "") + "…" + m.text.substring(maxOf(0, i - 40), minOf(m.text.length, i + 120)).replace('\n', ' ') + "…", clock(m.at)) { Nav.sheet { Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) { Rich(m.text) } } } } }; Spacer(Modifier.navigationBarsPadding().imePadding()) } }
@Composable
fun ChatNotesPage(id: String) = Page("What they remember here", Talk.find(id)?.title) { var s by remember { mutableStateOf<String?>(null) }; LaunchedEffect(Unit) { s = runCatching { Engine.call("notes", json("chat" to id)).optJSONArray("lines").strings().joinToString("\n") }.getOrDefault("") }; Hint("One line for each job. All harnesses of this chat read these lines, so none starts from zero. You can change them."); if (s == null) Busy(26.dp) else { Field(s!!, { s = it }, "Nothing yet", min = 8, max = 30); Btn("Save", Modifier.fillMaxWidth().padding(vertical = 12.dp)) { onMain { runCatching { Engine.call("notes", json("chat" to id, "lines" to jarr(s!!.lines().filter { it.isNotBlank() }))) }.onSuccess { Nav.say("Saved") }.onFailure { Nav.say(it.message ?: "It didn't work") } } } } }
