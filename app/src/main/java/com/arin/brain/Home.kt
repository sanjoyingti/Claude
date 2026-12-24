package com.arin.brain

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.arin.chat.ChatViewModel
import com.arin.design.ArinMark
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/** The page of a new chat in the order the owner knows from AntiGem: a question in the middle, the agents, and the quick switches. */
@Composable
fun AskHome(c: Chat) = Column(Modifier.fillMaxSize()) {
    val p = pal; val api = remember(Engine.saved, Nav.now) { Engine.apis().isNotEmpty() } || Prefs.brainLogin.isNotEmpty()
    LaunchedEffect(Unit) { runCatching { Hands.refresh() } }
    Column(Modifier.weight(1f).fillMaxWidth().padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Head(if (c.way == "team") "What should ${c.label} do?" else "How can I help you today?", 23f)
        Spacer(Modifier.height(8.dp)); T("Ask a question, brainstorm ideas, or start coding", 14.5f, p.muted, align = TextAlign.Center)
    }
    if (!api) Panel(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), p.card, 14.dp) { T("Add your Custom API, or use your Claude or ChatGPT login.", 14f); Spacer(Modifier.height(10.dp)); Btn("Add it now", kind = Kind.Violet, radius = 14.dp) { Nav.go("apis") } }
    if (!Engine.linuxReady()) Panel(Modifier.padding(horizontal = 14.dp, vertical = 4.dp), p.card, 14.dp) { T("The agents need Arin's Linux, once.", 14f); Spacer(Modifier.height(10.dp)); Btn("Install it", kind = Kind.Violet, radius = 14.dp) { Nav.go("harnesses") } }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        Hands.on.forEach { h -> AgentDot(Hands.short(h), p.hand(h), c.way == "one" && c.hand == h, if (Hands.installed(h)) p.ok else p.warn, { Nav.go("harness", h) }) { c.hand = h; Prefs.hand = h; choose(c, "one") } }
        AgentDot("One Brain", p.accent, c.way == "brain", null) { choose(c, "brain") }
        AgentDot("All at once", p.second, c.way == "all", null) { choose(c, "all") }
    }
}

@Composable
private fun AgentDot(name: String, tint: Color, on: Boolean, dot: Color?, hold: (() -> Unit)? = null, pick: () -> Unit) = Column(Modifier.widthIn(min = 60.dp).tap(name, hold = hold, role = androidx.compose.ui.semantics.Role.RadioButton, onClick = pick), Arrangement.spacedBy(5.dp), Alignment.CenterHorizontally) {
    val p = pal
    Box {
        Box(Modifier.size(50.dp).clip(CircleShape).background(mix(p.bg, tint, .2f)).border(if (on) 2.dp else 0.dp, if (on) p.accent else Color.Transparent, CircleShape), Alignment.Center) {
            if (name == "One Brain") BrainArt(p, 30.dp) else if (name == "All at once") Icon24(Ico.hub, tint, 24.dp) else Head(name.take(1), 21f, color = tint)
        }
        if (dot != null) Box(Modifier.align(Alignment.BottomEnd).size(13.dp).clip(CircleShape).background(p.bg).padding(2.dp).clip(CircleShape).background(dot))
    }
    T(name, 12f, if (on) p.text else p.muted, if (on) FontWeight.Medium else FontWeight.Normal, lines = 1)
}

/** The quick switches over the message box. */
@Composable
fun Pills(c: Chat) = Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
    Chip(when (Prefs.ask) { "always" -> "Ask me first"; "risky" -> "Ask when risky"; else -> "Turbo" }, Prefs.ask == "never", Ico.bolt, line = true) { Prefs.ask = when (Prefs.ask) { "never" -> "risky"; "risky" -> "always"; else -> "never" } }
    Chip("Thinking: " + when (Prefs.effort) { "low" -> "low"; "medium" -> "medium"; "high" -> "high"; else -> "normal" }, Prefs.effort.isNotEmpty(), Ico.star, line = true) { Prefs.effort = when (Prefs.effort) { "" -> "low"; "low" -> "medium"; "medium" -> "high"; else -> "" } }
    Chip("Browser", icon = Ico.globe, line = true) { Nav.go("browser") }
    Chip("Mission", c.way == "mission", line = true) { choose(c, if (c.way == "mission") Prefs.way else "mission") }
    Chip("Design review", c.way == "review", line = true) { choose(c, if (c.way == "review") Prefs.way else "review") }
    Teams.list.forEach { t -> Chip(t.name, c.team == t.id && c.way == "team", Ico.team, line = true) { if (c.way == "team" && c.team == t.id) choose(c, Prefs.way) else { c.team = t.id; if (t.project.isNotBlank()) c.project = t.project; c.way = "team" } } }
}

/** The floating button at the edge: the owner's own pages from everywhere. */
@Composable
fun Pill() = BoxWithConstraints(Modifier.fillMaxSize()) {
    var y by remember { mutableFloatStateOf(Prefs.raw("pill_y").toFloatOrNull() ?: .48f) }; var dx by remember { mutableFloatStateOf(0f) }
    val h = with(LocalDensity.current) { (maxHeight - 48.dp).toPx() }; val w = with(LocalDensity.current) { maxWidth.toPx() }
    Box(Modifier.align(if (Prefs.pillLeft) Alignment.TopStart else Alignment.TopEnd).offset { IntOffset(dx.roundToInt(), (y * h).roundToInt()) }.padding(horizontal = 6.dp).size(44.dp).clip(CircleShape).background(pal.panel).border(1.dp, pal.line2, CircleShape)
        .semantics { contentDescription = "Quick pages" }
        .pointerInput(h) { detectDragGestures(onDragEnd = { if (kotlin.math.abs(dx) > w / 2) Prefs.pillLeft = !Prefs.pillLeft; dx = 0f; Prefs.raw("pill_y", "$y") }) { c, d -> c.consume(); y = (y + d.y / h).coerceIn(.06f, .92f); dx += d.x } }
        .pointerInput(Unit) { detectTapGestures { Nav.sheet { PillSheet() } } }, Alignment.Center) { Icon24(Ico.star, pal.accent, 21.dp) }
}
val pillDoors: List<Door> get() = doors.flatMap { it.third } + Door("Chat", Ico.chat, true, "chat") + Door("All pages", Ico.pages, true, "pages") + Door("Settings", Ico.tune, true, "settings")

@Composable
private fun PillSheet() = Column(Modifier.padding(horizontal = 14.dp).verticalScroll(rememberScrollState())) {
    val l = Prefs.pillPages.split(',').mapNotNull { id -> pillDoors.firstOrNull { it.to == id } }
    Row(verticalAlignment = Alignment.CenterVertically) { Head("Pages", 20f, Modifier.weight(1f)); T("Choose", 14f, pal.accent, FontWeight.Medium, modifier = Modifier.tap { Nav.go("set", "pills") }.padding(10.dp)) }
    Grid(l) { Nav.closeSheet(); open(it) }; Spacer(Modifier.height(14.dp))
}
@Composable
fun Grid(l: List<Door>, go: (Door) -> Unit) = l.chunked(4).forEach { row -> Row(Modifier.fillMaxWidth().padding(bottom = 6.dp).height(IntrinsicSize.Min), Arrangement.spacedBy(6.dp)) { row.forEach { d -> Tile(d.name, d.icon, Modifier.weight(1f).fillMaxHeight(), pal.accent, tall = true) { go(d) } }; repeat(4 - row.size) { Spacer(Modifier.weight(1f)) } } }

/**
 * Over Arin's original screens: one small button at the edge. It opens every tool that came later, and "back" returns to the original
 * screen. The original screens themselves are not touched.
 */
@Composable
fun ClassicDoor(vm: ChatViewModel) {
    Vm.vm = vm
    val p = pal; var y by remember { mutableFloatStateOf(0f) }; var open by remember { mutableStateOf(false) }
    val away = Overlay.aside && Prefs.look == "new"
    LaunchedEffect(Unit) { ClassicTools.join(vm) }
    fun visit(id: String, arg: String = "") { open = false; Overlay.visiting = true; Overlay.aside = false; Nav.go(id, arg); Nav.activity.get()?.let(Overlay::sync) }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.align(Alignment.CenterEnd).offset { IntOffset(0, y.roundToInt()) }.padding(end = 4.dp).size(44.dp).clip(CircleShape).background(p.panel2)
            .semantics { contentDescription = if (away) "Back to the new look" else "All new tools" }
            .pointerInput(Unit) { detectDragGestures { c, d -> c.consume(); y += d.y } }
            .pointerInput(away) { detectTapGestures { if (away) { Overlay.aside = false; Nav.activity.get()?.let(Overlay::sync) } else open = true } }, Alignment.Center) { ArinMark(24.dp, p.accent, p.second) }
        if (open) {
            androidx.activity.compose.BackHandler { open = false }
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .55f)).pointerInput(Unit) { detectTapGestures { open = false } }.statusBarsPadding(), Alignment.BottomCenter) {
                Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().fillMaxHeight(.86f).clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)).background(p.bg).pointerInput(Unit) { detectTapGestures { } }.navigationBarsPadding().padding(horizontal = 14.dp)) {
                    Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) { Head("New tools", 21f, Modifier.weight(1f)); IconBtn(Ico.x, "Close") { open = false } }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Btn("Change to the AntiGem style", Modifier.fillMaxWidth(), icon = Ico.star) { open = false; Overlay.original(false) }
                        Label("Chat with an agent"); Grid(Hands.all.map { (h, n) -> Door(n, Ico.hub, true, h) } + Door("One Brain", Ico.star, true, "brain") + Door("All at once", Ico.team, true, "all")) { d -> Talk.new(); Talk.now.let { c -> if (d.to in Hands.ids) { c.way = "one"; c.hand = d.to } else c.way = d.to }; visit("chat") }
                        doors.forEach { (n, _, l) -> val fresh = l.filter { it.fresh }; if (fresh.isNotEmpty()) { Label(n); Grid(fresh) { d -> when (d.to) { "points" -> visit("points", Talk.now.id); "run", "git" -> visit(d.to, Talk.now.folder); else -> visit(d.to, d.arg) } } } }
                        Label("More"); Panel { RowItem("All settings", "In the order of AntiGem", icon = Ico.tune, arrow = true) { visit("settings") }; Line(16.dp); TogRow("Arin's own chat may use these tools", "One small tool for its AI: phone, browser, notes and the agents. It adds about 100 tokens to a request.", Prefs.classicTools) { Prefs.classicTools = it; onMain { ClassicTools.join(vm) } } }
                        Spacer(Modifier.height(20.dp))
                    }
                }
            }
        }
    }
}

/** Lets the AI of Arin's original chat use the new tools, through the way Arin always had for tools: a server in its list. */
object ClassicTools {
    const val NAME = "arin-tools"
    suspend fun join(vm: ChatViewModel) {
        val have = vm.mcpServers.firstOrNull { it.name == NAME }
        if (!Prefs.classicTools) { if (have != null) vm.removeServer(have); return }
        if (!Engine.linuxReady()) return
        runCatching {
            Engine.up(); val (port, key) = Engine.address() ?: return
            val want = com.arin.mcp.McpServer(NAME, "http://127.0.0.1:$port/mcp", token = key)
            if (have == null || have.url != want.url || have.token != want.token) vm.saveServer(want.copy(enabled = have?.enabled ?: true))
        }
    }
}
