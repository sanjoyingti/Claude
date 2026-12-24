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

/** An SSH door into Arin's Linux, so that the owner's computer can work in it. Off until it is switched on. */
object Pc {
    var on by mutableStateOf(false); var busy by mutableStateOf("")
    val pass: String get() = Prefs.raw("pc_pass").ifBlank { (1..10).map { "abcdefghjkmnpqrstuvwxyz23456789"[java.security.SecureRandom().nextInt(31)] }.joinToString("").also { Prefs.raw("pc_pass", it) } }
    const val PORT = 8022
    private const val OFF = "[ -f ~/.arin/pc.pid ] && kill $(cat ~/.arin/pc.pid) 2>/dev/null; rm -f ~/.arin/pc.pid"
    private val ON get() = "export DEBIAN_FRONTEND=noninteractive; command -v dropbear >/dev/null || { apt-get update -q >/dev/null 2>&1; apt-get install -y --no-install-recommends dropbear-bin 2>&1 | tail -2; }; command -v dropbear >/dev/null || exit 3; mkdir -p ~/.arin; $OFF; " +
        "[ -f ~/.arin/pc_key ] || dropbearkey -t ed25519 -f ~/.arin/pc_key >/dev/null 2>&1; echo 'root:$pass' | chpasswd || exit 4; setsid nohup dropbear -F -E -r ~/.arin/pc_key -p $PORT >/tmp/pc.log 2>&1 < /dev/null & echo \$! > ~/.arin/pc.pid; sleep 1.5; kill -0 $(cat ~/.arin/pc.pid) || { tail -3 /tmp/pc.log; exit 5; }"
    fun ips(): List<String> = runCatching { java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { it.inetAddresses.toList() }.filter { it is java.net.Inet4Address && it.isSiteLocalAddress }.mapNotNull { it.hostAddress } }.getOrDefault(emptyList())
    suspend fun look() { if (Engine.linuxReady()) runCatching { on = Engine.sh("[ -f ~/.arin/pc.pid ] && kill -0 $(cat ~/.arin/pc.pid) 2>/dev/null && echo yes").second.contains("yes") } }
    suspend fun put(v: Boolean) {
        busy = if (v) "Starting" else "Stopping"
        try { val (c, o) = Engine.sh(if (v) ON else "$OFF; true", timeout = 400); if (c != 0) throw BrainError("It did not start. " + o.trim().takeLast(300)); on = v } finally { busy = "" }
    }
}

/** Plugins in AntiGem's form, from GitHub: a folder with manifest.json and skills. Their skills work with every harness here. */
object Kits {
    class Kit(val repo: String, val id: String, val name: String, val version: String, val about: String, val skills: List<String>, val files: List<String>, val worker: Boolean)
    val repos: List<String> get() = Prefs.raw("kit_repos").ifBlank { "antigem/antigem_plugins" }.split('\n').filter { it.isNotBlank() }
    fun repos(l: List<String>) = Prefs.raw("kit_repos", l.joinToString("\n").ifBlank { "\n" })
    val found = mutableStateMapOf<String, List<Kit>>(); var busy by mutableStateOf(""); var tick by mutableIntStateOf(0)
    fun got(): JSONObject = JSONObject(Prefs.raw("kits").ifBlank { "{}" })
    private fun get(u: String) = java.net.URL(u).openConnection().apply { setRequestProperty("User-Agent", "Arin"); connectTimeout = 15000; readTimeout = 30000 }.getInputStream().use { it.readBytes() }
    /** A repository as one ZIP: GitHub counts such downloads differently from its API, which allows only 60 questions an hour. */
    private fun pack(r: String) = File(File(Prefs.app.cacheDir, "kits").apply { mkdirs() }, r.replace('/', '_') + ".zip")
    private fun raw(r: String, p: String): ByteArray = java.util.zip.ZipFile(pack(r)).use { z -> z.entries().asSequence().first { it.name.substringAfter('/') == p }.let { z.getInputStream(it).readBytes() } }
    fun clean(s: String) = Regex("github\\.com/([^/\\s]+/[^/\\s#?]+)").find(s)?.groupValues?.get(1)?.removeSuffix(".git") ?: s.trim().trim('/')
    suspend fun load(repo: String): List<Kit> = withContext(Dispatchers.IO) {
        pack(repo).writeBytes(get("https://codeload.github.com/$repo/zip/HEAD"))
        val paths = java.util.zip.ZipFile(pack(repo)).use { z -> z.entries().asSequence().filter { !it.isDirectory }.map { it.name.substringAfter('/') }.toList() }
        paths.filter { it.endsWith("manifest.json") }.take(60).mapNotNull { m -> runCatching {
            val d = m.removeSuffix("manifest.json"); val j = JSONObject(raw(repo, m).decodeToString()); val files = paths.filter { it.startsWith(d) }; val skills = files.filter { Regex("^skills/([^/]+\\.md|[^/]+/SKILL\\.md)$").matches(it.removePrefix(d)) }
            Kit(repo, j.optString("id").ifBlank { d.trim('/').substringAfterLast('/').ifBlank { repo.substringAfter('/') } }, j.optString("name").ifBlank { d.trim('/') }, j.optString("version"), j.optString("description"), skills, files, j.has("background") || j.has("worker") || j.has("tools"))
        }.getOrNull() }
    }.also { l -> withContext(Dispatchers.Main) { found[repo] = l } }
    /** The whole folder goes into Linux, and each skill into Arin's list, where it can be switched off. */
    suspend fun install(k: Kit) {
        if (!pack(k.repo).exists()) load(k.repo)
        val id = k.id.replace(Regex("[^\\w.-]"), "_").ifBlank { "plugin" }; val top = k.files.first { it.endsWith("manifest.json") }.removeSuffix("manifest.json"); val home = "/root/.arin/plugins/$id"
        val made = withContext(Dispatchers.IO) {
            val to = Engine.file(home).apply { deleteRecursively(); mkdirs() }
            k.files.forEach { f -> val t = File(to, f.removePrefix(top)); if (t.canonicalPath.startsWith(to.canonicalPath + "/")) { t.parentFile?.mkdirs(); t.writeBytes(raw(k.repo, f)) } }
            k.skills.mapNotNull { s -> val md = File(to, s.removePrefix(top)).readText(); Skills.read(md, "kit:$id") ?: Skills.Skill("k" + System.nanoTime(), k.name, k.about.ifBlank { k.name }, md, true, "kit:$id") }.onEach { it.text = "Its files are in $home. Read $home/skills there for the details.\n" + it.text }
        }
        Skills.list.removeAll { it.from == "kit:$id" }; Skills.list += made; Skills.save()
        Prefs.raw("kits", got().put(id, json("name" to k.name, "version" to k.version, "repo" to k.repo, "about" to k.about)).toString()); tick++
    }
    suspend fun remove(id: String) { withContext(Dispatchers.IO) { Engine.file("/root/.arin/plugins/$id").deleteRecursively() }; Skills.list.removeAll { it.from == "kit:$id" }; Skills.save(); Prefs.raw("kits", got().apply { remove(id) }.toString()); tick++ }
    /** A plugin the owner has as a ZIP file. */
    suspend fun zip(u: Uri) {
        val f = File(Prefs.app.cacheDir, "kit").apply { deleteRecursively(); mkdirs() }
        val (m, all) = withContext(Dispatchers.IO) {
            java.util.zip.ZipInputStream(Prefs.app.contentResolver.openInputStream(u)!!).use { z -> while (true) { val e = z.nextEntry ?: break; val t = File(f, e.name); if (e.isDirectory || !t.canonicalPath.startsWith(f.canonicalPath + "/")) continue; t.parentFile?.mkdirs(); t.outputStream().use { z.copyTo(it) } } }
            val l = f.walkTopDown().filter { it.isFile }.toList(); (l.firstOrNull { it.name == "manifest.json" } ?: throw BrainError("There is no manifest.json in that file")) to l
        }
        val j = JSONObject(m.readText()); val id = j.optString("id").ifBlank { j.optString("name") }.replace(Regex("[^\\w.-]"), "_").ifBlank { "plugin" }; val top = m.parentFile!!; val home = "/root/.arin/plugins/$id"
        val made = withContext(Dispatchers.IO) { val to = Engine.file(home).apply { deleteRecursively(); mkdirs() }; top.copyRecursively(to, true)
            all.filter { it.extension == "md" && it.relativeTo(top).path.startsWith("skills") && (it.parentFile?.name == "skills" || it.name == "SKILL.md") }.mapNotNull { Skills.read(it.readText(), "kit:$id") }.onEach { it.text = "Its files are in $home.\n" + it.text } }
        Skills.list.removeAll { it.from == "kit:$id" }; Skills.list += made; Skills.save(); Prefs.raw("kits", got().put(id, json("name" to j.optString("name", id), "version" to j.optString("version"), "repo" to "a ZIP file", "about" to j.optString("description"))).toString()); tick++
    }
}

@Composable
fun KitsPage() = Page("Custom Plugins", "Install and manage plugins: MCP tools and skills", actions = { Done() }) {
    var tab by remember { mutableStateOf("in") }; val p = pal
    Seg(listOf("in" to "Installed", "repo" to "Repositories"), tab, strong = true) { tab = it }; Spacer(Modifier.height(10.dp))
    fun go(w: String, f: suspend () -> Unit) { if (Kits.busy.isEmpty()) onMain { Kits.busy = w; runCatching { f() }.onFailure { Nav.say(it.message ?: "It didn't work") }; Kits.busy = "" } }
    if (Kits.busy.isNotEmpty()) Row(Modifier.padding(8.dp), Arrangement.spacedBy(10.dp)) { Busy(); T(Kits.busy, 14f, p.muted) }
    if (tab == "in") {
        Hint("A plugin brings skills, MCP tools, or both. Its skills go to an agent only when your message is about them.")
        Row(Modifier, Arrangement.spacedBy(8.dp)) { Btn("Install ZIP", Modifier.weight(1f), on = Engine.linuxReady()) { Nav.pick("*/*", false) { u -> u.firstOrNull()?.let { x -> go("Installing") { Kits.zip(x); Nav.say("The plugin is in") } } } }; Btn("MCP servers", Modifier.weight(1f), Kind.Line) { Nav.go("mcp") } }
        val all = remember(Kits.tick) { Kits.got() }; Spacer(Modifier.height(10.dp))
        if (all.length() == 0) Hint("No plugins installed. Choose a ZIP with a manifest.json and a skills folder, or look under Repositories.") else Panel { all.keys().asSequence().toList().forEachIndexed { i, id -> val j = all.getJSONObject(id); if (i > 0) Line(16.dp); RowItem(j.optString("name") + "  " + j.optString("version"), j.optString("about").take(120) + "\n" + j.optString("repo"), icon = Ico.plug, trail = { IconBtn(Ico.bin, "Remove", p.muted, 19.dp) { Nav.confirm("Remove ${j.optString("name")}?", "Its skills and files go.", "Remove", danger = true) { go("Removing") { Kits.remove(id) } } } }) } }
        Label("Let your model make one"); Panel { RowItem("Describe a skill", "The AI writes it for you", icon = Ico.star, arrow = true) { Nav.go("skills") } }
    } else {
        var add by remember { mutableStateOf("") }; val l = remember(Kits.tick) { Kits.repos }
        Field(add, { add = it }, "GitHub repository", mono = true); Hint("Only add repositories you trust: a plugin tells your agents what to do.")
        Btn("Add repository", on = add.isNotBlank()) { Kits.repos((l + Kits.clean(add)).distinct()); add = ""; Kits.tick++ }
        l.forEach { r ->
            LaunchedEffect(r) { if (Kits.found[r] == null) runCatching { Kits.load(r) }.onFailure { Nav.say("$r could not be read: " + (it.message ?: "")) } }
            Row(Modifier.padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { T(r.substringAfter('/'), 15.5f, weight = FontWeight.SemiBold); T(r, 13f, p.muted) }; IconBtn(Ico.again, "Read it again", p.muted, 20.dp) { go("Reading $r") { Kits.load(r) } }; IconBtn(Ico.bin, "Remove this repository", p.muted, 19.dp) { Kits.repos(l - r); Kits.found.remove(r); Kits.tick++ } }
            val have = remember(Kits.tick) { Kits.got() }
            Panel { val k = Kits.found[r]; if (k == null) Row(Modifier.padding(16.dp)) { Busy() }; k?.forEachIndexed { i, x -> if (i > 0) Line(16.dp); val inn = have.optJSONObject(x.id)
                RowItem(x.name + "  " + x.version, x.about.take(160) + (if (x.worker && x.skills.isEmpty()) "\nNeeds AntiGem's own runtime, so it can't work here." else if (x.worker) "\nIts skills work here. Its background part needs AntiGem's own runtime." else ""), trail = { if (x.skills.isNotEmpty()) Btn(if (inn == null) "Install" else if (inn.optString("version") != x.version) "Update" else "Again", kind = if (inn == null) Kind.Fill else Kind.Line, height = 40.dp, on = Engine.linuxReady()) { go("Installing ${x.name}") { Kits.install(x); Nav.say("${x.name} is in") } } }) } }
        }
    }
}

/** MCP servers: every harness gets the ones that are on. */
@Composable
fun McpPage() = Page("MCP Servers", "Model Context Protocol tools and integrations", actions = { Done() }) {
    val p = pal; val tools = remember { mutableStateMapOf<String, List<String>>() }; val says = remember { mutableStateMapOf<String, String>() }; var open by remember { mutableStateOf("") }; var market by remember { mutableStateOf(false) }
    fun test(x: Plugins.Plug) = onMain { says[x.id] = "Testing"; runCatching { Engine.call("mcp_test", json("url" to x.url.ifBlank { null }, "command" to x.command.ifBlank { null }, "key" to x.key.ifBlank { null }), long = true).optJSONArray("tools").objects().map { it.optString("name") + ": " + it.optString("about") } }.onSuccess { tools[x.id] = it; says[x.id] = "Ready" }.onFailure { says[x.id] = it.message ?: "Not reachable" } }
    Panel(pad = 16.dp) {
        T("Model Context Protocol (MCP)", 16f, weight = FontWeight.SemiBold); T("A program in Arin's Linux (Stdio) or a web address (HTTP). Every agent can use the tools of the servers that are on.", 14f, p.muted); Spacer(Modifier.height(12.dp))
        Row(Modifier, Arrangement.spacedBy(8.dp)) { Btn("Test and refresh", Modifier.weight(1f), Kind.Line, on = Engine.linuxReady() && Plugins.list.isNotEmpty()) { Plugins.list.filter { it.on }.forEach(::test) }; Btn("Add server", Modifier.weight(1f), icon = Ico.plus) { Nav.sheet { PlugEdit(null) } } }
        Spacer(Modifier.height(8.dp)); Btn(if (market) "Close the list" else "Browse well known servers", Modifier.fillMaxWidth(), Kind.Line, Ico.box) { market = !market }
    }
    if (market) { Spacer(Modifier.height(10.dp)); Panel { Plugins.known.filter { k -> Plugins.list.none { it.name == k.first } }.forEachIndexed { i, (n, a, u) -> if (i > 0) Line(16.dp); RowItem(n, a, trail = { T("Add", 14f, p.accent, FontWeight.Medium) }) { Plugins.add(n, if (u.startsWith("http")) u else "", if (u.startsWith("http")) "" else u, "") } } } }
    Label("Quick presets and templates"); val rea = Plugins.list.any { it.name == "rea" }
    listOf(Triple("Custom plugin", "Pick an installed plugin", "kits") to Ico.plug, Triple("Plugin developer", "Let the AI write a skill", "skills") to Ico.phone, Triple("Mini app developer", "Build and test mini apps", "mini-apps") to Ico.mini, Triple("Browser", "Built in: arin open, page, tap", "browser") to Ico.globe, Triple("Terminal", "Built in: every agent has it", "term") to Ico.term, Triple("Android", "Built in: arin screen, press, phone", "tools-help") to Ico.phone,
        Triple("Notes and to-dos", "Built in: arin notes", "notes") to Ico.note, Triple("Voice", "Voice control of Arin", "set:jarvis") to Ico.mic, Triple("Theme", "Built in: arin theme", "themes") to Ico.paint, Triple("Language", "Translate the app", "set:language") to Ico.book, Triple("Pets", "Choose the floating pet", "set:pets") to Ico.heart, Triple("REA", if (rea) "Added" else "Reverse engineering of APKs", "rea") to Ico.shield).chunked(2).forEach { row -> Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).height(IntrinsicSize.Min), Arrangement.spacedBy(8.dp)) { row.forEach { (t, ic) ->
        Row(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(16.dp)).background(glassy(p.panel)).tap { when { t.third == "rea" -> com.arin.mcp.Mcp.REA.let { r -> if (!rea) { Plugins.add("rea", r.url, "", r.token); Nav.say("REA is added. Its server runs once REA is installed under Open an APK.") } }; t.third.startsWith("set:") -> Nav.go("set", t.third.drop(4)); else -> Nav.go(t.third) } }.padding(12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { Icon24(ic, p.accent, 22.dp); Column { T(t.first, 14f, weight = FontWeight.Medium, lines = 2); T(t.second, 12.5f, p.muted, lines = 3) } } }; if (row.size == 1) Spacer(Modifier.weight(1f)) } }
    Label("Configured servers (${Plugins.list.size})"); if (Plugins.list.isEmpty()) Hint("None yet. The tools that are built in need no server.")
    Plugins.list.toList().forEach { x -> Panel(Modifier.padding(bottom = 10.dp), pad = 14.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { T(x.name, 15.5f, weight = FontWeight.Medium); T((if (x.url.isBlank()) "Stdio" else "HTTP") + (says[x.id]?.let { ", $it" } ?: ""), 13f, if (says[x.id] == "Ready") p.ok else p.muted, lines = 4) }; Tog(x.on, x.name) { x.on = it; Plugins.save() } }
        Mono(x.url.ifBlank { x.command }, 12.5f, p.soft, Modifier.padding(vertical = 6.dp), 2)
        tools[x.id]?.let { l -> T("${l.size} tools found", 14f, p.accent, FontWeight.Medium, modifier = Modifier.tap { open = if (open == x.id) "" else x.id }.padding(vertical = 8.dp)); if (open == x.id) l.forEach { T(it, 13f, p.muted, lines = 3) } }
        Row(Modifier, Arrangement.spacedBy(8.dp)) { Chip("Refresh", icon = Ico.again) { test(x) }; Chip("Edit", icon = Ico.edit) { Nav.sheet { PlugEdit(x) } }; Chip("Remove", icon = Ico.bin) { Nav.confirm("Remove ${x.name}?", yes = "Remove", danger = true) { Plugins.list.remove(x); Plugins.save() } } } } }
    Hint("In All at once with the shortest token saver, servers stay out, because their descriptions cost tokens.")
}
