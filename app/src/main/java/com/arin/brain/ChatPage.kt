package com.arin.brain

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arin.app.Launch
import com.arin.chat.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun ChatPage(vm: ChatViewModel) {
    val c = Talk.now; val p = pal
    LaunchedEffect(c) { Talk.open(c); c.unread = false }
    // Words or files another app shared with Arin.
    LaunchedEffect(Overlay.given.size) { while (Overlay.given.isNotEmpty()) { val (t, u) = Overlay.given.removeAt(0); if (c.msgs.isNotEmpty()) Talk.new(""); val n = Talk.now; if (t.isNotBlank()) n.draft = t; u.forEach { x -> Talk.bring(n, x)?.let { n.draftFiles += it } }; vm.sharedText = null; vm.pending.toList().forEach(vm::removePending) } }
    Column(Modifier.fillMaxSize()) {
        ChatTop(c)
        Box(Modifier.weight(1f).fillMaxWidth()) { if (c.msgs.isEmpty()) { if (Prefs.home == "ask") AskHome(c) else NewChat(c) } else Talked(c) }
        Composer(c)
        if (c.msgs.isEmpty()) BottomBar() else Spacer(Modifier.navigationBarsPadding().imePadding())
    }
}

@Composable
private fun ChatTop(c: Chat) = Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 60.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
    val p = pal
    IconBtn(Ico.menu, "Menu") { Nav.menu = true }
    Column(Modifier.weight(1f).then(if (c.msgs.isNotEmpty()) Modifier.tap("Who does the work") { Nav.sheet { Picker(c) } } else Modifier)) {
        Head(c.title, 18f, lines = 1); if (c.msgs.isNotEmpty() && Prefs.subtitle) T(c.label + on(c), 13f, p.accent, lines = 1)
    }
    if (c.msgs.isEmpty()) Chip(if (c.project.isBlank()) "Choose project" else File(c.project).name, icon = Ico.folder, line = true) { Nav.sheet { ProjectSheet(c) } } else IconBtn(Ico.dots, "Chat menu") { Nav.sheet { ChatMenu(c) } }
    IconBtn(Ico.edit, "New chat", hold = { Talk.new(temp = true); Nav.say("A chat that is not kept") }) { Talk.new(); Nav.go("chat") }
}

/** " on My API 1": which address answers. */
private fun on(c: Chat): String {
    val login = if (c.way == "one") Prefs.handCfg(c.hand).optBoolean("login") else Prefs.brainLogin.isNotEmpty()
    return if (login) " on your login" else Engine.apis().let { a -> (a.firstOrNull { it.id == Prefs.brainApi } ?: a.firstOrNull())?.name?.let { " on $it" } ?: "" }
}

// ------------------------------------------------------------------------------------------------ a new chat

@Composable
private fun NewChat(c: Chat) = BoxWithConstraints(Modifier.fillMaxSize()) {
    val p = pal; val api = remember(Engine.saved, Nav.now) { Engine.apis().isNotEmpty() } || Prefs.brainLogin.isNotEmpty(); val ready = Engine.linuxReady() && Hands.ids.any(Hands::installed)
    // The mountains give way when there is something to say.
    val room = maxHeight - (if (ready) 0.dp else 118.dp) - (if (api) 0.dp else 104.dp)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        if (Prefs.wallpaper == "none") Peaks(p, Modifier.fillMaxWidth().height((room - 330.dp).coerceIn(90.dp, 330.dp)))
        else Spacer(Modifier.height((room - 330.dp).coerceIn(20.dp, 330.dp)))
        Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(8.dp)) {
            Head(if (c.way == "team") "What should ${c.label} do?" else "What are we making?", 25f)
            T(when (c.way) { "all" -> if (c.share == "split") "Every harness makes its own part, then Arin joins them." else "All of them try it, and the best result is used."; "one" -> "${Hands.name(c.hand)} does everything in this chat."; "mission" -> "Arin keeps going until the whole goal is reached."; "review" -> "Critics look at your plan before anything is built."; "team" -> "The team shares the work."; else -> "Arin gives each job to the harness that suits it." }, 14f, p.muted)
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), Arrangement.spacedBy(8.dp)) {
                Way("One Brain", "Picks for you", c.way == "brain", Modifier.weight(1f).fillMaxHeight(), { BrainArt(p) }) { choose(c, "brain") }
                Way("All at once", Hands.on.size.let { listOf("None on", "One on", "Two together", "Three together", "Four together", "Five together")[it.coerceIn(0, 5)] }, c.way == "all", Modifier.weight(1f).fillMaxHeight(), { Row(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(5.dp)) { Hands.ids.forEach { Box(Modifier.size(4.dp, 28.dp).clip(CircleShape).background(if (Prefs.isOff(it)) p.line2 else p.hand(it))) } } }) { choose(c, "all") }
            }
            T("Or use just one", 13.5f, p.muted, modifier = Modifier.padding(top = 2.dp))
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
                Hands.ids.forEach { h ->
                    val on = c.way == "one" && c.hand == h; val s = RoundedCornerShape(14.dp)
                    Column(Modifier.weight(1f).heightIn(min = 52.dp).clip(s).background(glassy(if (on) p.fill else p.panel)).border(1.dp, if (on) p.accent else p.line, s).tap(role = androidx.compose.ui.semantics.Role.RadioButton, hold = { Nav.go("harness", h) }) { c.hand = h; choose(c, "one"); Prefs.hand = h }.padding(horizontal = 2.dp, vertical = 9.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
                        Box(Modifier.size(18.dp, 4.dp).clip(CircleShape).background(p.hand(h))); T(Hands.short(h), 11.5f, lines = 1)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), Arrangement.spacedBy(8.dp)) {
                Chip(when (Prefs.ask) { "always" -> "Asks before each command"; "risky" -> "Asks before risky steps"; else -> "Never asks" }, line = true, on = Prefs.ask != "never") { Prefs.ask = when (Prefs.ask) { "never" -> "risky"; "risky" -> "always"; else -> "never" } }
                Chip("Effort: " + Prefs.effort.ifBlank { "normal" }, line = true, on = Prefs.effort.isNotEmpty()) { Prefs.effort = when (Prefs.effort) { "" -> "low"; "low" -> "medium"; "medium" -> "high"; else -> "" } }
                Chip(when (c.way) { "mission" -> "Mission on"; else -> "Mission" }, line = true, on = c.way == "mission") { choose(c, if (c.way == "mission") "brain" else "mission") }
                Chip("Design review", line = true, on = c.way == "review") { choose(c, if (c.way == "review") "brain" else "review") }
                Teams.list.forEach { t -> Chip(t.name, line = true, on = c.team == t.id && c.way == "team", icon = Ico.team) { if (c.way == "team" && c.team == t.id) choose(c, "brain") else { c.team = t.id; if (t.project.isNotBlank()) c.project = t.project; c.way = "team" } } }
            }
            if (!Engine.linuxReady()) Panel(color = p.card, pad = 14.dp) { T("The harnesses need Arin's Linux (once, about 5 minutes on Wi-Fi). Until then the brain answers by itself.", 14f); Spacer(Modifier.height(10.dp)); Btn("Install Linux and a harness", kind = Kind.Violet, radius = 14.dp) { Nav.go("harnesses") } }
            else if (Hands.ids.none(Hands::installed)) Panel(color = p.card, pad = 14.dp) { T("No harness is installed yet. The one you pick is installed by itself with your first message.", 14f); Spacer(Modifier.height(10.dp)); Btn("Choose harnesses", kind = Kind.Violet, radius = 14.dp) { Nav.go("harnesses") } }
            if (!api) Panel(color = p.card, pad = 14.dp) { T("Add your Custom API, or use your Claude or ChatGPT login.", 14f); Spacer(Modifier.height(10.dp)); Btn("Add it now", kind = Kind.Violet, radius = 14.dp) { Nav.go("apis") } }
            Spacer(Modifier.height(4.dp))
        }
    }
}
fun choose(c: Chat, way: String) { c.way = way; if (way in setOf("brain", "all", "one")) Prefs.way = way }

@Composable
private fun Way(name: String, sub: String, on: Boolean, modifier: Modifier, art: @Composable () -> Unit, pick: () -> Unit) {
    val p = pal; val s = RoundedCornerShape(20.dp)
    Row(modifier.clip(s).background(glassy(if (on) p.fill else p.panel)).border(1.dp, if (on) p.accent else p.line, s).tap(role = androidx.compose.ui.semantics.Role.RadioButton, onClick = pick).padding(horizontal = 12.dp, vertical = 14.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { art(); Column { T(name, 15.5f, weight = FontWeight.Medium, lines = 1); T(sub, 12.5f, p.soft, lines = 1) } }
}

/** The brain with five harnesses around it. */
@Composable
fun BrainArt(p: Pal, size: androidx.compose.ui.unit.Dp = 38.dp) = androidx.compose.foundation.Canvas(Modifier.size(size)) {
    val r = this.size.width * .36f; drawCircle(p.line2, r, style = androidx.compose.ui.graphics.drawscope.Stroke(density)); drawCircle(p.accent, this.size.width * .16f)
    Hands.ids.forEachIndexed { i, h -> val a = Math.toRadians(-90.0 + i * 72); drawCircle(p.hand(h), this.size.width * .085f, center + androidx.compose.ui.geometry.Offset((r * Math.cos(a)).toFloat(), (r * Math.sin(a)).toFloat())) }
}

// ------------------------------------------------------------------------------------------------ the talk

@Composable
private fun Talked(c: Chat) {
    val st = rememberLazyListState(); val p = pal; val scope = rememberCoroutineScope()
    var stick by remember(c) { mutableStateOf(true) }
    LaunchedEffect(c) { if (c.msgs.isNotEmpty()) st.scrollToItem(c.msgs.size, 0) }
    LaunchedEffect(st.isScrollInProgress) { if (!st.isScrollInProgress) stick = !st.canScrollForward else if (st.lastScrolledBackward) stick = false }
    val l = c.msgs.lastOrNull(); val size = c.msgs.size to ((l?.text?.length ?: 0) + (l?.lanes?.sumOf { it.steps.size * 3 + it.note.length } ?: 0) + (l?.flow?.sumOf { it.text.length + 1 } ?: 0) + (l?.quests?.size ?: 0) + (l?.notes?.size ?: 0))
    LaunchedEffect(size) { if (stick) { st.scrollToItem(c.msgs.size, 0) } }
    LaunchedEffect(c.msgs.size) { stick = true }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), st, PaddingValues(14.dp, 8.dp, 14.dp, 10.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            items(c.msgs, key = { it.id }) { m -> if (m.mine) Mine(c, m) else Answer(c, m) }
            item("end") { Spacer(Modifier.height(1.dp)) }
        }
        if (Prefs.jump && !stick && st.canScrollForward) Row(Modifier.align(Alignment.BottomEnd).padding(12.dp), Arrangement.spacedBy(8.dp)) {
            IconBtn(Ico.up, "Back to your last question", box = 44.dp, bg = p.panel3, size = 20.dp) { scope.launch { val i = c.msgs.indexOfLast { it.mine && c.msgs.indexOf(it) < st.firstVisibleItemIndex }; st.animateScrollToItem(maxOf(0, i)) } }
            IconBtn(Ico.down, "To the end", box = 44.dp, bg = p.panel3, size = 20.dp) { stick = true; scope.launch { st.animateScrollToItem(c.msgs.size) } }
        }
    }
}

@Composable
private fun Mine(c: Chat, m: Msg) = Column(Modifier.fillMaxWidth().padding(start = 38.dp), Arrangement.spacedBy(6.dp), Alignment.End) {
    val p = pal
    m.files.forEach { FileCard(it) }
    if (m.text.isNotBlank()) Box(Modifier.clip(RoundedCornerShape(20.dp, 20.dp, 5.dp, 20.dp)).background(p.bubble).tap(hold = { Nav.sheet { MineMenu(c, m) } }) {}.padding(horizontal = 15.dp, vertical = 11.dp)) { T(androidx.compose.ui.text.AnnotatedString(m.text), 15.5f * Prefs.sizeChat, p.text) }
}

@Composable
private fun MineMenu(c: Chat, m: Msg) = Column(Modifier.padding(8.dp)) {
    RowItem("Copy", icon = Ico.copy) { Nav.closeSheet(); Out.copy(m.text) }
    RowItem("Write it again", "Puts it back in the message box", icon = Ico.edit) { Nav.closeSheet(); c.draft = m.text }
    RowItem("Send it again", icon = Ico.again) { Nav.closeSheet(); Talk.send(c, m.text, m.files.toList()) }
    RowItem("Take back everything after this", "Files go back to how they were, and the later messages go away", icon = Ico.undo) { Nav.closeSheet(); val i = c.msgs.indexOf(m); val a = c.msgs.drop(i).firstOrNull { it.from.isNotEmpty() }; if (c.busy) Nav.say("Stop the work first") else { if (a != null && !a.undone) Talk.undo(c, a); c.draft = m.text; while (c.msgs.size > i) c.msgs.removeAt(c.msgs.lastIndex); Talk.save(c) } }
    RowItem("Make it a one-tap prompt", "It appears when you type /", icon = Ico.bolt) { Nav.closeSheet(); Nav.prompt("Name of the prompt", hint = "for example: fix") { n -> Slash.keep(n, m.text); Nav.say("Type /$n to use it") } }
}

@Composable
fun FileCard(f: FileIn, gone: (() -> Unit)? = null) {
    val p = pal
    val pic = if (f.image) remember(f.path) { runCatching { android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 })?.asImageBitmap() }.getOrNull() } else null
    if (pic != null && gone == null) { androidx.compose.foundation.Image(pic, f.name, Modifier.widthIn(max = 240.dp).heightIn(max = 260.dp).clip(RoundedCornerShape(18.dp)).tap("Open ${f.name}") { Nav.go("open", f.path) }); return }
    Row(Modifier.widthIn(max = 290.dp).clip(RoundedCornerShape(16.dp)).background(p.panel2).tap("Open ${f.name}") { Nav.go("open", f.path) }.padding(start = 12.dp, end = if (gone == null) 14.dp else 2.dp, top = 6.dp, bottom = 6.dp).heightIn(min = 40.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        if (pic != null) androidx.compose.foundation.Image(pic, null, Modifier.size(36.dp).clip(RoundedCornerShape(8.dp)), contentScale = androidx.compose.ui.layout.ContentScale.Crop) else Icon24(if (f.image) Ico.image else Ico.file, p.accent, 22.dp)
        Column(Modifier.weight(1f, false)) { T(f.name, 14f, lines = 1); T(bytes(f.size), 12f, p.muted) }
        if (gone != null) IconBtn(Ico.x, "Remove ${f.name}", p.muted, 18.dp, 40.dp, onClick = gone)
    }
}
fun bytes(b: Long): String = when { b >= 1L shl 30 -> "%.1f GB".format(b / 1073741824.0); b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0); b >= 1024 -> "${b / 1024} KB"; else -> "$b B" }

@Composable
private fun Answer(c: Chat, m: Msg) = Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
    val p = pal; val work = m.state == "working"; val many = m.way == "all" && m.tries.isNotEmpty() || m.by.startsWith("All at once")
    if (m.thought.isNotBlank()) Fold(if (work && m.text.isBlank() && m.lanes.isEmpty()) "Thinking" else "What the brain thought", m.thought, work && m.text.isBlank())
    if (m.said.isNotBlank() && m.said.trim() != m.text.trim()) Rich(m.said, project = c.folder)
    if (m.way == "one" && (m.flow.isNotEmpty() || m.lanes.none { it.steps.isNotEmpty() })) Flow(c, m)
    else if (m.lanes.isNotEmpty()) { if (many) Tries(c, m) else Jobs(c, m) }
    m.notes.filter { it != "Stopped." }.forEach { Row(Modifier.padding(horizontal = 4.dp), Arrangement.spacedBy(9.dp)) { Icon24(if (it.startsWith("You: ")) Ico.chat else Ico.info, p.muted, 17.dp, modifier = Modifier.padding(top = 2.dp)); T(it, 13.5f, p.muted) } }
    if (m.tests.isNotEmpty() && !many) TestCard(m)
    m.quests.forEach { q -> if (q.answer.isEmpty()) AskCard(c, m, q) else if (q.kind != "command") T("${q.title} — ${q.answer}", 13.5f, p.muted, modifier = Modifier.padding(horizontal = 4.dp)) }
    if (m.text.isNotBlank()) { if (m.state == "failed") Panel(color = mix(p.bg, p.warn, .12f), pad = 14.dp) { SelectionContainer { T(m.text, 14.5f) }; FixIt(m.text) } else Rich(m.text, project = c.folder) }
    if (m.end.isNotBlank()) Rich(m.end, project = c.folder)
    m.files.forEach { GivenCard(it) }
    if (m.changed.isNotEmpty()) Changed(c, m)
    if (!work) {
        val last = m === c.last
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconBtn(Ico.copy, "Copy the answer", p.muted, 19.dp, 42.dp) { Out.copy(m.full) }
            IconBtn(if (Reader.now == m.id) Ico.stop else Ico.wave, if (Reader.now == m.id) "Stop reading" else "Read it aloud", if (Reader.now == m.id) p.accent else p.muted, 19.dp, 42.dp, hold = { Reader.page = m.full; Nav.go("reader") }) { Reader.toggle(m.id, m.full) }
            if (last) IconBtn(Ico.again, "Try again", p.muted, 19.dp, 42.dp) { Talk.again(c) }
            IconBtn(Ico.dots, "More for this answer", p.muted, 19.dp, 42.dp) { Nav.sheet { AnswerMenu(c, m) } }
            Spacer(Modifier.weight(1f))
            if (Prefs.showUse) m.use?.let { u -> T(usage(u), 12f, p.muted, lines = 1, modifier = Modifier.tap { Nav.go("usage") }.padding(8.dp)) }
        }
    }
}

/** A chat with one harness: its words and its steps, one after another, as they came. Steps that follow each other fold into one line. */
@Composable
private fun Flow(c: Chat, m: Msg) {
    val work = m.state == "working"; val parts = ArrayList<Any>()  // a Bit, or a list of steps
    m.flow.forEach { b -> if (b.kind == "step" && b.step != null) { val s = b.step; val l = parts.lastOrNull() as? Row1; if (l != null) l.steps += s else parts.add(Row1(arrayListOf(s))) } else if (b.text.isNotBlank()) parts.add(b) }
    if (parts.isEmpty() && work) Row(Modifier.padding(4.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { Busy(16.dp); T(m.lanes.lastOrNull()?.note?.takeIf { it.isNotBlank() && it != "At work" } ?: "Thinking", 14f, pal.muted, lines = 3) }
    parts.forEachIndexed { i, x ->
        val last = work && i == parts.lastIndex
        androidx.compose.runtime.key(i) {
            if (x is Bit) { if (x.kind == "think") Fold(if (last) "Thinking" else "Thought", x.text, last) else Rich(x.text, project = c.folder) }
            else if (x is Row1) Steps(x.steps, last)
        }
    }
}

private class Row1(val steps: ArrayList<Step>)

@Composable
private fun Steps(l: List<Step>, now: Boolean) {
    val p = pal; var open by remember(now) { mutableStateOf(now || !Prefs.foldSteps) }
    Column(Modifier.fillMaxWidth()) {
        if (l.size > 1) Row(Modifier.fillMaxWidth().tap { open = !open }.heightIn(min = 40.dp).padding(horizontal = 4.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
            val bad = l.count { it.state == "fail" }
            if (l.any { it.state == "run" }) Busy(15.dp) else Icon24(Ico.term, p.muted, 16.dp)
            T(whatWasDone(l) + if (bad > 0) ", $bad didn't work" else "", 13.5f, p.muted, FontWeight.Medium, modifier = Modifier.weight(1f)); Icon24(if (open) Ico.down else Ico.next, p.muted, 15.dp)
        }
        if (open || l.size == 1) l.forEach { StepRow(it, true) }
    }
}
private fun whatWasDone(l: List<Step>): String {
    fun n(k: Int, one: String, many: String) = if (k == 0) null else if (k == 1) one else many.replace("#", "$k")
    val e = l.count { it.kind == "edit" }; val r = l.count { it.kind == "read" }; val c = l.count { it.kind == "cmd" }
    return listOfNotNull(n(e, "changed a file", "# changes to files"), n(r, "read a file", "read # files"), n(c, "ran a command", "ran # commands"), n(l.size - e - r - c, "one more step", "# more steps")).joinToString().replaceFirstChar { it.uppercase() }
}

/** "3 requests, 4.1k words in" — short, and what was saved. */
private fun usage(u: org.json.JSONObject): String {
    fun k(n: Long) = if (n >= 1_000_000) "%.1fM".format(n / 1e6) else if (n >= 1000) "%.1fk".format(n / 1e3) else "$n"
    val a = u.optDouble("alone"); val b = u.optDouble("kb"); val less = if (a > b * 1.15 && a > 0) ", ${((1 - b / a) * 100).toInt()}% saved" else ""
    return "${k(u.optLong("in"))} in, ${k(u.optLong("out"))} out$less"
}

/** For failures the owner can mend right here. */
@Composable
private fun FixIt(s: String) {
    val l = s.lowercase()
    val (t, go) = when { "not installed" in l -> "Open Harnesses" to "harnesses"; "choose your custom api" in l || "pick a model" in l || "no custom api" in l -> "Choose the API and model" to "apis"; "linux" in l && "install" in l -> "Install Linux" to "harnesses"; "log in" in l || "login" in l || "token" in l && "expired" in l -> "Open the logins" to "harnesses"; else -> return }
    Spacer(Modifier.height(10.dp)); Btn(t, kind = Kind.Line, radius = 14.dp) { Nav.go(go) }
}

@Composable
private fun Fold(title: String, body: String, open: Boolean = false) {
    var show by remember(open) { mutableStateOf(open) }; val p = pal
    Column {
        Row(Modifier.clip(RoundedCornerShape(12.dp)).tap { show = !show }.heightIn(min = 40.dp).padding(horizontal = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) { if (open) Busy(16.dp); T(title, 13.5f, p.muted, FontWeight.Medium); Icon24(if (show) Ico.down else Ico.next, p.muted, 15.dp) }
        if (show) T(body.takeLast(2600), 13.5f, p.muted, modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
    }
}

/** One Brain: who got which job, and how far it is. */
@Composable
private fun Jobs(c: Chat, m: Msg) {
    val p = pal; var open by remember(m.id) { mutableStateOf(m.state == "working" || !Prefs.foldSteps) }
    LaunchedEffect(m.state) { if (m.state != "working" && Prefs.foldSteps) open = false }
    val work = m.lanes.filter { it.n > 0 }
    Column(Modifier.fillMaxWidth()) {
        if (work.size > 1 || m.plan.size > 1) Row(Modifier.fillMaxWidth().tap { open = !open }.heightIn(min = 44.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Icon24("M4 19L12 5l8 14", p.accent, 20.dp, 2.2f); T(if (m.way == "review") "${work.size} critics looked at it" else "${m.by.ifBlank { "One Brain" }} split this into ${maxOf(m.plan.size, work.size)} jobs", 15f, weight = FontWeight.Medium, modifier = Modifier.weight(1f)); T(if (open) "Hide" else "Show", 13.5f, p.muted)
        }
        if (open || work.size == 1) work.forEach { LaneRow(c, m, it) }
    }
}

@Composable
private fun LaneRow(c: Chat, m: Msg, l: Lane) {
    val p = pal; var open by remember(l) { mutableStateOf(false) }; val work = l.state == "working"
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).tap(hold = { Nav.go("lane", m.id + "/" + l.n) }) { open = !open }.padding(vertical = 6.dp, horizontal = 4.dp)) {
        Row(Modifier, Arrangement.spacedBy(12.dp)) {
            Box(Modifier.padding(top = 5.dp).size(12.dp).clip(CircleShape).background(p.hand(l.hand)))
            Column(Modifier.weight(1f)) { T(l.who.ifBlank { Hands.name(l.hand) }, 14.5f, weight = FontWeight.Medium, lines = 1); T(l.note.ifBlank { l.job }, 13.5f, p.muted, lines = if (open) 8 else 2) }
            T(when (l.state) { "working" -> "Working"; "done" -> if (l.secs > 0) "Done, ${time(l.secs)}" else "Done"; "failed" -> "Didn't work"; else -> "Stopped" }, 13f, when (l.state) { "working" -> p.text; "done" -> p.ok; "failed" -> p.warn; else -> p.muted })
        }
        val steps = l.steps.filter { it.kind != "text" }
        if (work && !open) steps.lastOrNull()?.let { StepRow(it, false) }
        AnimatedVisibility(open) { Column(Modifier.padding(top = 6.dp), Arrangement.spacedBy(6.dp)) {
            if (l.job.isNotBlank()) T("Its job: " + l.job, 13f, p.soft, lines = 8)
            steps.takeLast(60).forEach { StepRow(it, true) }
            if (l.said.isNotBlank()) T(l.said.takeLast(1200), 13f, p.muted)
            Row(Modifier, Arrangement.spacedBy(8.dp)) { Chip("Everything it did", icon = Ico.full) { Nav.go("lane", m.id + "/" + l.n) }; if (work) Chip("Stop this one", icon = Ico.stop) { Talk.stop(c, l.n) } }
        } }
    }
}
fun time(s: Double) = if (s < 60) "${s.toInt()} s" else "${(s / 60).toInt()}:${"%02d".format((s % 60).toInt())}"

@Composable
fun StepRow(s: Step, more: Boolean) {
    val p = pal; var open by remember(s) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(12.dp)).background(p.panel).tap { open = !open && more || !open }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            if (s.state == "run") Busy(15.dp) else Icon24(when (s.kind) { "edit" -> Ico.edit; "read" -> Ico.eye; "cmd" -> Ico.term; else -> Ico.bolt }, if (s.state == "fail") p.warn else p.muted, 16.dp)
            Mono(s.title.ifBlank { s.kind }.lineSequence().first(), 12.5f, lines = if (open) 6 else 1, modifier = Modifier.weight(1f))
            val c = s.code; if (s.state == "fail") T(if (c != null) "stopped, $c" else "failed", 12f, p.warn) else if (s.state == "run") { var t by remember(s) { mutableStateOf(0) }; LaunchedEffect(s) { while (true) { t = ((System.currentTimeMillis() - s.born) / 1000).toInt(); kotlinx.coroutines.delay(1000) } }; if (t >= 2) T(time(t.toDouble()), 12f, p.muted) } else if (s.secs >= 1) T(time(s.secs), 12f, p.muted)
        }
        if (open) Column(Modifier.fillMaxWidth().background(p.code).horizontalScroll(rememberScrollState()).padding(12.dp)) {
            if (s.diff.isNotBlank()) T(remember(s.diff, p) { Hue.diff(s.diff.take(12000), p) }, 12f, font = Fonts.of(Prefs.fontCode)) else SelectionContainer { Mono((if (s.title.contains('\n')) s.title + "\n\n" else "") + s.out.ifBlank { if (s.state == "run") "Running…" else "It printed nothing" }.takeLast(8000), 12f, p.soft) }
        }
    }
}

/** All at once: every try with its tests, and the one that was used. */
@Composable
private fun Tries(c: Chat, m: Msg) {
    val p = pal; val work = m.state == "working"; val l = m.lanes.filter { it.n > 0 }
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(5.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Row(Modifier, Arrangement.spacedBy(2.dp)) { l.take(5).forEach { Box(Modifier.size(2.5.dp, 16.dp).background(p.hand(it.hand))) } }
            val split = m.by.contains("split")
            T(if (work) "${l.count { it.state == "working" }} of ${l.size} at work" else if (split) "${l.size} parts, made at the same time" else "All ${listOf("", "one", "two", "three", "four", "five").getOrElse(l.size) { "" + l.size }} tried it", 15f, weight = FontWeight.Medium, modifier = Modifier.weight(1f))
            if (work && l.any { it.state == "done" }) T("Don't wait", 13.5f, p.accent, FontWeight.Medium, modifier = Modifier.tap { Talk.enough(c) }.padding(8.dp)) else if (!work && m === c.last) T("Try again", 13.5f, p.accent, FontWeight.Medium, modifier = Modifier.tap { Talk.again(c) }.padding(8.dp))
        }
        l.forEach { x ->
            val win = m.pick == x.hand && !work; val s = RoundedCornerShape(16.dp)
            Column(Modifier.fillMaxWidth().clip(s).background(if (win) p.fill else p.panel).border(1.dp, if (win) p.accent else Color.Transparent, s).tap(hold = { Nav.go("lane", m.id + "/" + x.n) }) { Nav.sheet { TrySheet(c, m, x) } }.padding(horizontal = 13.dp, vertical = 9.dp)) {
                Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Box(Modifier.size(4.dp, 28.dp).clip(CircleShape).background(p.hand(x.hand)))
                    Column(Modifier.weight(1f)) { T(x.who.ifBlank { Hands.name(x.hand) }, 14.5f, weight = FontWeight.Medium); T((if (x.files > 0) "${x.files} file${if (x.files == 1) "" else "s"}. " else "") + x.note + if (win) " Arin's pick." else "", 13f, p.muted, lines = 2) }
                    if (x.state == "working") Busy(16.dp) else T(if (x.tests.isNotEmpty()) x.tests + " pass" else when (x.state) { "done" -> "Done"; "stopped" -> "Not needed"; else -> "No fix" }, 13f, if (x.pass == true) p.ok else if (x.pass == false) p.warn else p.muted)
                }
                if (x.state == "working") x.steps.lastOrNull()?.let { StepRow(it, false) }
            }
        }
        if (m.why.isNotBlank() && !work) T(m.why.replaceFirstChar { it.uppercase() }, 13.5f, p.muted, modifier = Modifier.padding(4.dp))
    }
}

@Composable
private fun TrySheet(c: Chat, m: Msg, x: Lane) = Column(Modifier.padding(horizontal = 14.dp, vertical = 4.dp).verticalScroll(rememberScrollState())) {
    Head(x.who.ifBlank { Hands.name(x.hand) }, 20f); Hint(x.said.ifBlank { x.note }.take(1500))
    if (x.hand in m.tries) { RowItem("See its change", icon = Ico.eye, arrow = true) { Nav.go("diff", "${c.id}|hand|${x.hand}") }; if (m.pick != x.hand && c.last === m) RowItem("Use this result instead", "Your project gets this one. The other change is taken back.", icon = Ico.check) { Nav.closeSheet(); Talk.use(c, m, x.hand) } }
    RowItem("Everything it did", icon = Ico.full, arrow = true) { Nav.go("lane", m.id + "/" + x.n) }
    if (x.state == "working") RowItem("Stop this one", icon = Ico.stop) { Nav.closeSheet(); Talk.stop(c, x.n) }
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun TestCard(m: Msg) {
    val p = pal; var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(p.panel).tap { open = !open }) {
        Row(Modifier.fillMaxWidth().background(p.panel2).padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { Mono(m.testOut.lineSequence().firstOrNull().orEmpty().ifBlank { "tests" }, 13f, lines = 1, modifier = Modifier.weight(1f)); T(m.tests + " pass", 13f, if (m.pass == true) p.ok else p.warn) }
        if (open) Mono(m.testOut.substringAfter('\n').takeLast(1500), 12f, p.soft, Modifier.padding(14.dp))
    }
}

/** The violet card: the work waits for the owner. */
@Composable
private fun AskCard(c: Chat, m: Msg, q: Quest) {
    val p = pal; var own by remember { mutableStateOf("") }
    Panel(color = p.card, pad = 14.dp) {
        T(if (q.kind == "command") q.wish() else q.title, 15f, weight = FontWeight.Medium)
        if (q.kind == "command") Mono(q.title, 13f, p.soft, Modifier.padding(top = 6.dp), lines = 8) else if (q.kind == "apply") T("Your project has not changed yet.", 13.5f, p.soft) else if (q.body.isNotBlank()) T(q.body, 13.5f, p.soft)
        Spacer(Modifier.height(12.dp))
        when (q.kind) {
            "command" -> Row(Modifier, Arrangement.spacedBy(8.dp)) { Btn("Allow once", Modifier.weight(1.1f), Kind.Violet, radius = 13.dp) { Talk.answer(c, q, "yes") }; Btn("Always", Modifier.weight(1f), Kind.VioletLine, radius = 13.dp) { Talk.answer(c, q, "always") }; Btn("Don't", Modifier.weight(1f), Kind.VioletLine, radius = 13.dp) { Talk.answer(c, q, "no") } }
            "apply" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier, Arrangement.spacedBy(8.dp)) { val h = q.options.firstOrNull() ?: "yes"; Btn("Use ${Hands.short(h)}'s", Modifier.weight(1.2f), Kind.Violet, radius = 13.dp) { Talk.answer(c, q, h) }; Btn("See changes", Modifier.weight(1f), Kind.VioletLine, radius = 13.dp) { Nav.go("diff", "${c.id}|hand|$h") } }
                Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { q.options.drop(1).filter { it != "no" }.forEach { h -> Chip("Use ${Hands.short(h)}'s") { Talk.answer(c, q, h) } }; Chip("Change nothing") { Talk.answer(c, q, "no") } }
            }
            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { q.options.forEach { o -> Btn(o, Modifier.fillMaxWidth(), Kind.VioletLine, radius = 13.dp) { Talk.answer(c, q, o) } }; Field(own, { own = it }, "Or write your answer", color = p.card2, onDone = { if (own.isNotBlank()) Talk.answer(c, q, "note", own) }) }
        }
    }
}

@Composable
private fun Changed(c: Chat, m: Msg) {
    val p = pal; var all by remember { mutableStateOf(false) }
    Panel {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) { T(if (m.undone) "Taken back" else "${m.changed.size} file${if (m.changed.size == 1) "" else "s"} changed", 14.5f, weight = FontWeight.Medium, modifier = Modifier.weight(1f)); T("See changes", 13.5f, p.accent, FontWeight.Medium, modifier = Modifier.tap { Nav.go("diff", "${c.id}|points|${m.from}|${m.to}") }.padding(12.dp)); T(if (m.undone) "Bring back" else "Undo", 13.5f, p.accent, FontWeight.Medium, modifier = Modifier.tap { Talk.undo(c, m) }.padding(start = 4.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)) }
        (if (all) m.changed.toList() else m.changed.take(4)).forEach { (how, f) -> Row(Modifier.fillMaxWidth().tap { Nav.go("open", Engine.file(c.folder + "/" + f).path) }.padding(horizontal = 14.dp, vertical = 8.dp), Arrangement.spacedBy(10.dp)) { T(when (how.take(1)) { "A" -> "new"; "D" -> "gone"; else -> "edited" }, 12.5f, when (how.take(1)) { "A" -> p.ok; "D" -> p.warn; else -> p.amber }, modifier = Modifier.width(44.dp)); Mono(f, 13f, lines = 1) } }
        if (m.changed.size > 4) T(if (all) "Show less" else "${m.changed.size - 4} more", 13.5f, p.accent, modifier = Modifier.tap { all = !all }.padding(horizontal = 14.dp, vertical = 10.dp))
        val page = m.changed.map { it.second }.firstOrNull { it.endsWith("index.html") } ?: m.changed.map { it.second }.firstOrNull { it.endsWith(".html") }
        if (page != null) Btn("Open the page", Modifier.padding(12.dp).fillMaxWidth(), Kind.Soft, Ico.play, radius = 13.dp) { Nav.go("preview", c.folder + "/" + page) }
    }
}

@Composable
private fun AnswerMenu(c: Chat, m: Msg) = Column(Modifier.padding(8.dp).verticalScroll(rememberScrollState())) {
    RowItem("Read it in the reader", "Large letters, one sentence after another", icon = Ico.book) { Nav.closeSheet(); Reader.page = m.full; Nav.go("reader") }
    RowItem("Keep it as a note", icon = Ico.note) { Nav.closeSheet(); Notes.add(m.full); Nav.say("Kept in Notes") }
    RowItem("Go on from here in a new chat", "This chat stays as it is", icon = Ico.git) { Nav.closeSheet(); Talk.branch(c, m); Nav.say("This is the new chat") }
    RowItem("Share", icon = Ico.share) { Nav.closeSheet(); Out.share(emptyList(), m.full) }
    RowItem("Translate", icon = Ico.globe) { Nav.closeSheet(); Talk.send(c, "Translate your last answer into " + java.util.Locale.getDefault().displayLanguage + ".") }
    RowItem("Copy as plain text", icon = Ico.copy) { Nav.closeSheet(); Out.copy(Reader.plain(m.full)) }
    if (c.team.isNotBlank()) Row { RowItem("Good work", icon = Ico.thumb) { Nav.closeSheet(); Teams.thumb(c, m, true) } }
    if (c.team.isNotBlank()) RowItem("Not good", "The team remembers what to do better", icon = Ico.thumbDown) { Nav.closeSheet(); Nav.prompt("What should be better?", lines = 2) { Teams.thumb(c, m, false, it) } }
}

@Composable
fun ChatMenu(c: Chat) = Column(Modifier.padding(8.dp).verticalScroll(rememberScrollState())) {
    RowItem("Who does the work", c.label, icon = Ico.hub, arrow = true) { Nav.closeSheet(); Nav.sheet { Picker(c) } }
    RowItem("Project", if (c.project.isBlank()) "The chat's own folder" else c.project, icon = Ico.folder, arrow = true) { Nav.closeSheet(); Nav.sheet { ProjectSheet(c) } }
    RowItem("Files of this chat", icon = Ico.tree, arrow = true) { Nav.go("code", c.folder) }
    RowItem("Undo points", "Go back to any moment of this chat", icon = Ico.undo, arrow = true) { Nav.go("points", c.id) }
    RowItem("What the harnesses remember here", icon = Ico.mark, arrow = true) { Nav.go("chat-notes", c.id) }
    RowItem("Search in this chat", icon = Ico.search, arrow = true) { Nav.go("find-chat", c.id) }
    RowItem("New name", icon = Ico.edit) { Nav.closeSheet(); Nav.prompt("Name of this chat", c.title) { if (it.isNotBlank()) { c.title = it; c.named = true; Talk.save(c) } } }
    RowItem(if (c.pinned) "Unpin" else "Pin to the top", icon = Ico.pin) { Nav.closeSheet(); c.pinned = !c.pinned; Talk.save(c) }
    RowItem("Icon on the home screen", icon = Ico.phone) { Nav.closeSheet(); Pins.pin("chat-" + c.id, c.title, "chat", c.id, Pins.picture(Ico.chat, 0xFF14524E.toInt(), c.title.take(1).uppercase())) }
    RowItem("Export", "Text, a web page, or a file you can bring back", icon = Ico.share, arrow = true) { Nav.closeSheet(); Nav.sheet { ExportSheet(c) } }
    RowItem(if (c.archived) "Bring back from the archive" else "Archive", icon = Ico.box) { Nav.closeSheet(); c.archived = !c.archived; Talk.save(c); if (c.archived) { Talk.new(""); Nav.say("In the archive") } }
    RowItem("Delete", icon = Ico.bin, tint = pal.warn) { Nav.closeSheet(); Nav.confirm("Delete “${c.title}”?", "Its messages and undo points are removed. Files in a project folder stay.", "Delete", danger = true) { Talk.delete(c) } }
}

@Composable
private fun ExportSheet(c: Chat) = Column(Modifier.padding(8.dp)) {
    val n = c.title.replace(Regex("[^\\p{L}\\d ._-]"), "").trim().ifBlank { "chat" }
    RowItem("Text with marks (.md)", icon = Ico.file) { Nav.closeSheet(); Out.shareText("$n.md", Talk.markdown(c)) }
    RowItem("Plain text (.txt)", icon = Ico.file) { Nav.closeSheet(); Out.shareText("$n.txt", Reader.plain(Talk.markdown(c))) }
    RowItem("Web page (.html)", "Opens in any browser", icon = Ico.globe) { Nav.closeSheet(); Out.shareText("$n.html", html(c)) }
    RowItem("PDF", "Android's own print window: choose “Save as PDF”", icon = Ico.file) { Nav.closeSheet(); print(c) }
    RowItem("A file Arin can bring back (.json)", icon = Ico.again) { Nav.closeSheet(); Out.shareText("$n.json", Talk.jsonOf(c)) }
    RowItem("Copy everything", icon = Ico.copy) { Nav.closeSheet(); Out.copy(Talk.markdown(c)) }
}
private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
private fun html(c: Chat) = "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'><title>${esc(c.title)}</title><style>body{font:16px/1.55 system-ui;max-width:46em;margin:2em auto;padding:0 1em;color:#111827}.q{background:#d7f3ef;border-radius:16px;padding:.8em 1em;white-space:pre-wrap}.a{white-space:pre-wrap;margin:1em 0 2em}small{color:#5b6574}</style><h1>${esc(c.title)}</h1>" + c.msgs.joinToString("") { if (it.mine) "<div class=q>${esc(it.text)}</div>" else "<div class=a><small>${esc(it.by)}</small><br>${esc(it.full)}</div>" }
private fun print(c: Chat) = onMain {
    val a = Nav.activity.get() ?: return@onMain; val w = android.webkit.WebView(a)
    w.webViewClient = object : android.webkit.WebViewClient() { override fun onPageFinished(v: android.webkit.WebView, u: String) { runCatching { (a.getSystemService(android.content.Context.PRINT_SERVICE) as android.print.PrintManager).print(c.title, v.createPrintDocumentAdapter(c.title), null) } } }
    w.loadDataWithBaseURL(null, html(c), "text/html", "utf-8", null)
}

// ------------------------------------------------------------------------------------------------ the message box

@Composable
private fun Composer(c: Chat) {
    val p = pal; var v by remember(c) { mutableStateOf(TextFieldValue(c.draft, TextRange(c.draft.length))) }; val scope = rememberCoroutineScope(); var big by remember { mutableStateOf(false) }
    LaunchedEffect(c.draft) { if (c.draft != v.text) v = TextFieldValue(c.draft, TextRange(c.draft.length)) }
    fun set(x: TextFieldValue) { v = x; c.draft = x.text }
    fun send(queue: Boolean = false) { val t = v.text.trim(); if (t.isEmpty() && c.draftFiles.isEmpty()) return; val f = c.draftFiles.toList(); set(TextFieldValue("")); c.draftFiles.clear(); big = false; Talk.send(c, t, f, queue) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), Arrangement.spacedBy(6.dp)) {
        c.queue.toList().forEach { q -> Panel { Row(Modifier.padding(start = 14.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) { T("Next up", 12.5f, p.muted); T(q.text.ifBlank { q.files.firstOrNull()?.name.orEmpty() }, 14f, lines = 1, modifier = Modifier.weight(1f).tap("Change it") { c.queue.remove(q); set(TextFieldValue(q.text, TextRange(q.text.length))); c.draftFiles += q.files }); T("Send now", 13.5f, p.accent, FontWeight.Medium, modifier = Modifier.tap { c.queue.remove(q); Talk.send(c, q.text) }.padding(8.dp)); IconBtn(Ico.x, "Remove from the row", p.muted, 17.dp, 42.dp) { c.queue.remove(q) } } } }
        if (c.busy) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Busy(19.dp); val w = c.last?.lanes?.filter { it.state == "working" && (it.n > 0 || it.note.isNotBlank()) }.orEmpty()
            T(when { c.waiting != null -> "Waiting for your answer"; w.size > 1 -> w.joinToString { it.who.ifBlank { Hands.short(it.hand) } } + " at work"; w.size == 1 -> w[0].who.ifBlank { Hands.name(w[0].hand) } + ": " + w[0].note.ifBlank { "working" }; c.way == "one" -> Hands.name(c.hand) + " is thinking"; else -> "The brain is thinking" }, 13.5f, lines = 1, modifier = Modifier.weight(1f))
            var now by remember { mutableStateOf(System.currentTimeMillis()) }; LaunchedEffect(c.since) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
            T(time((now - c.since).coerceAtLeast(0) / 1000.0), 13f, p.muted)
        }
        if (Prefs.home == "ask") Pills(c)
        Suggest(c, v, ::set)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(glassy(p.panel2)).then(if (c.temp) Modifier.border(1.dp, p.line2, RoundedCornerShape(26.dp)) else Modifier)) {
            if (c.draftFiles.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 12.dp), Arrangement.spacedBy(8.dp)) { c.draftFiles.toList().forEach { f -> FileCard(f) { c.draftFiles.remove(f) } } }
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp, top = 6.dp)) {
                Box(Modifier.weight(1f).heightIn(min = 44.dp, max = if (big) 460.dp else 190.dp).padding(vertical = 10.dp)) {
                    if (v.text.isEmpty()) T(when { c.busy -> "Steer it, or hold Send to queue"; c.way == "all" -> "Message all of them"; c.way == "one" -> "Message " + Hands.name(c.hand); c.way == "team" -> "Message the team, @ for one"; else -> "Message Arin" }, 16f, p.muted, lines = 1)
                    BasicTextField(v, ::set, Modifier.fillMaxWidth().semantics { contentDescription = "Message" }, textStyle = TextStyle(p.text, 16.sp, fontFamily = Fonts.of(Prefs.fontApp), lineHeight = 22.sp), cursorBrush = SolidColor(p.accent), minLines = if (big) 12 else 1,
                        keyboardOptions = KeyboardOptions(capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Sentences, imeAction = if (Prefs.enterSends) ImeAction.Send else ImeAction.Default), keyboardActions = KeyboardActions(onSend = { send() }))
                }
                if (v.text.length > 90 || big) IconBtn(if (big) Ico.down else Ico.full, if (big) "Smaller box" else "Large box", p.muted, 18.dp, 42.dp) { big = !big }
            }
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 6.dp, bottom = 6.dp), Arrangement.spacedBy(2.dp), Alignment.CenterVertically) {
                IconBtn(Ico.plus, "Add a file, a photo or a tool") { Nav.sheet { PlusSheet(c) } }
                val (a, model) = remember(Nav.sheets.size, Nav.now, c.way, Engine.saved) { Engine.brain() }
                Box(Modifier.weight(1f)) { Row(Modifier.clip(CircleShape).background(p.panel3).tap("Who does the work and with which model") { Nav.sheet { Picker(c) } }.heightIn(min = 38.dp).padding(horizontal = 13.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                    T(if (Prefs.brainLogin.isNotEmpty() && c.way != "one") (if (Prefs.brainLogin == "codex") "ChatGPT login" else "Claude login") else a?.name ?: "Add your API", 13f, weight = FontWeight.Medium, lines = 1, modifier = Modifier.weight(1f, false)); if (model.isNotBlank() && Prefs.brainLogin.isEmpty()) T(model.substringAfterLast('/'), 13f, p.muted, lines = 1, modifier = Modifier.weight(1f, false)); Icon24(Ico.down, p.muted, 14.dp)
                } }
                IconBtn(Ico.wave, "Dictate", if (Dictate.on) p.accent else p.text, 21.dp) { Dictate.toggle({ t -> set(TextFieldValue(t, TextRange(t.length))) }, v.text) { send() } }
                val some = v.text.isNotBlank() || c.draftFiles.isNotEmpty()
                when {
                    some -> Box(Modifier.size(46.dp).clip(CircleShape).background(p.accent).tap(if (c.busy) "Send now to the harnesses. Hold to put it in the row." else "Send", hold = { send(true); if (c.busy) Nav.say("It comes after this work") }) { send() }, Alignment.Center) { Icon24(Ico.up, p.onAccent, 22.dp, 2.3f) }
                    c.busy -> Box(Modifier.size(46.dp).clip(CircleShape).background(p.text).tap("Stop") { Talk.stop(c) }, Alignment.Center) { Box(Modifier.size(15.dp).clip(RoundedCornerShape(4.dp)).background(p.bg)) }
                    else -> Box(Modifier.size(46.dp).clip(CircleShape).background(p.accent).tap("Talk to Arin") { Nav.need(android.Manifest.permission.RECORD_AUDIO) { if (it) { Launch.voicePending = true; Overlay.aside = true } } }, Alignment.Center) { Icon24(Ico.mic, p.onAccent, 22.dp, 2.1f) }
                }
            }
        }
        if (Dictate.on) T("Listening. Say “${Prefs.sendWords}” to send, “${Prefs.cancelWords}” to start over.", 13f, p.accent, modifier = Modifier.padding(horizontal = 8.dp))
    }
}

/** While typing: files after @, commands and own prompts after /. */
@Composable
private fun Suggest(c: Chat, v: TextFieldValue, set: (TextFieldValue) -> Unit) {
    val p = pal; val before = v.text.take(v.selection.start); val at = Regex("(?:^|\\s)@([\\w./-]{0,40})$").find(before)?.groupValues?.get(1)
    var files by remember(c) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(at != null) { if (at != null) files = withContext(Dispatchers.IO) { Proj.files(c.folder, 1500) } }
    val rows: List<Triple<String, String, () -> Unit>> = when {
        at != null -> (if (c.way == "team") Teams.find(c.team)?.members.orEmpty().filter { it.name.contains(at, true) }.map { m -> Triple("@" + m.name, m.role) { val s = before.dropLast(at.length) + m.name + " "; set(TextFieldValue(s + v.text.drop(v.selection.start), TextRange(s.length))) } } else emptyList()) +
            files.filter { it.contains(at, true) }.sortedBy { it.length }.take(6).map { f -> Triple(f.substringAfterLast('/'), f) { val s = before.dropLast(at.length + 1) + f + " "; set(TextFieldValue(s + v.text.drop(v.selection.start), TextRange(s.length))) } }
        v.text.startsWith("/") && !v.text.contains('\n') && !v.text.contains(' ') -> Slash.all().filter { it.name.startsWith(v.text.drop(1), true) }.take(7).map { s -> Triple("/" + s.name, s.about) { if (s.text != null) set(TextFieldValue(s.text, TextRange(s.text.length))) else if (s.more) set(TextFieldValue("/" + s.name + " ", TextRange(s.name.length + 2))) else { set(TextFieldValue("")); Slash.run(c, "/" + s.name) } } }
        else -> emptyList()
    }
    if (rows.isNotEmpty()) Panel(color = p.panel2) { rows.forEach { (a, b, f) -> Row(Modifier.fillMaxWidth().tap(onClick = f).heightIn(min = 44.dp).padding(horizontal = 14.dp, vertical = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { T(a, 14f, weight = FontWeight.Medium, lines = 1); T(b, 13f, p.muted, lines = 1, modifier = Modifier.weight(1f)) } } }
}

@Composable
private fun PlusSheet(c: Chat) = Column(Modifier.padding(horizontal = 14.dp, vertical = 4.dp).verticalScroll(rememberScrollState())) {
    fun take(mime: String) { Nav.closeSheet(); Nav.pick(mime) { l -> onMain { l.forEach { u -> Talk.bring(c, u)?.let { c.draftFiles += it } } } } }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { Tile("Photo", Ico.image, Modifier.weight(1f)) { take("image/*") }; Tile("Camera", Ico.eye, Modifier.weight(1f)) { Nav.closeSheet(); Shots.camera { f -> onMain { Talk.bring(c, f)?.let { c.draftFiles += it } } } }; Tile("File", Ico.file, Modifier.weight(1f)) { take("*/*") }; Tile("App", Ico.phone, Modifier.weight(1f)) { Nav.closeSheet(); Nav.sheet { AppPick { a -> onMain { Shots.apk(c, a) } } } } }
    Spacer(Modifier.height(8.dp))
    Panel(color = pal.panel2) {
        RowItem("Paste the clipboard", icon = Ico.copy) { Nav.closeSheet(); val t = Out.clip(); if (t.isBlank()) Nav.say("The clipboard is empty") else c.draft = (c.draft + "\n" + t).trim() }; Line(16.dp)
        RowItem("Voice note", "Recorded, written down and sent as text", icon = Ico.mic) { Nav.closeSheet(); Nav.sheet { VoiceNote(c) } }; Line(16.dp)
        RowItem("Note or list", icon = Ico.note, arrow = true) { Nav.closeSheet(); Nav.sheet { NotePick { n -> c.draft = (c.draft + "\n" + n).trim() } } }; Line(16.dp)
        RowItem("Skills", Skills.on().size.let { if (it == 0) "None on" else "$it on" }, icon = Ico.book, arrow = true) { Nav.go("skills") }; Line(16.dp)
        RowItem("Plugins", Plugins.count(), icon = Ico.plug, arrow = true) { Nav.go("plugins") }; Line(16.dp)
        RowItem("Web page or address", "Reads the page and adds its text", icon = Ico.globe) { Nav.closeSheet(); Nav.prompt("Address of the page", hint = "https://") { u -> onMain { Nav.say("Reading the page"); val t = withContext(Dispatchers.IO) { runCatching { com.arin.builder.WebTools.fetch(Web.address(u)) }.getOrDefault("") }; if (t.isBlank()) Nav.say("That page could not be read") else c.draft = (c.draft + "\n\nThe page $u says:\n" + t.take(8000)).trim() } } }
    }
    Spacer(Modifier.height(14.dp))
}

@Composable
fun Tile(name: String, icon: String, modifier: Modifier = Modifier, tint: Color = pal.accent, dot: Boolean = false, tall: Boolean = false, hold: (() -> Unit)? = null, onClick: () -> Unit) = Box(modifier) {
    val p = pal
    Column(Modifier.fillMaxWidth().then(if (tall) Modifier.fillMaxHeight() else Modifier).heightIn(min = 76.dp).clip(RoundedCornerShape(18.dp)).background(glassy(if (Nav.sheets.isEmpty()) p.panel else p.panel2)).tap(hold = hold, onClick = onClick).padding(horizontal = 4.dp, vertical = 14.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) { Icon24(icon, tint, 23.dp); T(name, 12.5f, lines = 2, align = TextAlign.Center) }
    if (dot) Box(Modifier.align(Alignment.TopEnd).padding(9.dp).size(7.dp).clip(CircleShape).background(p.second))
}
