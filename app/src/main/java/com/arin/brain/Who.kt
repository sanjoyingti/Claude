package com.arin.brain

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arin.llm.CustomApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Where a harness gets its answers, in a few words. */
@Composable
fun runsOn(h: String): String {
    val j = Prefs.handCfg(h)
    return when { j.optBoolean("login") -> "its login"; j.optString("api").isNotBlank() || j.optString("model").isNotBlank() -> j.optString("model").substringAfterLast('/').ifBlank { Engine.apis().firstOrNull { it.id == j.optString("api") }?.name ?: "another API" }; else -> "same as brain" }
}

/** The sheet "Who does the work?": One Brain, all at once or one harness, and on which API, model or login. */
@Composable
fun Picker(c: Chat) {
    val p = pal; var tick by remember { mutableIntStateOf(0) }
    val (api, model) = remember(tick, Prefs.brainApi, Prefs.brainModel, Nav.sheets.size) { Engine.brain() }
    val way = if (c.way in setOf("all", "one")) c.way else "brain"
    LaunchedEffect(Unit) { runCatching { Hands.refresh() } }
    Column(Modifier.padding(horizontal = 16.dp)) {
        Head("Who does the work?", 21f); Spacer(Modifier.height(14.dp))
        Seg(listOf("brain" to "One Brain", "all" to "All at once", "one" to "One harness"), way, strong = true) { c.way = it; Prefs.way = it }
        Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState())) {
            Spacer(Modifier.height(14.dp))
            if (way != "one") {
                Panel(color = if (p.dark) mix(p.panel, p.bg, .5f) else p.panel2) {
                    Seg(listOf("" to "My Custom API", "claude" to "Claude login", "codex" to "ChatGPT login"), Prefs.brainLogin) { Prefs.brainLogin = it }
                    Line()
                    if (Prefs.brainLogin.isEmpty()) {
                        RowItem(api?.name ?: "No API yet", api?.base ?: "Add your Custom API first", trail = { T(if (api == null) "Add" else "Change", 14f, p.accent, FontWeight.Medium) }) { if (api == null) Nav.go("apis") else Nav.sheet { ApiSheet { Prefs.brainApi = it.id; Prefs.brainModel = it.model; tick++ } } }
                        Line()
                        RowItem("Brain", trail = { T(model.substringAfterLast('/').ifBlank { "Pick a model" }, 14f, if (model.isBlank()) p.accent else p.soft, lines = 1, modifier = Modifier.widthIn(max = 190.dp)); Icon24(Ico.down, p.muted, 16.dp) }) { if (api != null) Nav.sheet { ModelSheet(api, model) { Prefs.brainApi = api.id; Prefs.brainModel = it; tick++ } } else Nav.go("apis") }
                    } else {
                        val h = Prefs.brainLogin; val inn = Hands.info[h]?.loggedIn != false
                        RowItem(if (h == "codex") "Your ChatGPT account" else "Your Claude account", if (inn) "The brain answers through ${Hands.name(h)} on this phone" else "Not logged in yet", trail = { T(if (inn) "Open" else "Log in", 14f, p.accent, FontWeight.Medium) }) { Nav.go("harness", h) }
                        Line()
                        var m by remember(h) { mutableStateOf(Prefs.raw("login_model_$h")) }
                        RowItem("Model", trail = { T(m.ifBlank { "its usual one" }, 14f, p.soft); Icon24(Ico.down, p.muted, 16.dp) }) { Nav.sheet { LoginModels(h) { m = it; Prefs.raw("login_model_$h", it) } } }
                    }
                }
                if (way == "all") { Spacer(Modifier.height(12.dp)); Seg(listOf("same" to "Same job, best wins", "split" to "Split the job"), c.share) { c.share = it; Prefs.share = it } }
                Label(if (way == "all") "Harnesses that work together, and their model" else "Harnesses it may use, and their model")
                Panel(color = if (p.dark) mix(p.panel, p.bg, .5f) else p.panel2) {
                    Hands.all.forEachIndexed { i, (h, n) ->
                        if (i > 0) Line()
                        Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).tap("Settings of $n") { Nav.sheet { HandSheet(h) } }.padding(start = 16.dp, end = 8.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(p.hand(h))); T(n, 15.5f, lines = 1, modifier = Modifier.weight(1f)); T(if (!Hands.installed(h)) "not installed" else runsOn(h), 13f, p.muted, lines = 1, modifier = Modifier.widthIn(max = 120.dp)); Tog(!Prefs.isOff(h), n) { Prefs.setOff(h, !it) }
                        }
                    }
                }
                val same = Hands.on.all { Prefs.handCfg(it).length() == 0 }
                Hint(if (Hands.on.isEmpty()) "None is on, so Arin's own built-in harness does the work." else if (same) "Same model everywhere, so only your main model reads your words." else "Other models get their job in the brain's words, never your own message.")
            } else {
                Panel(color = if (p.dark) mix(p.panel, p.bg, .5f) else p.panel2) {
                    (Hands.all + ("arin" to "Arin, built in")).forEachIndexed { i, (h, n) ->
                        if (i > 0) Line()
                        Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).tap(role = androidx.compose.ui.semantics.Role.RadioButton) { c.hand = h; Prefs.hand = h }.padding(start = 16.dp, end = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                            Box(Modifier.size(22.dp).clip(CircleShape).border(2.dp, if (c.hand == h) p.accent else p.line2, CircleShape), Alignment.Center) { if (c.hand == h) Box(Modifier.size(11.dp).clip(CircleShape).background(p.accent)) }
                            Column(Modifier.weight(1f)) { T(n, 15.5f); T(if (h == "arin") "Needs no extra program" else if (!Hands.installed(h)) "Not installed yet" else "Runs on " + runsOn(h).replace("same as brain", "your API, ${model.substringAfterLast('/')}"), 13f, p.muted, lines = 1) }
                            if (h != "arin") IconBtn(Ico.tune, "Settings of $n", p.muted, 20.dp) { Nav.sheet { HandSheet(h) } }
                        }
                    }
                }
            }
            if (way != "all") { Label("A second harness checks the work"); Seg(listOf("never" to "Never", "big" to "Big changes", "always" to "Always"), Prefs.second) { Prefs.second = it } }
            else { Spacer(Modifier.height(12.dp)); Panel(color = if (p.dark) mix(p.panel, p.bg, .5f) else p.panel2) { TogRow("Stop when one passes every test", "The others need not go on using credit", Prefs.firstWins) { Prefs.firstWins = it }; Line(); TogRow("Show me before it is used", "Nothing changes in your project until you say yes", Prefs.apply == "ask") { Prefs.apply = if (it) "ask" else "auto" } } }
            Label("Token saver")
            Seg(listOf("auto" to "Auto", "shared" to "Shortest", "lean" to "Lean", "own" to "Original", "full" to "Off"), Prefs.saver) { Prefs.saver = it }
            Hint(when (Prefs.saver) { "shared" -> "All harnesses share one short text and two tools. The smallest use of tokens."; "lean" -> "Each harness keeps its main tools, with short rules. Cheap, but its answers are simpler."; "own" -> "The original harness with its own instructions and tools, as in Arin's Claude tab. Only tools that cannot work on a phone stay out."; "full" -> "Each harness sends everything it wants to. This uses the most."; else -> "One harness works as its original, for the best answers. One Brain and all at once use the shortest." })
        }
        Btn(when (way) { "all" -> "Use all at once in this chat"; "one" -> "Use only ${Hands.short(c.hand)} in this chat"; else -> "Use One Brain in this chat" }, Modifier.fillMaxWidth().padding(vertical = 10.dp), height = 52.dp) { Nav.closeSheet(); if (c in Talk.chats) Talk.save(c) }
    }
}

/** One harness: the same as the brain, another API or model, or its own login. */
@Composable
fun HandSheet(h: String) = Column(Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
    val p = pal; val j = Prefs.handCfg(h); val own = j.optString("api").isNotBlank() || j.optString("model").isNotBlank(); val login = j.optBoolean("login"); val info = Hands.info[h]
    Head(Hands.name(h), 21f); Hint(info?.good?.let { "Good at $it" } ?: "")
    Panel(color = p.panel2) {
        RowItem("Same as the brain", "Your main API and model", trail = { if (!own && !login) Icon24(Ico.check, p.accent) }) { Prefs.handCfg(h) { remove("api"); remove("model"); remove("login") } }; Line(16.dp)
        RowItem("Another API or model", if (own) Engine.apis().firstOrNull { it.id == j.optString("api") }?.name.orEmpty() + " " + j.optString("model") else "Only this harness uses it", trail = { if (own && !login) Icon24(Ico.check, p.accent) }) { Nav.sheet { ApiSheet { a -> Nav.sheet { ModelSheet(a, j.optString("model")) { m -> Prefs.handCfg(h) { put("api", a.id); put("model", m); remove("login") } } } } } }
        if (h != "dsh") { Line(16.dp); RowItem(when (h) { "claude" -> "Claude login"; "codex" -> "ChatGPT login"; "agy" -> "Google login"; else -> "OpenCode's own models" }, if (h == "opencode") "Its free models, no account needed" else if (info?.loggedIn == true) "Logged in on this phone" else "Log in first", trail = { if (login) Icon24(Ico.check, p.accent) }) { if (info?.loggedIn == true || h == "opencode") Prefs.handCfg(h) { put("login", true); remove("api"); remove("model") } else Nav.go("harness", h) } }
    }
    if (login) { Label("Model on the login"); RowItem(j.optString("model").ifBlank { "Its usual one" }, arrow = true) { Nav.sheet { LoginModels(h) { m -> Prefs.handCfg(h) { if (m.isBlank()) remove("model") else put("model", m) } } } } }
    Label("How hard it thinks"); Seg(listOf("" to "Normal", "low" to "Low", "medium" to "Medium", "high" to "High"), j.optString("effort")) { e -> Prefs.handCfg(h) { if (e.isBlank()) remove("effort") else put("effort", e) } }
    Spacer(Modifier.height(10.dp)); RowItem("Install, log in, test", icon = Ico.tune, arrow = true) { Nav.go("harness", h) }; Spacer(Modifier.height(10.dp))
}

@Composable
fun ApiSheet(pick: (Engine.Api) -> Unit) = Column(Modifier.padding(horizontal = 16.dp)) {
    Head("Your Custom APIs", 20f); Spacer(Modifier.height(10.dp)); val all = Engine.apis()
    Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState())) { Panel(color = pal.panel2) { all.forEachIndexed { i, a -> if (i > 0) Line(16.dp); RowItem(a.name, a.base) { Nav.closeSheet(); pick(a) } } } }
    Btn("Add or change an API", Modifier.fillMaxWidth().padding(vertical = 12.dp), Kind.Line) { Nav.go("apis") }
}

@Composable
fun ModelSheet(a: Engine.Api, now: String, pick: (String) -> Unit) = Column(Modifier.padding(horizontal = 16.dp).fillMaxHeight(.82f)) {
    var all by remember { mutableStateOf<List<String>?>(null) }; var why by remember { mutableStateOf("") }; var q by remember { mutableStateOf("") }; val p = pal
    LaunchedEffect(a.id) { runCatching { Engine.models(a) }.onSuccess { all = it }.onFailure { all = emptyList(); why = it.message ?: "The list could not be loaded" } }
    Head("Model on ${a.name}", 20f); Spacer(Modifier.height(10.dp))
    Field(q, { q = it }, "Search, or type a model's name", icon = Ico.search, onDone = { if (q.isNotBlank()) { Nav.closeSheet(); pick(q.trim()) } })
    LazyColumn(Modifier.weight(1f).padding(top = 8.dp)) {
        val l = all
        if (l == null) item { Row(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) { Busy(); T("Loading the list", 15f, p.muted) } } else {
            if (q.isNotBlank() && l.none { it.equals(q.trim(), true) }) item { RowItem("Use “${q.trim()}”", icon = Ico.check) { Nav.closeSheet(); pick(q.trim()) } }
            if (why.isNotEmpty()) item { Hint(why, p.warn) }
            if (now.isNotBlank() && q.isBlank()) item { RowItem(now, "In use now", trail = { Icon24(Ico.check, p.accent) }) { Nav.closeSheet() } }
            items(l.filter { it.contains(q.trim(), true) && it != now }) { m -> RowItem(m) { Nav.closeSheet(); pick(m) } }
        }
    }
}

@Composable
fun LoginModels(h: String, pick: (String) -> Unit) = Column(Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
    Head("Model", 20f); Hint("Which ones you may use depends on your plan.")
    val l = when (h) { "claude" -> listOf("sonnet" to "Claude Sonnet, the usual one", "opus" to "Claude Opus, for hard work", "haiku" to "Claude Haiku, quick and light"); else -> emptyList() }
    Panel(color = pal.panel2) { RowItem("Its usual one") { Nav.closeSheet(); pick("") }; l.forEach { (k, n) -> Line(16.dp); RowItem(n) { Nav.closeSheet(); pick(k) } }; Line(16.dp); RowItem("Type a name", icon = Ico.edit) { Nav.closeSheet(); Nav.prompt("Name of the model") { pick(it) } } }
    Spacer(Modifier.height(16.dp))
}

// ------------------------------------------------------------------------------------------------ pages

@Composable
fun ApisPage() = Page("Your Custom APIs", actions = { IconBtn(Ico.plus, "Add an API") { Nav.sheet { ApiEdit(null) } } }) {
    val p = pal; val all = remember(Nav.sheets.size, Nav.asking) { Engine.apis() }; val now = Engine.brain().first
    Hint("One Brain, every harness and Arin's own pages use these. The keys stay on this phone.")
    if (all.isEmpty()) Empty(Ico.link, "No API yet", "Put in the base URL, the key and a model.", "Add an API") { Nav.sheet { ApiEdit(null) } }
    all.forEach { a -> Panel(Modifier.padding(vertical = 5.dp), border = if (a.id == now?.id) p.accent else null) {
        RowItem(a.name, a.base + "\n" + a.model.ifBlank { "no model chosen" }, trail = { if (a.id == now?.id) T("Main", 13f, p.accent, FontWeight.Medium) }) { Nav.sheet { ApiEdit(a) } }
        Row(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), Arrangement.spacedBy(8.dp)) { if (a.id != now?.id) Chip("Use as main") { Prefs.brainApi = a.id; Prefs.brainModel = a.model }; Chip("Test") { onMain { Nav.say("Asking ${a.name}"); val t = System.currentTimeMillis(); val r = runCatching { withContext(Dispatchers.IO) { Direct.ask(okhttp3.OkHttpClient.Builder().readTimeout(60, java.util.concurrent.TimeUnit.SECONDS).build(), a, a.model, "", listOf(true to "Answer with the word ready."), 50, null, emptyList()) } }; Nav.say(r.fold({ "${a.name} works, ${time((System.currentTimeMillis() - t) / 1000.0)}" }, { it.message ?: "No answer" })) } }; Chip("Edit") { Nav.sheet { ApiEdit(a) } } }
    } }
}

@Composable
private fun ApiEdit(a: Engine.Api?) = Column(Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
    var name by remember { mutableStateOf(a?.name.orEmpty()) }; var base by remember { mutableStateOf(a?.base.orEmpty()) }; var key by remember { mutableStateOf("") }; var model by remember { mutableStateOf(a?.model.orEmpty()) }; var fmt by remember { mutableStateOf(a?.format ?: "OpenAI") }
    Head(if (a == null) "New API" else a.name, 21f)
    Field(base, { base = it.trim(); if (a == null && it.contains("anthropic")) fmt = "Anthropic" }, "Base URL, for example https://…/v1", mono = true, color = pal.panel2)
    Field(key, { key = it.trim() }, if (a != null && a.key.isNotBlank()) "Key: saved. Type here to change it" else "API key", secret = true)
    Seg(listOf("OpenAI" to "OpenAI format", "Anthropic" to "Claude format"), fmt) { fmt = it }
    Field(model, { model = it }, "Model", mono = true, trail = { T("List", 14f, pal.accent, FontWeight.Medium, modifier = Modifier.tap { val k = key.ifBlank { a?.key.orEmpty() }; if (base.isBlank()) Nav.say("Put in the base URL first") else Nav.sheet { ModelSheet(Engine.Api("edit" + System.nanoTime(), name.ifBlank { "this API" }, CustomApi.normalize(base, com.arin.llm.ApiFormat.valueOf(fmt)), fmt, k, model), model) { model = it } } }.padding(8.dp)) })
    Field(name, { name = it }, "Name (you choose)")
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
        if (a != null && !a.id.startsWith("url:")) Btn("Delete", Modifier.weight(1f), Kind.Warn) { Nav.confirm("Delete ${a.name}?", "Its key is removed from this phone.", "Delete", danger = true) { Engine.removeApi(a.id); Nav.closeSheet() } }
        Btn("Save", Modifier.weight(1.4f), on = base.isNotBlank()) { val id = Engine.saveApi(name, base, key, fmt, model, a?.id?.takeIf { !it.startsWith("url:") }.orEmpty()); if (Prefs.brainApi.isBlank() || Prefs.brainApi == a?.id) { Prefs.brainApi = id; Prefs.brainModel = model.trim() }; Nav.closeSheet(); Nav.say("Saved") }
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
fun HarnessesPage() = Page("Harnesses", foot = { if (Hands.ids.any { !Hands.installed(it) }) Btn("Install all that are missing", Modifier.fillMaxWidth(), Kind.Line) { val l = Hands.ids.filter { !Hands.installed(it) }; Nav.confirm("Install ${l.size} harnesses?", l.joinToString("\n") { Hands.name(it) + ": " + (Hands.info[it]?.size ?: "a few hundred MB") } + "\n\nUse Wi-Fi. They are downloaded from their makers, one after another, and it goes on in the background.", "Install") { l.forEach { Hands.install(it) } } } }) {
    val p = pal; LaunchedEffect(Unit) { runCatching { Hands.refresh() } }
    if (!Engine.linuxReady()) Panel(Modifier.padding(vertical = 6.dp), p.card, 14.dp) { T("The harnesses run in Arin's Linux. It is installed together with the first one.", 14.5f) }
    if (Hands.installing.isNotEmpty()) Panel(Modifier.padding(vertical = 6.dp), p.panel, 14.dp) { Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { Busy(22.dp); Column { T("Installing " + Hands.name(Hands.installing), 15f, weight = FontWeight.Medium); T(Hands.log, 13f, p.muted, lines = 2); if (Hands.waiting.isNotEmpty()) T("Then: " + Hands.waiting.joinToString { Hands.name(it) }, 13f, p.muted) } } }
    if (Hands.failed.isNotEmpty()) Panel(Modifier.padding(vertical = 6.dp), mix(p.bg, p.warn, .13f), 14.dp) { T(Hands.failed, 14f) }
    Panel(Modifier.padding(vertical = 6.dp)) {
        Hands.all.forEachIndexed { i, (h, n) -> if (i > 0) Line(16.dp); val x = Hands.info[h]
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).tap { Nav.go("harness", h) }.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { Box(Modifier.size(12.dp).clip(CircleShape).background(p.hand(h))); Column(Modifier.weight(1f)) { T(n, 15.5f); T(if (Hands.installed(h)) "Version ${x?.version.orEmpty()}, runs on ${runsOn(h)}" else "Not installed, ${x?.size ?: "a few hundred MB"}", 13f, p.muted, lines = 2) }; if (Hands.installed(h)) Tog(!Prefs.isOff(h), n) { Prefs.setOff(h, !it) } else Btn("Install", kind = Kind.Soft, height = 40.dp) { Hands.install(h) } } }
    }
    Hint("Arin's own built-in harness is always there and needs no download.")
    Label("When many work at once"); Panel { RowItem("Let Android keep them all running", "Android allows about 32 helper programs for all apps together. One switch in Developer options lifts that.", icon = Ico.bolt, arrow = true) { Nav.go("helpers") } }
}

@Composable
fun HarnessPage(h: String) {
    val p = pal; val n = Hands.name(h); val j = Prefs.handCfg(h); val login = j.optBoolean("login"); val x = Hands.info[h]; val there = Hands.installed(h); val (ba, bm) = Engine.brain(); val a = Engine.apis().firstOrNull { it.id == j.optString("api") } ?: ba; val m = j.optString("model").ifBlank { bm }
    var test by remember { mutableStateOf<Chat?>(null) }
    LaunchedEffect(Unit) { runCatching { Hands.refresh() } }
    Page(n, actions = { Row(Modifier.padding(end = 12.dp), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) { val ok = there && (if (login) x?.loggedIn == true else a != null && m.isNotBlank()); Box(Modifier.size(8.dp).clip(CircleShape).background(if (ok) p.ok else p.muted)); T(if (!there) "Not installed" else if (ok) "Ready" else "Needs a model", 13.5f, if (ok) p.ok else p.muted) } }) {
        Panel(pad = 16.dp) {
            T("Runs on", 14f, p.accent, FontWeight.Medium); Spacer(Modifier.height(10.dp))
            if (h != "dsh") Seg(listOf(false to "My Custom API", true to (when (h) { "claude" -> "Claude login"; "codex" -> "ChatGPT login"; "agy" -> "Google login"; else -> "Its own models" })), login) { on -> Prefs.handCfg(h) { if (on) { put("login", true); remove("api"); remove("model") } else { remove("login"); remove("model") } } }
            Spacer(Modifier.height(8.dp))
            if (!login) {
                @Composable fun row(k: String, v: String, mono: Boolean = false) = Row(Modifier.padding(vertical = 4.dp)) { T(k, 14f, p.muted, modifier = Modifier.width(88.dp)); if (mono) Mono(v, 13f, lines = 2) else T(v, 14f, lines = 2) }
                row("API", a?.name ?: "none yet"); row("Base URL", a?.base ?: "", true); row("Key", if (a?.key.isNullOrBlank()) "none" else "Saved and hidden"); row("Model", m.ifBlank { "none" })
                Spacer(Modifier.height(10.dp))
                Row(Modifier, Arrangement.spacedBy(8.dp)) {
                    Btn("Test it now", Modifier.weight(1f), on = there && a != null && m.isNotBlank() && test?.busy != true) { test = tryOut(h) }
                    Btn("Change API", Modifier.weight(1f), Kind.Line) { Nav.sheet { ApiSheet { q -> Nav.sheet { ModelSheet(q, m) { z -> Prefs.handCfg(h) { put("api", q.id); put("model", z) } } } } } }
                }
                Hint(when (h) { "claude" -> "No Claude account is needed."; "codex" -> "No ChatGPT account is needed."; "agy" -> "No Google account is needed."; else -> "No account is needed." })
            } else LoginBox(h)
        }
        test?.let { t -> TestResult(t) }
        Label("What it may do"); Panel(pad = 6.dp) {
            listOf(Triple("never", "Full access", "Never asks"), Triple("risky", "Ask before risky steps", "Deleting, sending, installing"), Triple("always", "Ask me first", "You allow each command")).forEach { (k, t, s) -> val on = Prefs.ask == k; Row(Modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(13.dp)).background(if (on) p.card2 else androidx.compose.ui.graphics.Color.Transparent).tap { Prefs.ask = k }.padding(horizontal = 14.dp, vertical = 10.dp)) { Column { T(t, 14.5f, weight = FontWeight.Medium); T(s, 13f, if (on) p.text else p.muted) } } }
        }
        Hint("This counts for every harness on your API. On a login, a harness works with full access.")
        Label("Tools it can use")
        @OptIn(ExperimentalLayoutApi::class) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { listOf("Files", "Terminal", "Browser", "Phone", "Notes", "Web search", "Memory", "Your themes").forEach { Chip(it, true, line = true) { Nav.go("tools-help") } } }
        Label("The program")
        Panel { RowItem(if (there) "Installed" else "Not installed", if (there) "Version ${x?.version}. Tested with ${x?.tested?.ifBlank { "the newest" }}." else "${x?.size ?: ""}, downloaded from its maker", trail = {
            if (Hands.installing == h) Busy() else if (there) Row { T("Update", 14f, p.accent, FontWeight.Medium, modifier = Modifier.tap { Hands.install(h, true) }.padding(10.dp)); T("Remove", 14f, p.warn, FontWeight.Medium, modifier = Modifier.tap { Nav.confirm("Remove $n?", "You can install it again at any time.", "Remove", danger = true) { Hands.remove(h) } }.padding(10.dp)) } else Btn("Install", height = 42.dp) { Hands.install(h) } }) }
        if (Hands.installing == h) Hint(Hands.log)
        if (Hands.failed.isNotEmpty()) Hint(Hands.failed, p.warn)
    }
}

@Composable
private fun LoginBox(h: String) {
    val p = pal; val x = Hands.info[h]; val inn = x?.loggedIn == true
    T(when (h) { "claude" -> if (inn) "You are logged in to Claude." else "Log in with your Claude account. It is the same login as in Arin's Claude Code page."; "codex" -> if (inn) "You are logged in to ChatGPT." else "Log in with your ChatGPT account. It is the same login as in Arin's Claude Code page."; "agy" -> if (inn) "You are logged in to Google." else "Google's program opens in the terminal and shows a link. Open it, log in, and paste the code back."; else -> "OpenCode brings a few free models of its own. No account is needed." }, 14.5f, p.soft)
    Spacer(Modifier.height(12.dp))
    Row(Modifier, Arrangement.spacedBy(8.dp)) {
        when (h) { "claude", "codex" -> Btn(if (inn) "Accounts" else "Log in", Modifier.weight(1f), if (inn) Kind.Line else Kind.Fill) { Nav.go("cc-settings") }; "agy" -> Btn(if (inn) "Another account" else "Log in", Modifier.weight(1f), if (inn) Kind.Line else Kind.Fill) { Terms.wanted = "HOME=/root /root/.arin/brain/bin/agy/agy" to "/root"; Nav.go("term") } }
        Btn("Test it now", Modifier.weight(1f), Kind.Line, on = Hands.installed(h) && (inn || h == "opencode")) { val t = tryOut(h); Nav.go("chat"); Talk.show(t) }
    }
    if (h != "opencode") Hint("On a login the program talks to its maker itself, under your account's own rules and limits.")
}

/** A tiny real job, to see whether a harness works on this API or login. */
private fun tryOut(h: String): Chat = Chat("test-$h").apply { loaded = true; named = true; title = "Test of " + Hands.name(h); way = "one"; hand = h }.also { Talk.go(it, "Write the word ready into the file ready.txt, then say that you are done.") }

@Composable
private fun TestResult(t: Chat) {
    val p = pal; val m = t.last ?: return
    Panel(Modifier.padding(top = 10.dp), p.panel, 14.dp) {
        Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { if (t.busy) Busy() else Icon24(if (m.state == "done") Ico.check else Ico.x, if (m.state == "done") p.ok else p.warn, 22.dp); T(if (t.busy) m.lanes.lastOrNull()?.note?.ifBlank { "Working" } ?: "Starting" else if (m.state == "done") "It works. ${time(m.secs)}, ${m.use?.optInt("requests") ?: 0} requests, ${m.use?.optDouble("kb") ?: 0} KB sent." else m.text, 14.5f, modifier = Modifier.weight(1f)) }
        if (!t.busy) Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(8.dp)) { Chip("What it did") { Talk.show(t) } }
    }
}

/** Android's limit on helper programs, and where the switch is. */
@Composable
fun HelpersPage() = Page("Keep every harness running") {
    val p = pal
    T("Android 12 and newer allow about 32 helper programs for all apps together. When there are more, Android closes some without a word, and a harness may stop in the middle. One switch turns this off. No computer is needed.", 15f, p.soft)
    Label("On your phone")
    Panel(pad = 16.dp) { listOf("Open Settings, About phone, Software information.", "Tap Build number seven times. Android says that you are a developer now.", "Go back to Settings and open Developer options at the end of the list.", "Switch on “Disable child process restrictions”.").forEachIndexed { i, s -> Row(Modifier.padding(vertical = 7.dp), Arrangement.spacedBy(12.dp)) { T("${i + 1}", 15f, p.accent, FontWeight.SemiBold); T(s, 15f) } } }
    Spacer(Modifier.height(12.dp)); Btn("Open Developer options", Modifier.fillMaxWidth()) { if (!Nav.open(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))) Nav.open(android.content.Intent(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS)) }
    Label("Battery"); Panel { RowItem("Let Arin work with the screen off", "Android's own question about battery use", icon = Ico.battery, arrow = true) { Nav.go("battery") } }
    Hint("The switch is there from Android 14 on (on many phones also in 12 and 13). Without it, use fewer harnesses at once.")
}
