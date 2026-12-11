package com.arin.games

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebViewAssetLoader
import com.arin.builder.BuildRunner
import com.arin.chat.ChatViewModel
import com.arin.data.Message

private val EXAMPLES = listOf(
    "A battle royale like BGMI on a tropical island: 60 players, squads of 4, parachute drop, cars, airdrops, shrinking zone",
    "Zombie survival in a ruined city, 15 waves, a boss every 5 waves, upgrades between waves",
    "Team deathmatch shooter in a desert town, 5 vs 5, first team to 40 kills",
    "3D car racing on island roads with 8 rival cars, 3 laps, nitro boost",
    "A 2D match-3 puzzle with 60 levels and boosters",
)

/** Auto Game Maker: the owner types the game; Arin researches, designs, writes, builds, tests and hands over the APK. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AutoGameDialog(vm: ChatViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val uri = LocalUriHandler.current
    LaunchedEffect(Unit) { AutoGame.load(app) }
    var input by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var showSteps by rememberSaveable { mutableStateOf(true) }
    var preview by remember { mutableStateOf(false) }
    val st = AutoGame.state
    val session = st.sessionId?.let { BuildRunner.sessions[it] }
    val building = session?.running == true
    val timelineSize = session?.timeline?.size ?: 0
    LaunchedEffect(st.sessionId, building, timelineSize) { AutoGame.sync(app) }
    val busy = AutoGame.working || building

    if (preview) AutoGamePreview(onClose = { preview = false })

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                    Column(Modifier.weight(1f)) {
                        Text("Auto Game Maker", style = MaterialTheme.typography.titleMedium)
                        com.arin.selffix.ModelSwitcher(vm) // the Games tab's own API and model
                    }
                    if ((st.description.isNotBlank() || AutoGame.steps.isNotEmpty()) && !busy)
                        TextButton(onClick = { problem = AutoGame.clear(app) }) { Text("New") }
                }
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (st.description.isBlank()) {
                        Text("Describe the game. Arin researches it on the internet, designs it, writes it, builds the APK on " +
                            "GitHub, checks it (a bot match before the build, then the Android emulator) and gives you the APK — no more questions.",
                            style = MaterialTheme.typography.bodyMedium)
                        Text("3D games (battle royale, shooters, zombies, racing…) use Arin 3D: island maps with towns, drop plane " +
                            "and parachutes, shrinking zone, up to 100 fighters with bots, guns with scopes and recoil, armour, loot, " +
                            "cars, minimap, touch controls. 2D games use Arin's Android builder.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedTextField(
                            value = input,
                            onValueChange = { input = it },
                            label = { Text("Your game") },
                            placeholder = { Text("e.g. A battle royale like BGMI on a snowy island with squads and tanks") },
                            minLines = 3,
                            maxLines = 10,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EXAMPLES.forEach { e -> AssistChip(onClick = { input = e }, label = { Text(e.take(48) + if (e.length > 48) "…" else "") }) }
                        }
                        Button(
                            onClick = { problem = AutoGame.start(app, vm, input) },
                            enabled = input.isNotBlank() && !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("🎮 Make the game") }
                    } else {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium) {
                            Text(st.description, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                        if (st.name.isNotBlank()) {
                            Text(st.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            if (st.summary.isNotBlank()) Text(st.summary, style = MaterialTheme.typography.bodyMedium)
                            if (st.limits.isNotBlank()) Text("ℹ️ " + st.limits, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (busy) {
                            val now = when {
                                building -> com.arin.selffix.PlainSummary.of(session).lineSequence().firstOrNull()?.removePrefix("Now: ") ?: "Building on GitHub…"
                                AutoGame.live.isNotBlank() -> AutoGame.live.lineSequence().lastOrNull { it.isNotBlank() }?.take(160) ?: st.phase
                                else -> st.phase
                            }
                            com.arin.chat.LiveReply("", "", false, now)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { AutoGame.stop(app) }) { Text("Stop") }
                                TextButton(onClick = { showSteps = !showSteps }) { Text(if (showSteps) "Hide steps" else "Steps") }
                            }
                        }
                        if (st.preview && AutoGame.gameDir(app).resolve("index.html").exists()) {
                            OutlinedButton(onClick = { preview = true }) { Text("▶ Play it now on this phone (preview)") }
                        }
                        if (st.result.isNotBlank()) {
                            com.arin.chat.ArinMessage(Message(id = "autogame-result", fromUser = false, text = st.result), showThinking = false, isLast = false, onRetry = {})
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (st.apkUrl.isNotBlank()) Button(onClick = { runCatching { uri.openUri(st.apkUrl) } }) { Text("⬇ Download APK") }
                                if (st.sourceUrl.isNotBlank()) OutlinedButton(onClick = { runCatching { uri.openUri(st.sourceUrl) } }) { Text("Source code (zip)") }
                                if (st.repoUrl.isNotBlank()) TextButton(onClick = { runCatching { uri.openUri(st.repoUrl) } }) { Text("GitHub") }
                            }
                        }
                        if (showSteps) {
                            AutoGame.steps.forEach { s -> Text("• $s", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            if (building && session != null) {
                                val events = session.timeline.toList().filterIsInstance<com.arin.builder.TimelineItem.Event>().takeLast(40)
                                events.forEach { e ->
                                    val line = e.event.text.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
                                    Text((if (e.event.kind == com.arin.builder.BuildEvent.Kind.ERROR) "⚠️ " else "   · ") + line.take(200),
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                        if (st.design.isNotBlank()) {
                            var showDesign by rememberSaveable { mutableStateOf(false) }
                            TextButton(onClick = { showDesign = !showDesign }) { Text(if (showDesign) "Hide the game design" else "Show the game design") }
                            if (showDesign) com.arin.chat.ArinMessage(Message(id = "autogame-design", fromUser = false, text = st.design), showThinking = false, isLast = false, onRetry = {})
                        }
                    }
                    problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

/** Plays the written 3D game on the phone straight from its files, before the APK is built. */
@Composable
private fun AutoGamePreview(onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        setBackgroundColor(android.graphics.Color.BLACK)
                        val loader = runCatching {
                            WebViewAssetLoader.Builder()
                                .addPathHandler("/game/", WebViewAssetLoader.InternalStoragePathHandler(ctx, AutoGame.gameDir(ctx)))
                                .build()
                        }.getOrNull()
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                                loader?.shouldInterceptRequest(request.url)
                        }
                        loadUrl("https://appassets.androidplatform.net/game/index.html")
                    }
                },
                onRelease = { it.destroy() },
                modifier = Modifier.fillMaxSize(),
            )
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                Icon(Icons.Filled.Close, contentDescription = "Close the game", tint = Color.White)
            }
        }
    }
}
