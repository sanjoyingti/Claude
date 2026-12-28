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
/**
 * All settings in the order of AntiGem's "Settings & Preferences", with its names, so that nothing has to be looked for. A row either
 * leads to rows of its own, changes something right here, or opens the page where the thing lives.
 */
class Sec(val id: String, val name: String, val about: String, val icon: String, val tint: Int, val value: () -> String = { "" }, val dot: (() -> Boolean)? = null, val go: (() -> Unit)? = null, val kids: List<List<Sec>> = emptyList(), val body: (@Composable ColumnScope.() -> Unit)? = null) {
    fun open() { if (go != null) go.invoke() else Nav.go("set", id) }
    fun all(path: String = ""): List<Pair<String, Sec>> = kids.flatten().flatMap { k -> listOf(path to k) + k.all(if (path.isEmpty()) k.name else "$path, ${k.name}") }
}
/** A row that does something when it is tapped, and has no page of its own. */
private fun Act(id: String, name: String, about: String, icon: String, tint: Int, value: () -> String = { "" }, dot: (() -> Boolean)? = null, act: () -> Unit) = Sec(id, name, about, icon, tint, value, dot, act)
private fun to(id: String, arg: String = ""): () -> Unit = { Nav.go(id, arg) }
private fun onOff(v: Boolean) = if (v) "On" else "Off"
private const val PINK = 0; private const val TEAL = 1; private const val VIOLET = 2; private const val AMBER = 3; private const val BLUE = 4; private const val GREEN = 5
@Composable private fun tintOf(k: Int): Color { val c = listOf(Color(0xFFE0559A), Color(0xFF12A5A0), Color(0xFF8B62E8), Color(0xFFDD8A1C), Color(0xFF3F7DE8), Color(0xFF2E9E57))[k]; return if (pal.dark) mix(c, Color.White, .22f) else c }

@Composable
fun RowScope.Done() = T("Done", 15f, pal.accent, FontWeight.SemiBold, modifier = Modifier.tap { Nav.go("chat") }.padding(horizontal = 12.dp, vertical = 12.dp))

private fun agent(h: String, icon: String, tint: Int, kids: List<Sec>) = Sec(h, Hands.name(h), kids.joinToString { it.name }, icon, tint, { if (Hands.installed(h)) Hands.info[h]?.version.orEmpty() else "Not installed" }, { Hands.installed(h) }, kids = listOf(kids))
private fun account(h: String, name: String) = Sec("$h-account", name, "Install, log in, test", Ico.term, BLUE, { if (Hands.installed(h)) Hands.info[h]?.version.orEmpty() else "Not installed" }, { Hands.installed(h) }, to("harness", h))
private fun providers(h: String) = Act("$h-providers", "Providers", "Your Custom API, its base URL and model", Ico.link, GREEN, { if (Prefs.handCfg(h).optBoolean("login")) "Login" else Engine.apis().let { a -> (a.firstOrNull { it.id == Prefs.handCfg(h).optString("api") } ?: Engine.brain().first)?.name.orEmpty() } }) { Nav.sheet { ApiSheet { q -> Nav.sheet { ModelSheet(q, Prefs.handCfg(h).optString("model")) { z -> Prefs.handCfg(h) { remove("login"); put("api", q.id); put("model", z) } } } } } }
private fun defaults(h: String) = Sec("$h-defaults", "Defaults", "The model it starts with", Ico.tune, VIOLET, { Prefs.handCfg(h).optString("model").ifBlank { Engine.brain().second }.substringAfterLast('/') }, go = to("harness", h))
private fun mcp(h: String) = Sec("$h-mcp", "MCP Servers", "Tools from elsewhere", Ico.hub, BLUE, { Plugins.count() }, go = to("mcp"))
private fun plugs(h: String) = Sec("$h-plugins", "Plugins", "From GitHub or a ZIP file", Ico.plug, VIOLET, { "${Kits.got().length()}" }, go = to("kits"))
private fun skills(h: String) = Sec("$h-skills", "Skills", "Short instructions for one kind of work", Ico.book, VIOLET, { "${Skills.on().size} on" }, go = to("skills"))
private fun perms(h: String) = Sec("$h-permissions", "Permissions", "May it run commands without asking", Ico.shield, AMBER, { turbo() }, { Prefs.ask == "never" }, to("set", "commands"))
private fun turbo() = when (Prefs.ask) { "always" -> "Ask me first"; "risky" -> "Ask when risky"; else -> "Auto-run" }

/** The whole tree. */
val sets: Sec get() = Sec("home", "Settings & Preferences", "", Ico.tune, 0, kids = listOf(
    listOf(
        Sec("themes", "Themes", "Light and dark, your own, or one the AI makes", Ico.paint, PINK, { Prefs.theme }, go = to("themes")),
        Sec("language", "Language", "The language of the app", Ico.at, TEAL, { Prefs.uiLang.ifBlank { "English" } }, kids = listOf(listOf(
            Sec("lang-texts", "Texts", "Look at or change single texts", Ico.edit, BLUE, go = null, body = { LangTexts() }),
            Act("lang-new", "Add a language", "Your AI translates the app once", Ico.plus, GREEN) { Nav.prompt("Which language?", hint = "for example: Khasi", yes = "Translate") { if (it.isNotBlank()) Tr.make(it) } },
            Sec("lang-files", "Share or bring back", "A language as a file", Ico.share, VIOLET, body = { LangFiles() })))) { LangBody() },
        Sec("appearance", "Appearance", "Text, fonts, wallpaper, chat and bars", Ico.tune, VIOLET, kids = listOf(
            listOf(Sec("wallpaper", "Chat wallpaper", "A picture behind the pages", Ico.image, PINK, { if (Prefs.wallpaper == "none") "None" else "On" }, go = to("wallpaper")),
                Sec("glass", "Glass and motion", "See-through panels and moving pages", Ico.star, BLUE) { Panel { TogRow("Moving pages", "Pages fade when they change", Prefs.motion) { Prefs.motion = it }; Line(16.dp); if (Prefs.wallpaper == "none") RowItem("See-through panels", "They need a wallpaper", arrow = true) { Nav.go("wallpaper") } else Slide(Prefs.glass, 0f..0.8f, "See-through panels", "${(Prefs.glass * 100).toInt()}%") { Prefs.glass = it } } },
                Sec("text-size", "Text size", "App, answers, code and terminal", Ico.full, TEAL, { "${(Prefs.sizeApp * 100).toInt()}%" }, go = to("fonts")), Sec("custom-fonts", "Custom fonts", "Your own font files", Ico.file, AMBER, { Prefs.fontApp.substringBeforeLast('.') }, go = to("fonts"))),
            listOf(Sec("chat-nav", "Chat navigation", "What a chat shows and does", Ico.chat, BLUE, kids = listOf(listOf(
                    Sec("read-aloud", "Read aloud", "Answers are spoken", Ico.wave, TEAL, { onOff(Prefs.readAloud) }) { Panel { TogRow("Read every answer aloud", "In the open chat", Prefs.readAloud) { Prefs.readAloud = it }; Line(16.dp); RowItem("Voice", null, arrow = true) { Nav.go("voices") } } },
                    Sec("details", "Message details", "Tokens and savings under an answer", Ico.info, BLUE, { onOff(Prefs.showUse) }) { Panel { TogRow("Show tokens under answers", null, Prefs.showUse) { Prefs.showUse = it } } },
                    Sec("steps", "Agent steps", "Commands and changes in a chat", Ico.tree, VIOLET, { if (Prefs.foldSteps) "Folded" else "Open" }) { Panel { TogRow("Fold the steps when done", "One line instead of the whole list", Prefs.foldSteps) { Prefs.foldSteps = it } } },
                    Sec("links", "Links", "Where a web address opens", Ico.link, GREEN, { if (Prefs.links == "phone") "Phone" else "Arin" }) { Panel(pad = 14.dp) { Seg(listOf("arin" to "Arin's browser", "phone" to "The phone's browser"), Prefs.links) { Prefs.links = it } } },
                    Sec("agent-picker", "Agent picker", "Which agents a new chat offers", Ico.hub, AMBER, { "${Hands.on.size} shown" }) { Hint("Hold an agent in a new chat to open its settings."); AgentSwitches() },
                    Sec("chat-header", "Header", "The line under the title", Ico.up, PINK, { onOff(Prefs.subtitle) }) { Panel { TogRow("Show who does the work", null, Prefs.subtitle) { Prefs.subtitle = it }; Line(16.dp); RowItem("New chat page"); Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) { Seg(listOf("ask" to "Question and agents", "peaks" to "Arin's mountains"), Prefs.home) { Prefs.home = it } } } },
                    Sec("chat-side", "Sessions list", "The menu at the side", Ico.menu, TEAL) { Panel { TogRow("Also show Arin's own chats", "Those of the original Chat tab", Prefs.sideOld) { Prefs.sideOld = it } } },
                    Sec("jump", "Jump button", "To the end, and to your last question", Ico.down, BLUE, { onOff(Prefs.jump) }) { Panel { TogRow("Show the jump buttons", null, Prefs.jump) { Prefs.jump = it } } },
                    Sec("enter", "Enter key", "Sends, or makes a new line", Ico.up, GREEN, { if (Prefs.enterSends) "Sends" else "New line" }) { Panel { TogRow("Enter sends the message", null, Prefs.enterSends) { Prefs.enterSends = it } } }))),
                Sec("bottom-nav", "Bottom navigation", "Chat, Code, Terminal, Files, All pages", Ico.pages, TEAL, { onOff(Prefs.bottomBar) }) { Panel { TogRow("Show the bar at the bottom", null, Prefs.bottomBar) { Prefs.bottomBar = it } } },
                Sec("pills", "Floating button", "Your pages from everywhere", Ico.float, VIOLET, { onOff(Prefs.pill) }) { PillBody() }))),
        Sec("pets", "Pets", "A small friend on the screen", Ico.heart, PINK, { if (Prefs.pet.startsWith("/")) "Mine" else Prefs.pet.replaceFirstChar { it.uppercase() } }, kids = listOf(listOf(
            Sec("my-pets", "My pets", "Choose one, or none", Ico.heart, PINK, go = to("pet")), Sec("pet-add", "Add a pet", "From a picture of yours", Ico.plus, GREEN, body = { PetAdd() }),
            Sec("pet-how", "Behaviour", "Size and movement", Ico.tune, VIOLET) { Panel { Slide(Prefs.petSize.toFloat(), 40f..120f, "Size", "${Prefs.petSize}") { Prefs.petSize = it.roundToInt() }; TogRow("It moves", null, Prefs.petMoves) { Prefs.petMoves = it } } },
            Sec("pet-outside", "Outside Arin", "Also over other apps", Ico.float, BLUE, { onOff(Prefs.petOver) }) { Panel { TogRow("Also over other apps", "Needs Android's permission", Prefs.petOver) { FloatService.pet(it) } } },
            Sec("pet-power", "Saving power", "Sits still while the phone saves battery", Ico.battery, AMBER, { onOff(Prefs.petRest) }) { Panel { TogRow("Rest while the phone saves battery", null, Prefs.petRest) { Prefs.petRest = it } } }))) ,
        Sec("home-screen", "Home screen", "Widget, icons and floating chat", Ico.pages, TEAL, kids = listOf(listOf(
            Act("widgets", "Widget", "Newest chats and scripts", Ico.mini, TEAL) { val m = android.appwidget.AppWidgetManager.getInstance(Prefs.app); if (m.isRequestPinAppWidgetSupported) m.requestPinAppWidget(android.content.ComponentName(Prefs.app, ChatsWidget::class.java), null, null) else Nav.say("Hold the home screen, choose Widgets, then Arin") },
            Sec("home-chats", "Chats", "Floating chat over other apps", Ico.chat, BLUE, { onOff(Prefs.floating) }, go = to("floating")), Sec("home-menu", "Page icons", "Hold a page to put its icon on the home screen", Ico.pin, VIOLET, go = to("pages")),
            Sec("home-scripts", "Scripts", "One tap runs a command", Ico.bolt, AMBER, { "${Scripts.all().size}" }, go = to("scripts")), Act("home-terminal", "Terminal icon", "Puts a terminal on the home screen", Ico.term, GREEN) { Pins.pin("page-term", "Terminal", "term", "", Pins.picture(Ico.term, 0xFF1C222B.toInt())) },
            Sec("home-security", "Private Space", "Locked notes and passwords", Ico.lock, PINK, go = to("private"))))),
        Sec("file-picker", "Files in other apps", "Arin's files in Android's file picker", Ico.folder, AMBER, { onOff(Share.on()) }) { Panel { var on by remember { mutableStateOf(Share.on()) }; TogRow("Show Arin's files to other apps", "In Android's own “open file” window, only when you pick one", on) { on = it; Share.set(it) } }; Hint("To send a file from another app to Arin, use Share there.") },
        Sec("stem", "STEM & diagrams", "Formulas and drawings in answers", Ico.chart, GREEN, kids = listOf(listOf(
            Sec("stem-words", "Instructions", "Tells the AI that it can use them", Ico.edit, BLUE, { onOff(Prefs.stemHint) }) { Panel { TogRow("Tell the AI about formulas and diagrams", "Adds about 40 tokens to a request", Prefs.stemHint) { Prefs.stemHint = it } } },
            Sec("stem-draw", "Drawing", "How they are shown", Ico.eye, TEAL) { Panel { TogRow("Draw formulas", "LaTeX between dollar signs", Prefs.maths) { Prefs.maths = it }; Line(16.dp); TogRow("Draw diagrams", "Mermaid blocks", Prefs.diagrams) { Prefs.diagrams = it } } }))),
        Sec("servers", "Where agents run", "Arin's Linux, and your other computers", Ico.screen, BLUE, { if (Engine.linuxReady()) "Arin" else "Not installed" }, Engine::linuxReady, kids = listOf(listOf(
            Sec("ssh", "SSH", "Log in to your own servers", Ico.link, TEAL, { "${Ssh.all().size}" }, go = to("ssh")), Sec("forwards", "Port forwards", "Use a server's port here", Ico.git, VIOLET, body = { Forwards() }),
            Sec("ubuntu", "Ubuntu", "Packages, storage, clean up", Ico.box, AMBER, kids = listOf(listOf(
                Act("ub-packages", "Packages", "Bring the programs up to date", Ico.load, GREEN) { Terms.wanted = "apt-get update && apt-get -y upgrade" to "/root"; Nav.go("term") }, Sec("ub-storage", "Storage", "What fills the phone", Ico.sdcard, AMBER, go = to("storage")), Act("ub-network", "Network", "Which programs listen", Ico.wifi, BLUE) { Terms.wanted = "ss -tlnp 2>/dev/null || netstat -tln" to "/root"; Nav.go("term") },
                Act("ub-clean", "Maintenance", "Frees space of old downloads", Ico.again, TEAL) { Terms.wanted = "apt-get -y autoremove; apt-get clean; rm -rf ~/.npm/_cacache; df -h / | tail -1" to "/root"; Nav.go("term") }, Sec("ub-backup", "Backup", "Projects and settings in one file", Ico.load, VIOLET, go = to("backup"))))),
            Sec("chroot", "Root mode (chroot)", "For rooted phones", Ico.lock, PINK, { if (Share.rooted()) "Root found" else "Not rooted" }) { Hint(if (Share.rooted()) "This phone has root. Arin's Ubuntu runs without it, and every agent works. A chroot is not built into Arin." else "This phone is not rooted. Arin's Ubuntu needs no root, and every agent works in it.") }))) { EngineBody() },
        Sec("pc", "Connect to PC", "Your computer works in Arin's Linux", Ico.bag, TEAL, { onOff(Pc.on) }) { PcBody() }),
    listOf(
        Sec("agents", "Agents", "Which are on, and what all of them know", Ico.hub, AMBER, { Hands.on.joinToString(" + ") { Hands.short(it) } }, kids = listOf(listOf(
            Sec("agent-select", "Agent selection", "Install, switch on or off", Ico.check, GREEN, { "${Hands.on.size} on" }, go = to("harnesses")), Act("who", "Who does the work", "One agent, One Brain or all at once", Ico.team, VIOLET, { Talk.now.label }) { Nav.sheet { Picker(Talk.now) } }, Act("saver", "Credit saver", "How little is sent to your API", Ico.chart, GREEN, { when (Prefs.saver) { "shared" -> "Shortest"; "lean" -> "Lean"; "own" -> "Original"; "full" -> "Off"; else -> "Auto" } }) { Nav.sheet { Picker(Talk.now) } },
            Sec("context", "Global context", "Your words for every agent", Ico.edit, BLUE, { onOff(Prefs.contextOn && Prefs.context.isNotBlank()) }, go = to("standing")), Sec("queue", "Message queue", "Messages while an agent works", Ico.menu, AMBER, { if (Prefs.steer) "To the agent" else "In a row" }) { Panel(pad = 14.dp) { T("A message you send during work", 14.5f); Spacer(Modifier.height(10.dp)); Seg(listOf(true to "Goes to the agent now", false to "Waits in the row"), Prefs.steer) { Prefs.steer = it } }; Hint("Holding the send button always puts it in the row.") },
            Sec("agent-memory", "Agent memory", "Facts for every chat", Ico.mark, PINK, { onOff(Prefs.useFacts) }, go = to("memory")), Act("agent-history", "History", "Chats, archive, bring one back", Ico.clock, TEAL, { "${Talk.chats.size}" }) { Nav.menu = true }, Sec("agent-tools", "Tools", "Phone, browser, notes and web", Ico.tune, BLUE, go = to("tools-help")), Sec("usage", "Usage", "Tokens, requests and savings", Ico.chart, GREEN, go = to("usage")),
            Act("wait", "Waiting time", "Minutes before a silent API is given up", Ico.clock, AMBER, { "${Prefs.timeout} min" }) { Nav.prompt("Minutes to wait", "${Prefs.timeout}") { it.toIntOrNull()?.let { m -> Prefs.timeout = m.coerceIn(1, 240) } } }))),
        Sec("agy", "Antigravity", "Account & CLI, MCP servers, skills & plugins, commands", Ico.up, BLUE, { if (Hands.installed("agy")) "" else "Not installed" }, if (Hands.installed("agy")) null else ({ false }), kids = listOf(
            listOf(account("agy", "Account & CLI"), providers("agy"), Sec("cloud", "Cloud agents", "On Google's machines", Ico.globe, BLUE, { "Google login" }) { Hint("Cloud agents run at Google and only with a Google account that has them. Arin's agents run on this phone. With your own login you can use Google's page:"); Btn("Open Google Antigravity") { Nav.go("browser", "https://antigravity.google") } }, Sec("agy-voice", "Voice calls", "Talk instead of typing", Ico.mic, TEAL, go = to("set", "jarvis"))),
            listOf(mcp("agy"), Sec("agy-skills", "Skills & Plugins", "Instructions and tools", Ico.star, VIOLET, { "${Skills.on().size} skills, ${Kits.got().length()} plugins" }, go = to("kits")), Sec("commands", "Commands & Permissions", "Runs by itself, or asks", Ico.shield, AMBER, { turbo() }, { Prefs.ask == "never" }) { PermBody() }))),
        agent("claude", Ico.star, AMBER, listOf(account("claude", "Account"), defaults("claude"), providers("claude"), perms("claude"), mcp("claude"), plugs("claude"), skills("claude"), Sec("claude-memory", "Memory", "What it keeps", Ico.mark, PINK, go = to("memory")), Sec("claude-advanced", "Advanced", "Arin's Claude Code page", Ico.tune, BLUE, go = to("cc-settings")))),
        agent("opencode", Ico.square, GREEN, listOf(account("opencode", "Program"), defaults("opencode"), providers("opencode"), mcp("opencode"), skills("opencode"))),
        agent("codex", Ico.code, VIOLET, listOf(account("codex", "Account"), Sec("codex-usage", "Usage", "Tokens and requests", Ico.chart, GREEN, go = to("usage")), providers("codex"), perms("codex"), mcp("codex"), plugs("codex"), skills("codex"))),
        Sec("local", "Local models", "An AI on the phone itself", Ico.phone, TEAL, go = to("arin-settings")),
        agent("dsh", Ico.bolt, BLUE, listOf(account("dsh", "Program"), providers("dsh"), mcp("dsh"), plugs("dsh"), skills("dsh"), Sec("dsh-browser", "Browser", "Arin's browser for the agent", Ico.globe, TEAL, go = to("browser")), perms("dsh"))),
        Sec("teams", "Teams", "Agents with names, roles and routines", Ico.team, VIOLET, { "${Teams.list.size}" }, kids = listOf(listOf(
            Sec("teams-all", "Your teams", "Members, roles, goals, routines", Ico.team, VIOLET, { "${Teams.list.size}" }, go = to("teams")), Sec("teams-know", "Knowledge", "Your words and facts for all of them", Ico.book, BLUE, go = to("standing")), Act("teams-history", "History", "Chats of the teams", Ico.clock, TEAL) { Nav.menu = true }, Sec("teams-notes", "Notifications", "When a team is done or needs you", Ico.bell, AMBER, { onOff(Prefs.alerts) }, go = to("set", "notify")), Sec("teams-usage", "Usage", "What they used", Ico.chart, GREEN, go = to("usage"))))),
        Sec("jarvis", "Jarvis", "Voice control: speak, and Arin does it", Ico.wave, TEAL, { "" }, kids = listOf(
            listOf(Act("jv-start", "Talk now", "Arin's voice assistant", Ico.mic, GREEN) { Nav.need(android.Manifest.permission.RECORD_AUDIO) { if (it) { com.arin.app.Launch.voicePending = true; Overlay.aside = true } } }, Act("jv-agent", "Agent and model", "Your main model answers", Ico.hub, AMBER, { Engine.brain().second.substringAfterLast('/') }) { Nav.sheet { Picker(Talk.now) } }, Sec("jv-person", "Personality", "How it should talk", Ico.heart, PINK, go = to("standing")), Sec("jv-wake", "Wake word", "Works with the phone locked", Ico.bell, VIOLET, go = to("arin-settings"))),
            listOf(Sec("jv-listen", "Listening", "Dictation language", Ico.mic, BLUE, { Prefs.language.ifBlank { "Phone" } }, go = to("voices")), Sec("jv-phrases", "Phrases", "Words that send or start over", Ico.chat, TEAL, { Prefs.sendWords }, go = to("voices")), Sec("jv-voice", "Voice", "Which voice reads", Ico.wave, GREEN, go = to("voices")), Sec("jv-read", "Announcements", "Answers read aloud", Ico.book, AMBER, { onOff(Prefs.readAloud) }, go = to("set", "read-aloud"))),
            listOf(Sec("jv-tasks", "Tasks", "Routines and reminders", Ico.clock, VIOLET, { "${Timers.all().size}" }, go = to("timers")), Sec("jv-approve", "Approvals", "May it act without asking", Ico.shield, AMBER, { turbo() }, go = to("set", "commands")), Sec("jv-screen", "Screen and phone", "Reads and presses for you", Ico.phone, BLUE, go = to("arin-settings")), Sec("jv-outside", "Outside Arin", "Floating chat over other apps", Ico.float, TEAL, { onOff(Prefs.floating) }, go = to("floating")))))),
    listOf(
        Sec("extensions", "Custom Plugins", "Installed ones and repositories", Ico.plug, VIOLET, { "${Kits.got().length()}" }, go = to("kits")),
        Sec("slash", "Slash Commands", "Your own words after /", Ico.bolt, AMBER, { "${Slash.mine().size}" }, go = to("prompts")),
        Act("checkpoints", "Project checkpoints", "Every step can be taken back", Ico.clock, BLUE, { "On" }) { Nav.go("points", Talk.now.id) }),
    listOf(
        Sec("terminal", "Terminal", "Text, keys, sessions, Linux", Ico.term, VIOLET, { "Local" }, kids = listOf(listOf(
            Sec("t-open", "Sessions", "Open terminals", Ico.pages, BLUE, { "${Terms.all.size}" }, go = to("term")), Sec("t-connect", "Connection", "This phone, or a computer by SSH", Ico.link, TEAL, go = to("ssh")), Sec("t-text", "Text", "Size and font", Ico.full, AMBER, { "${Prefs.sizeTerm.toInt()}" }, go = to("fonts")),
            Sec("t-keys", "Keyboard and keys", "The rows of extra keys", Ico.mini, VIOLET, { onOff(Prefs.termKeys) }) { Panel { TogRow("Show the extra keys", "ESC, CTRL, arrows and more", Prefs.termKeys) { Prefs.termKeys = it }; Line(16.dp); RowItem("Your own row", Prefs.termRow.ifBlank { "Words or signs, with spaces between them" }, arrow = true) { Nav.prompt("Your own row of keys", Prefs.termRow, "for example: sudo git | && $") { Prefs.termRow = it } } } },
            Sec("t-gestures", "Gestures", "What fingers do there", Ico.thumb, GREEN) { Panel(pad = 16.dp) { listOf("Hold a word to mark it, then Send to chat.", "Hold CTRL to stop a program.", "Hold a tab to give it a name.", "Drag to look at older lines.").forEach { T(it, 14.5f, modifier = Modifier.padding(vertical = 5.dp)) } } },
            Sec("t-linux", "Linux", "Install, tools, updates", Ico.box, TEAL, { if (Engine.linuxReady()) "Ready" else "Not installed" }, Engine::linuxReady, to("arin-settings")), Sec("t-termux", "Termux", "Arin's older way, still there", Ico.phone, PINK, go = to("arin-settings"))))),
        Sec("utilities", "Utilities", "Git, network, APKs, desktop, building", Ico.bag, TEAL, kids = listOf(
            listOf(Sec("github", "GitHub", "Account, identity, projects", Ico.git, VIOLET, kids = listOf(listOf(Sec("gh-account", "Account", "Token for private projects", Ico.lock, AMBER, go = to("tokens")), Sec("gh-name", "Identity", "Your name on commits", Ico.edit, BLUE, body = { GitName() }), Sec("gh-repos", "Repositories", "Get a project", Ico.folder, TEAL, go = to("clone"))))), Sec("gitlab", "GitLab", "Account and projects", Ico.git, AMBER, go = to("tokens"))),
            listOf(Sec("adb", "Wireless debugging", "Test apps on this phone", Ico.wifi, GREEN, go = to("arin-settings")), Act("automation", "Android automation", "Lets the AI read and press the screen", Ico.phone, TEAL, { onOff(AppTools.canSee()) }) { Nav.open(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, Sec("netcap", "Network interceptor", "See what goes out", Ico.eye, BLUE, go = to("network"))),
            listOf(Act("rea", "REA, reverse engineering", "Take an APK apart", Ico.shield, PINK) { Vm.vm?.openReverseEngineering(); Nav.go("old") }, Sec("androiddev", "Android development", "Build an app", Ico.box, GREEN, go = to("build")), Sec("x11", "Linux desktop", "Windows, mouse, file manager", Ico.screen, VIOLET, go = to("desktop")), Sec("u-browser", "Browser", "With console and network list", Ico.globe, BLUE, go = to("browser"))),
            listOf(Sec("u-movie", "Movie Maker", "Arin's own", Ico.movie, PINK, go = to("movie")), Sec("u-games", "Games", "Arin's own", Ico.game, AMBER, go = to("games")), Sec("u-webai", "Web AI", "Arin's own", Ico.star, VIOLET, go = to("webai")), Sec("u-security", "Security", "Arin's own", Ico.shield, TEAL, go = to("security")), Sec("u-mini", "Mini apps", "Small apps the AI makes", Ico.mini, GREEN, go = to("mini-apps"))))),
        Sec("device", "Phone", "Battery, notices, screen", Ico.phone, AMBER, kids = listOf(listOf(
            Sec("battery", "Battery", "Work with the screen off", Ico.battery, GREEN, go = to("battery")), Sec("helpers", "Keep agents running", "Android's limit on helper programs", Ico.bolt, AMBER, go = to("helpers")),
            Sec("notify", "Notifications", "Done, or needs you", Ico.bell, PINK, { onOff(Prefs.alerts) }) { Panel { TogRow("Notice when work is done", "Or when Arin needs you", Prefs.alerts) { Prefs.alerts = it }; Line(16.dp); RowItem("Android's own switches", "Sound, vibration, kinds", arrow = true) { Nav.open(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, Prefs.app.packageName)) } } },
            Sec("keep-screen", "Keep the screen on", "While Arin is open", Ico.eye, BLUE, { onOff(Prefs.keepScreen) }) { Panel { TogRow("Keep the screen on", "From the next time a page opens", Prefs.keepScreen) { v -> Prefs.keepScreen = v; Nav.activity.get()?.window?.let { w -> val k = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON; if (v) w.addFlags(k) else w.clearFlags(k) } } } },
            Act("permissions", "App permissions", "What Android lets Arin do", Ico.lock, VIOLET) { Nav.open(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + Prefs.app.packageName))) }))),
        Sec("recovery", "Data & recovery", "Backups, storage, start over", Ico.sdcard, BLUE, kids = listOf(listOf(
            Sec("backups", "Backups", "Save everything, bring it back", Ico.load, GREEN, go = to("backup")), Sec("protect", "Data protection", "Android asks before Arin is removed", Ico.shield, AMBER, { onOff(KeepArin.on()) }) { Panel { var on by remember { mutableStateOf(KeepArin.on()) }; LaunchedEffect(Unit) { while (true) { delay(1000); on = KeepArin.on() } }; TogRow("Ask before Arin is uninstalled", "Off unless you want it. You can switch it off at any time.", on) { KeepArin.set(it) } } },
            Sec("storage", "Storage", "What fills the phone", Ico.sdcard, TEAL, go = to("storage")), Sec("reset", "Reset these settings", "Chats, keys and files stay", Ico.undo, PINK, body = { ResetBody() })))),
        Sec("about", "About & help", "Help, news, checks, developer", Ico.info, PINK, { version() }, kids = listOf(listOf(
            Sec("help", "Help", "What everything does", Ico.help, BLUE, go = to("help")), Sec("changelog", "What is new", "", Ico.star, AMBER, { version() }, go = to("news")), Sec("updates", "Updates", "Arin updates itself", Ico.again, GREEN, go = to("update")), Sec("trouble", "Something doesn't work", "Checks and repairs", Ico.shield, PINK, go = to("trouble")),
            Sec("developer", "Developer", "Logs and the engine", Ico.code, VIOLET, kids = listOf(listOf(Sec("dev-logs", "Logs", "What Arin wrote down", Ico.file, BLUE, go = to("logs")), Sec("dev-engine", "The engine", "Start, stop, address", Ico.play, TEAL, go = to("set", "servers"))))), Sec("licences", "Open libraries", "Licences of what comes from others", Ico.book, TEAL, go = to("licences")))))),
    listOf(
        Sec("arin-own", "Arin's own settings", "Every setting Arin had before", Ico.tune, GREEN, go = to("arin-settings")), Sec("arin-list", "The earlier settings page", "The list of versions 415 to 417", Ico.menu, BLUE, go = to("arin-list")))))

private fun find(id: String): Sec? = sets.let { s -> s.all().firstOrNull { it.second.id == id }?.second }

@Composable
private fun SecRow(s: Sec, path: String = "") {
    val p = pal; val t = tintOf(s.tint); val v = s.value(); val d = s.dot?.invoke()
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).tap(onClick = s::open).padding(horizontal = 14.dp, vertical = 10.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(t.copy(alpha = .14f)), Alignment.Center) { Icon24(s.icon, t, 20.dp) }
        Column(Modifier.weight(1f)) { T(s.name, 16f, weight = FontWeight.Medium, lines = 2); if (path.isNotEmpty()) T(path, 12.5f, p.muted, lines = 1) }
        if (d != null) Box(Modifier.size(8.dp).clip(CircleShape).background(if (d) p.ok else p.warn))
        if (v.isNotBlank()) T(v, 13.5f, p.muted, lines = 1, modifier = Modifier.widthIn(max = 130.dp))
        Icon24(Ico.next, p.muted, 17.dp)
    }
}
@Composable
private fun Groups(l: List<List<Sec>>) = l.forEach { g -> Panel(Modifier.padding(bottom = 14.dp)) { g.forEachIndexed { i, s -> if (i > 0) Line(16.dp); SecRow(s) } } }

@Composable
fun SetHome() = Page("Settings & Preferences", actions = { Done() }) {
    var q by remember { mutableStateOf("") }; val all = remember(Prefs.uiLang) { sets }; LaunchedEffect(Unit) { runCatching { Hands.refresh() }; Pc.look() }
    Field(q, { q = it }, "Search settings", icon = Ico.search); Spacer(Modifier.height(14.dp))
    if (q.isNotBlank()) {
        val w = q.trim().split(' '); val hit = all.all().filter { (path, s) -> w.all { x -> "$path ${s.name} ${s.about} ${Tr.of(s.name)}".contains(x, true) } }.distinctBy { it.second.id }.take(40)
        if (hit.isEmpty()) Empty(Ico.search, "No such setting here", "Arin's own settings have more.", "Open them") { Nav.go("arin-settings") } else Panel { hit.forEachIndexed { i, (path, s) -> if (i > 0) Line(16.dp); SecRow(s, path) } }
    } else {
        Panel(Modifier.padding(bottom = 14.dp), pad = 14.dp) { T("Style of the app", 14f, pal.muted); Spacer(Modifier.height(8.dp)); Seg(listOf(false to "AntiGem style", true to "Arin original"), false, strong = true) { if (it) Nav.confirm("Change to Arin's original screens?", "Everything looks as before. The small round button at the edge opens all new tools there, and brings you back here.", "Change") { Overlay.original(true) } } }
        Groups(all.kids)
    }
}

@Composable
fun SetPage(id: String) {
    val s = find(id) ?: return Page("Not here") { Hint(id) }
    LaunchedEffect(id) { runCatching { Hands.refresh() } }
    Page(s.name, s.about, actions = { Done() }) { s.body?.invoke(this); if (s.body != null && s.kids.isNotEmpty()) Spacer(Modifier.height(14.dp)); Groups(s.kids) }
}

// ------------------------------------------------------------------------------------------------ what changes right there

@Composable
private fun AgentSwitches() = Panel { Hands.all.forEachIndexed { i, (h, n) -> if (i > 0) Line(16.dp); TogRow(n, if (Hands.installed(h)) null else "Installed with its first message", !Prefs.isOff(h)) { Prefs.setOff(h, !it) } } }

@Composable
private fun PermBody() {
    Panel { listOf(Triple("never", "Auto-run (Turbo)", "It never asks"), Triple("risky", "Ask before risky steps", "Deleting, sending, installing"), Triple("always", "Ask me first", "You allow each command")).forEachIndexed { i, (k, n, a) -> if (i > 0) Line(16.dp); RowItem(n, a, trail = { if (Prefs.ask == k) Icon24(Ico.check, pal.accent) }) { Prefs.ask = k } } }
    Hint("This counts for every agent on your API. On a login, an agent works with full access.")
}

@Composable
private fun PillBody() {
    Panel { TogRow("Show the floating button", "A tap opens your pages. Drag it up, down, or to the other side.", Prefs.pill) { Prefs.pill = it }; Line(16.dp); Column(Modifier.padding(14.dp)) { Seg(listOf(true to "Left", false to "Right"), Prefs.pillLeft) { Prefs.pillLeft = it } } }
    Label("Pages in it"); val l = Prefs.pillPages.split(',').filter { it.isNotBlank() }
    @OptIn(ExperimentalLayoutApi::class) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { pillDoors.distinctBy { it.to }.forEach { d -> val on = d.to in l; Chip(d.name, on, line = true) { Prefs.pillPages = (if (on) l - d.to else l + d.to).joinToString(",") } } }
}

@Composable
private fun PetAdd() {
    var tick by remember { mutableIntStateOf(0) }; val dir = File(Prefs.app.filesDir, "brain/pets"); val l = remember(tick) { dir.listFiles().orEmpty().sortedBy { it.lastModified() } }
    Hint("A picture with a see-through background (PNG or WebP) looks best.")
    Btn("Choose a picture", Modifier.fillMaxWidth(), icon = Ico.image) { Nav.pick("image/*", false) { u -> u.firstOrNull()?.let { x -> onMain { val f = File(dir.apply { mkdirs() }, "pet-${System.currentTimeMillis()}.png"); val ok = withContext(Dispatchers.IO) { runCatching {
        val b = Prefs.app.contentResolver.openInputStream(x)!!.use { android.graphics.BitmapFactory.decodeStream(it) }!!; val k = 320f / maxOf(b.width, b.height); android.graphics.Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true).let { s -> f.outputStream().use { s.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) } } }.isSuccess }
        if (ok) { FloatService.choose(f.path); tick++ } else Nav.say("That picture could not be read") } } } }
    if (l.isNotEmpty()) { Label("Yours"); Panel { l.forEachIndexed { i, f -> if (i > 0) Line(16.dp); Row(Modifier.fillMaxWidth().tap { FloatService.choose(if (Prefs.pet == f.path) "none" else f.path) }.padding(12.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) { PetView(f.path, Modifier.size(52.dp)); T(if (Prefs.pet == f.path) "On the screen" else "Tap to choose", 14.5f, modifier = Modifier.weight(1f)); IconBtn(Ico.bin, "Delete this pet", pal.muted, 19.dp) { if (Prefs.pet == f.path) FloatService.choose("none"); f.delete(); tick++ } } } } }
}

@Composable
private fun LangBody() {
    var tick by remember { mutableIntStateOf(0) }; val mine = remember(tick, Tr.busy) { Tr.mine() }; val p = pal
    if (Tr.busy.isNotEmpty()) Panel(Modifier.padding(bottom = 12.dp), p.card, 14.dp) { Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { Busy(); T("Translating " + Tr.busy, 14.5f, modifier = Modifier.weight(1f)); Chip("Stop") { Tr.halt() } } }
    Panel { RowItem("English", trail = { if (Prefs.uiLang.isEmpty()) Icon24(Ico.check, p.accent) }) { Tr.use("") }
        mine.forEach { l -> Line(16.dp); val n = remember(l, Tr.busy) { Tr.read(l).size }; val all = remember { Tr.words().size }; RowItem(l, if (n < all) "$n of $all texts" else null, trail = { if (n < all && Tr.busy.isEmpty()) Chip("Go on") { Tr.make(l) }; if (Prefs.uiLang == l) Icon24(Ico.check, p.accent) else IconBtn(Ico.bin, "Delete $l", p.muted, 18.dp, 42.dp) { Tr.drop(l); tick++ } }) { Tr.use(l) } } }
    Label("Others"); Hint("Your own AI translates the new pages once. That is about 1,900 short texts, roughly 40,000 to 90,000 tokens of your credit. After that it costs nothing. Arin's original screens stay in English.")
    @OptIn(ExperimentalLayoutApi::class) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { Tr.known.filter { it !in mine }.forEach { l -> Chip(l, line = true) { Nav.confirm("Translate the app into $l?", "Your main model does it once, for roughly 40,000 to 90,000 tokens. You can stop and go on later.", "Translate") { Tr.make(l) } } } }
}
@Composable
private fun LangTexts() {
    val l = Prefs.uiLang; if (l.isEmpty()) { Hint("Choose another language than English first. Then you can change its texts here."); return }
    var q by remember { mutableStateOf("") }; Field(q, { q = it }, "Search a text", icon = Ico.search); Spacer(Modifier.height(10.dp))
    Panel { Tr.map.entries.filter { q.isBlank() || it.key.contains(q, true) || it.value.contains(q, true) }.take(60).forEachIndexed { i, (a, b) -> if (i > 0) Line(16.dp); Column(Modifier.fillMaxWidth().tap { Nav.prompt("In $l", b, text = a, lines = 2) { v -> if (v.isNotBlank()) Tr.write(l, Tr.map + (a to v)) } }.padding(14.dp)) { Text2(b, 15f, pal.text); Text2(a, 13f, pal.muted) } } }
}
@Composable private fun Text2(s: String, size: Float, c: Color) = T(androidx.compose.ui.text.AnnotatedString(s), size, c)
@Composable
private fun LangFiles() {
    val mine = remember(Tr.busy) { Tr.mine() }
    Panel { mine.forEach { l -> RowItem("Share $l", icon = Ico.share) { Out.shareText("arin-$l.json", Tr.file(l).readText()) }; Line(16.dp) }
        RowItem("Bring in a language file", icon = Ico.load) { Nav.pick("*/*", false) { u -> u.firstOrNull()?.let { x -> onMain { val s = withContext(Dispatchers.IO) { runCatching { Prefs.app.contentResolver.openInputStream(x)!!.use { it.readBytes().decodeToString() }.also { JSONObject(it) } }.getOrNull() }; if (s == null) Nav.say("That is not a language file") else Nav.prompt("Name of the language") { n -> if (n.isNotBlank()) { Tr.file(n).writeText(s); Tr.use(n) } } } } } } }
}

@Composable
private fun EngineBody() {
    val p = pal; var up by remember { mutableStateOf<Boolean?>(null) }; var busy by remember { mutableStateOf(false) }
    LaunchedEffect(busy) { up = Engine.linuxReady() && Engine.alive() }
    Panel(pad = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) { Box(Modifier.size(10.dp).clip(CircleShape).background(if (up == true) p.ok else p.muted)); T("Arin's Linux on this phone", 16f, weight = FontWeight.Medium) }
        T(if (!Engine.linuxReady()) "Not installed yet." else if (up == true) "The engine runs at 127.0.0.1, port ${Engine.address()?.first ?: "?"}. Only this phone can reach it, with a secret key. Chats work in /root/.arin/brain/chats, projects in ${Proj.HOME}." else "The engine is asleep. It starts with the next message.", 14f, p.muted, modifier = Modifier.padding(vertical = 8.dp))
        if (!Engine.linuxReady()) Btn("Install it") { Nav.go("harnesses") } else Row(Modifier, Arrangement.spacedBy(8.dp)) { Btn(if (up == true) "Restart" else "Start", Modifier.weight(1f), Kind.Line, on = !busy) { busy = true; onMain { runCatching { Engine.quit(); delay(700); Engine.up() }.onFailure { Nav.say(it.message ?: "It did not start") }; busy = false } }; if (up == true) Btn("Stop", Modifier.weight(1f), Kind.Line, on = !busy) { Nav.confirm("Stop the engine?", "Work that is running ends.", "Stop", danger = true) { busy = true; onMain { Engine.quit(); delay(700); busy = false } } } }
    }
    Hint("Agents always work on this phone. Other computers are for the terminal.")
}
@Composable
private fun Forwards() {
    var h by remember { mutableStateOf(Ssh.all().firstOrNull()) }; var a by remember { mutableStateOf("8080") }; var b by remember { mutableStateOf("localhost:8080") }
    if (h == null) { Empty(Ico.link, "No computer yet", "Add one under SSH first.", "Add one") { Nav.go("ssh") }; return }
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) { Ssh.all().forEach { x -> Chip(x.name, x.name == h?.name, line = true) { h = x } } }; Spacer(Modifier.height(10.dp))
    Field(a, { a = it }, "Port on this phone", mono = true); Spacer(Modifier.height(8.dp)); Field(b, { b = it }, "Address there, for example localhost:8080", mono = true); Spacer(Modifier.height(10.dp))
    Btn("Start", Modifier.fillMaxWidth(), on = a.toIntOrNull() != null && Regex("[\\w.-]+:\\d+").matches(b.trim())) { Terms.wanted = Ssh.command(h!!).replaceFirst("ssh ", "ssh -N -L ${a.trim()}:${b.trim()} ") to "/root"; Nav.go("term") }
    Hint("It works as long as its terminal is open. Then open http://localhost:$a in Arin's browser.")
}
@Composable
private fun PcBody() {
    val p = pal; val ips = remember(Pc.on) { Pc.ips() }; LaunchedEffect(Unit) { Pc.look() }
    Hint("Your computer logs in to Arin's Linux by SSH, in the same Wi-Fi or on the phone's hotspot. VS Code can open your projects that way too (Remote SSH).")
    Panel { TogRow("Let a computer in", if (Pc.busy.isNotEmpty()) Pc.busy + "…" else "Off until you switch it on. The first time it downloads one small program.", Pc.on) { v -> if (!Engine.linuxReady()) Nav.say("Install Arin's Linux first") else if (Pc.busy.isEmpty()) onMain { runCatching { Pc.put(v) }.onFailure { Nav.say(it.message ?: "It did not start") } } } }
    if (Pc.on) { Label("On the computer"); Panel(pad = 16.dp) {
        if (ips.isEmpty()) T("The phone is in no Wi-Fi. Connect it first.", 14.5f, p.warn); ips.forEach { ip -> val s = "ssh -p ${Pc.PORT} root@$ip"; Row(verticalAlignment = Alignment.CenterVertically) { Mono(s, 13.5f, modifier = Modifier.weight(1f)); IconBtn(Ico.copy, "Copy", p.muted, 19.dp) { Out.copy(s) } } }
        Row(verticalAlignment = Alignment.CenterVertically) { T("Password", 14f, p.muted, modifier = Modifier.weight(1f)); Mono(Pc.pass, 15f); IconBtn(Ico.copy, "Copy the password", p.muted, 19.dp) { Out.copy(Pc.pass) } } }
        Hint("Whoever is in the same network and knows this password can get in. Switch it off when you are done.") }
    Spacer(Modifier.height(10.dp)); Panel { RowItem("Log in to the computer from here", "SSH", icon = Ico.link, arrow = true) { Nav.go("ssh") } }
}
@Composable
private fun GitName() {
    var n by remember { mutableStateOf("") }; var m by remember { mutableStateOf("") }; if (!Engine.linuxReady()) { Hint("This needs Arin's Linux."); return }
    LaunchedEffect(Unit) { runCatching { Engine.sh("git config --global user.name; echo '|'; git config --global user.email").second.split('|').let { n = it[0].trim(); m = it.getOrElse(1) { "" }.trim() } } }
    Field(n, { n = it }, "Name on commits"); Spacer(Modifier.height(8.dp)); Field(m, { m = it }, "E-mail on commits"); Spacer(Modifier.height(10.dp)); fun q(s: String) = "'" + s.trim().replace("'", "'\\''") + "'"
    Btn("Save", Modifier.fillMaxWidth(), on = n.isNotBlank()) { onMain { runCatching { Engine.sh("git config --global user.name ${q(n)} && git config --global user.email ${q(m)}") }.onSuccess { Nav.say("Saved") }.onFailure { Nav.say(it.message ?: "Not saved") } } }
}
@Composable
private fun ResetBody() {
    Hint("Colours, fonts, sizes, bars, pets and switches of the new pages go back to how they came. Chats, APIs, keys, logins, skills, teams, notes and files stay, and so do Arin's own settings.")
    Btn("Reset", Modifier.fillMaxWidth(), Kind.Warn) { Nav.confirm("Reset these settings?", yes = "Reset", danger = true) { FloatService.set(false); FloatService.choose("none"); Prefs.reset(); Nav.say("Done") } }
}

/** Arin's files in Android's own file picker, and whether the phone has root. */
object Share {
    private val name get() = android.content.ComponentName(Prefs.app, ArinDocuments::class.java)
    fun on() = Prefs.app.packageManager.getComponentEnabledSetting(name) != android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    fun set(v: Boolean) = Prefs.app.packageManager.setComponentEnabledSetting(name, if (v) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED, android.content.pm.PackageManager.DONT_KILL_APP)
    fun rooted() = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/data/adb/magisk", "/data/adb/ksu").any { File(it).exists() }
}
