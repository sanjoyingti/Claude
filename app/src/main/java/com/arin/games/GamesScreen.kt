package com.arin.games

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.arin.builder.BuildEvent
import com.arin.builder.BuildRunner
import com.arin.builder.TimelineItem
import com.arin.chat.ChatViewModel
import com.arin.data.Message
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The Games tab (Tools): make a game on the phone. Talk it through with the tab's own model (Custom API, Claude, ChatGPT…
 * — picked at the top, like every tab), which uses the game-dev skills; then say "for Android" or "for Windows" and Arin
 * writes it, asks where to build it, builds it and gives you the APK or the Windows .exe.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun GamesScreen(vm: ChatViewModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val app = context.applicationContext
    LaunchedEffect(Unit) { GameStudio.load(app) }
    var input by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var showSkills by remember { mutableStateOf(false) }
    var showSteps by rememberSaveable { mutableStateOf(false) }
    var confirmNew by remember { mutableStateOf(false) }
    var play by remember { mutableStateOf<GamePlay?>(null) }
    var showAuto by remember { mutableStateOf(false) } // Auto Game Maker (owner's request, 2026-12-11)

    val msgs = GameStudio.messages
    val androidId = GameStudio.androidSession
    val session = androidId?.let { BuildRunner.sessions[it] }
    val androidRunning = session?.running == true
    val timelineSize = session?.timeline?.size ?: 0
    // When the Android build finishes a step (code written, APK built, stopped), it shows up here.
    LaunchedEffect(androidId, androidRunning, timelineSize) { GameStudio.syncAndroid(app) }

    val busyAny = GameStudio.busy || GameStudio.winRunning || androidRunning
    val actionIndex = msgs.indexOfLast { !it.fromUser && it.action.isNotBlank() }.takeIf { it >= 0 && it == msgs.lastIndex && !busyAny }

    val listState = rememberLazyListState()
    LaunchedEffect(msgs.size, GameStudio.live.length / 200, GameStudio.winSteps.size, androidRunning, timelineSize) {
        val n = listState.layoutInfo.totalItemsCount
        if (n > 0) listState.animateScrollToItem(n - 1)
    }

    fun send() {
        val t = input.trim()
        if (t.isEmpty()) return
        input = ""
        problem = null
        GameStudio.send(app, vm, t)
    }

    play?.let { p -> GamePlayDialog(p, onClose = { play = null }) }
    if (showAuto) AutoGameDialog(vm, onClose = { showAuto = false })
    if (showSkills) SkillsDialog(app, onClose = { showSkills = false })
    if (confirmNew) {
        AlertDialog(
            onDismissRequest = { confirmNew = false },
            title = { Text("Start a new game?") },
            text = { Text("This conversation is cleared. An Android game you built stays in the Build tab's Projects, and a Windows game stays on GitHub.") },
            confirmButton = { TextButton(onClick = { confirmNew = false; problem = GameStudio.newGame(app) }) { Text("New game") } },
            dismissButton = { TextButton(onClick = { confirmNew = false }) { Text("Cancel") } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Games")
                        com.arin.selffix.ModelSwitcher(vm) // this tab's own API and model (Custom API, Claude, ChatGPT…)
                        com.arin.claudecode.UsageBar(vm)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                actions = {
                    TextButton(onClick = { showAuto = true }) { Text("⚡ Auto") }
                    TextButton(onClick = { showSkills = true }) { Text("Skills") }
                    if (msgs.isNotEmpty()) TextButton(onClick = { confirmNew = true }, enabled = !busyAny) { Text("New") }
                    com.arin.selffix.AiHelperButton(vm) // the AI helper, like in every tab
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().imePadding().navigationBarsPadding()) {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = listState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                if (msgs.isEmpty()) item { Intro(onPick = { input = it }) }
                itemsIndexed(msgs, key = { _, m -> m.id }) { i, m ->
                    val msg = Message(id = m.id, fromUser = m.fromUser, text = m.text)
                    if (m.fromUser) com.arin.chat.UserMessage(msg, onEdit = null)
                    else Column {
                        com.arin.chat.ArinMessage(msg, showThinking = false, isLast = false, onRetry = {})
                        htmlIn(m.text)?.let { html ->
                            TextButton(onClick = { play = GamePlay.Html(html) }, modifier = Modifier.padding(start = 28.dp)) { Text("▶ Play it here") }
                        }
                        if (i == actionIndex) Actions(m.action, vm, app, onProblem = { problem = it }, onPlay = { play = it })
                    }
                }
                if (GameStudio.busy) item {
                    com.arin.chat.LiveReply(GameStudio.live, "", false, GameStudio.status ?: "Thinking")
                }
                if (androidRunning && session != null) item {
                    Column {
                        com.arin.chat.LiveReply("", "", false, com.arin.selffix.PlainSummary.of(session).lineSequence().firstOrNull()?.removePrefix("Now: ") ?: "Working on the Android game…")
                        Row(Modifier.padding(start = 28.dp)) {
                            TextButton(onClick = { showSteps = !showSteps }) { Text(if (showSteps) "Hide steps" else "Steps") }
                            TextButton(onClick = { GameStudio.stopAndroid(app) }) { Text("Stop") }
                            TextButton(onClick = { openBuildTab(app, vm) }) { Text("Open in Build tab") }
                        }
                        if (showSteps) {
                            val events = session.timeline.toList()
                            val start = events.indexOfLast { it is TimelineItem.User }.coerceAtLeast(0)
                            events.drop(start).filterIsInstance<TimelineItem.Event>().takeLast(60).forEach { e ->
                                val line = e.event.text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                                Text(
                                    (if (e.event.kind == BuildEvent.Kind.ERROR) "⚠️ " else "• ") + line.take(200),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 32.dp, top = 2.dp),
                                )
                            }
                        }
                    }
                }
                if (GameStudio.winRunning) item {
                    Column {
                        com.arin.chat.LiveReply("", "", false, GameStudio.status ?: "Working on the Windows game…")
                        Row(Modifier.padding(start = 28.dp)) {
                            TextButton(onClick = { showSteps = !showSteps }) { Text(if (showSteps) "Hide steps" else "Steps") }
                            TextButton(onClick = { GameStudio.stopWindows() }) { Text("Stop") }
                        }
                        if (showSteps) GameStudio.winSteps.takeLast(60).forEach { s ->
                            Text("• " + s.take(200), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 32.dp, top = 2.dp))
                        }
                    }
                }
                problem?.let { item { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) } }
            }

            // The message box. Build for Android / Windows count as saying it.
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (msgs.any { it.fromUser } && !busyAny) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { problem = null; GameStudio.buildFor(app, vm, "android") }) { Text("📱 Build for Android") }
                        OutlinedButton(onClick = { problem = null; GameStudio.buildFor(app, vm, "windows") }) { Text("💻 Build for Windows") }
                    }
                }
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = RoundedCornerShape(28.dp)) {
                    Row(Modifier.padding(6.dp), verticalAlignment = Alignment.Bottom) {
                        TextField(
                            value = input,
                            onValueChange = { input = it },
                            placeholder = { Text("Describe your game, or say “build it for Android” / “for Windows”") },
                            maxLines = 6,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        if (GameStudio.busy && input.isBlank()) {
                            FilledIconButton(onClick = { GameStudio.stopChat() }, shape = CircleShape) {
                                Box(Modifier.size(12.dp)) { Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(2.dp), modifier = Modifier.size(12.dp)) {} }
                            }
                        } else {
                            FilledIconButton(onClick = { send() }, enabled = input.isNotBlank() && !GameStudio.busy, shape = CircleShape) {
                                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

private val htmlBlock = Regex("(?s)```html\\s*\\n(.*?)```")

/** A playable one-file HTML game in a reply, if there is one. */
private fun htmlIn(text: String): String? = htmlBlock.find(text)?.groupValues?.get(1)?.takeIf { it.contains("<") && it.length > 40 }

private fun openBuildTab(app: Context, vm: ChatViewModel) {
    val id = GameStudio.androidSession ?: return
    if (BuildRunner.open(app, id)) vm.openBuild = true
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Intro(onPick: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Make a game on your phone", style = MaterialTheme.typography.titleLarge)
        Text(
            "Tell me about the game you want. We'll shape it together — I use the game-dev skills for that. " +
                "When you're ready, say “build it for Android” for an APK, or “build it for Windows” for a .exe. " +
                "I only build for the platform you name. I write the code, ask where to build it (GitHub or this phone), " +
                "fix the errors and give you the download.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "A 2D platformer with a cat that collects fish",
                "A space shooter with power-ups and a boss",
                "A match-3 puzzle game with 30 levels",
                "A 3D endless runner in a neon city",
            ).forEach { s -> AssistChip(onClick = { onPick(s) }, label = { Text(s) }) }
        }
    }
}

/** The buttons under the newest message: platform, where to build, try again, download, play. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(action: String, vm: ChatViewModel, app: Context, onProblem: (String?) -> Unit, onPlay: (GamePlay) -> Unit) {
    val uri = LocalUriHandler.current
    val clip = LocalClipboardManager.current
    Column(Modifier.padding(start = 32.dp, top = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when {
            action == "ask-target" -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { GameStudio.buildFor(app, vm, "android") }) { Text("📱 For Android") }
                Button(onClick = { GameStudio.buildFor(app, vm, "windows") }) { Text("💻 For Windows") }
            }
            action == "where-android" -> {
                com.arin.selffix.WhereToBuild(onPick = { w -> onProblem(GameStudio.buildAndroidAt(app, vm, w)) }, showChat = false, showBuildTab = false)
                TextButton(onClick = { openBuildTab(app, vm) }) { Text("See the code in the Build tab") }
            }
            action == "built-android" -> TextButton(onClick = { openBuildTab(app, vm) }) { Text("Open in the Build tab (install, files, details)") }
            action == "retry-android" -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onProblem(GameStudio.retryAndroid(app, vm)) }) { Text("Try again") }
                TextButton(onClick = { openBuildTab(app, vm) }) { Text("Open in the Build tab") }
            }
            action == "where-windows" -> {
                Text("Where should I build it?", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = { GameStudio.buildWindowsAt(app, vm, "github") }) { Text("On GitHub (tested)") }
                    if (com.arin.terminal.Linux.installed(app)) OutlinedButton(onClick = { GameStudio.buildWindowsAt(app, vm, "phone") }) { Text("On this phone") }
                    OutlinedButton(onClick = { GameStudio.buildWindowsAt(app, vm, "auto") }) { Text("Let Arin decide") }
                    OutlinedButton(onClick = { onPlay(GamePlay.Folder) }) { Text("▶ Try it here first") }
                }
            }
            action == "retry-windows" -> Button(onClick = { GameStudio.retryWindows(app, vm) }) { Text("Try again") }
            action.startsWith("built-windows:") -> {
                val url = action.removePrefix("built-windows:")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(onClick = { onProblem(GameStudio.downloadToPhone(app, url)) }) { Text("Download to this phone") }
                    OutlinedButton(onClick = { clip.setText(AnnotatedString(url)); onProblem("Link copied.") }) { Text("Copy link") }
                    OutlinedButton(onClick = { runCatching { uri.openUri(url) } }) { Text("Open link") }
                    OutlinedButton(onClick = { onPlay(GamePlay.Folder) }) { Text("▶ Play it here") }
                }
            }
            action == "built-windows-phone" -> OutlinedButton(onClick = { onPlay(GamePlay.Folder) }) { Text("▶ Play it here") }
        }
    }
}

private fun categoryLabel(cat: String) = when (cat) {
    "router" -> "Router"
    "web-engines" -> "Web engines (used to build in Arin)"
    "disciplines" -> "Game-making skills"
    "genres" -> "Genres"
    "workflows" -> "Workflows"
    "godot" -> "Godot (ideas only)"
    "unity" -> "Unity (ideas only)"
    "unreal" -> "Unreal Engine (ideas only)"
    "ebitengine" -> "Ebitengine (ideas only)"
    "other-engines" -> "Other engines (ideas only)"
    else -> cat
}

/** The game-dev skills on the phone: read any of them, or update them from GitHub. */
@Composable
private fun SkillsDialog(app: Context, onClose: () -> Unit) {
    var list by remember { mutableStateOf<List<GameSkills.Skill>>(emptyList()) }
    var source by remember { mutableStateOf("") }
    var open by remember { mutableStateOf<GameSkills.Skill?>(null) }
    var text by remember { mutableStateOf("") }
    LaunchedEffect(GameStudio.skillsBusy) {
        if (!GameStudio.skillsBusy) {
            val (l, s) = withContext(Dispatchers.IO) {
                runCatching { GameSkills.ensureInstalled(app) }
                GameSkills.catalog(app) to GameSkills.source(app)
            }
            list = l
            source = s
        }
    }
    val opened = open
    if (opened != null) {
        LaunchedEffect(opened) { text = ""; text = withContext(Dispatchers.IO) { GameSkills.read(app, opened) } }
        AlertDialog(
            onDismissRequest = { open = null },
            title = { Text(opened.id) },
            text = {
                Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                    if (text.isBlank()) Text("Loading…") else com.arin.design.MarkdownText(text)
                }
            },
            confirmButton = { TextButton(onClick = { open = null }) { Text("Back") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Game-dev skills") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "From github.com/gamedev-skills/awesome-gamedev-agent-skills (Apache 2.0), adapted so they work for making games " +
                        "on this phone, for Android and Windows. The model of this tab uses the ones that fit your game.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(source, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { GameStudio.updateSkills(app) }, enabled = !GameStudio.skillsBusy) {
                        Text(if (GameStudio.skillsBusy) "Updating…" else "Update from GitHub")
                    }
                    if (GameStudio.skillsStatus.isNotBlank()) Text(GameStudio.skillsStatus, style = MaterialTheme.typography.labelSmall)
                }
                list.groupBy { it.category }.forEach { (cat, skills) ->
                    Text(categoryLabel(cat), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
                    skills.forEach { s ->
                        Column(Modifier.fillMaxWidth().clickable { open = s }.padding(vertical = 4.dp)) {
                            Text(s.id, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                            if (s.description.isNotBlank()) Text(s.description.take(170), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}
