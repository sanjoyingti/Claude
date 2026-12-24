package com.arin.player.ui

import android.Manifest
import android.app.Activity
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.ClosedCaptionDisabled
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.arin.player.data.Cue
import com.arin.player.data.Languages
import com.arin.player.data.Session
import com.arin.player.data.Settings
import com.arin.player.data.Srt
import com.arin.player.engine.LineBuilder
import com.arin.player.engine.SubtitleEngine
import com.arin.player.engine.SubtitleHub
import com.arin.player.engine.WorldModel
import com.arin.player.online.OnlineResolver
import com.arin.player.online.PlayRequest
import com.arin.player.online.PlaybackSource
import com.arin.player.online.StreamBooster
import com.arin.player.online.sourceFor
import com.arin.player.vr.VrScreen
import com.arin.player.vr.VrSetupDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.abs

@Composable
fun PlayerScreen(
    request: PlayRequest,
    settingsVersion: Int,
    settingsOpen: Boolean,
    onBack: () -> Unit,
    onSettings: () -> Unit,
    onFindInBrowser: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var source by remember { mutableStateOf<PlaybackSource?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val uri = request.uri
    val host = uri.host?.removePrefix("www.")?.removePrefix("m.") ?: "the website"
    LaunchedEffect(request) {
        source = try {
            sourceFor(ctx, request) { displayName(ctx, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = OnlineResolver.friendlyError(e)
            null
        }
    }
    val s = source
    if (s != null) {
        PlayerContent(request, s, settingsVersion, settingsOpen, onBack, onSettings)
        return
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        IconButton(onClick = onBack, modifier = Modifier.padding(8.dp)) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
        }
        Column(
            Modifier.align(Alignment.Center).padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val f = failure
            if (f == null) {
                CircularProgressIndicator(color = Accent)
                Text("Getting video from $host…", color = Color.White)
                Text("The first link can take a few seconds", color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
            } else {
                Text("Couldn't get the video from this link", color = Color.White, fontWeight = FontWeight.SemiBold)
                Text(f, color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp, textAlign = TextAlign.Center)
                Button(onClick = { onFindInBrowser(uri.toString()) }) { Text("Find the video on the page") }
                TextButton(onClick = onBack) { Text("Go back") }
            }
        }
    }
}

/** Every line that belongs on the screen now, not just the last one. */
private fun activeCues(cues: List<Cue>, pos: Long): List<Cue> =
    cues.filter { pos >= it.startMs && pos <= it.endMs }.takeLast(3)

@Composable
private fun PlayerContent(
    request: PlayRequest, source: PlaybackSource, settingsVersion: Int, settingsOpen: Boolean, onBack: () -> Unit, onSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val settings = remember(settingsVersion) { Settings(ctx) }
    val subtitleSize = remember(settingsVersion) { settings.subtitleSizeSp }
    val session = remember { Session(ctx) }
    val control = remember {
        // the same video as before the app was ended or recreated: go on at that moment, paused
        val resumeAt = if (session.open && session.request?.uri == request.uri) session.positionMs else 0
        session.start(request)
        PlayerControl(ctx, StreamBooster.boost(source), resumeAt)
    }
    val player = control.player
    var language by remember { mutableStateOf(Languages.byCode(settings.videoLanguage(source.cacheId))) }
    val engine = remember(language) {
        SubtitleHub.open(ctx, language, source.cacheId) { StreamBooster.boost(source, background = true) }
    }
    DisposableEffect(engine) { onDispose { SubtitleHub.leave(engine) } }

    var controls by remember { mutableStateOf(true) }
    var lastTouch by remember { mutableLongStateOf(0L) }
    var subsOn by remember { mutableStateOf(true) }
    var pickLanguage by remember { mutableStateOf(false) }
    var vrSetup by remember { mutableStateOf(false) }
    var vr by remember { mutableStateOf(false) }
    var vrUsed by remember { mutableStateOf(false) }
    var fixing by remember { mutableStateOf<LongRange?>(null) }
    var resumeAfterFix by remember { mutableStateOf(false) }
    var everPlayed by remember { mutableStateOf(false) }
    val cues by engine.cues.collectAsState()

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-subrip")) { uri ->
        if (uri != null) runCatching {
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(Srt.build(cues).toByteArray()) }
        }
    }
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        // the notification shows how far the subtitles are while the app is minimised
        if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun fix(range: LongRange) {
        resumeAfterFix = player.isPlaying
        player.pause()
        fixing = range
    }

    fun fixHere() {
        val now = control.posMs
        val c = activeCues(cues, now).lastOrNull()
        fix(if (c != null) c.startMs..c.endMs else maxOf(0, now - 3000)..now + 3000)
    }

    DisposableEffect(control) {
        control.onEnded = { controls = true }
        control.open()
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            control.release()
        }
    }
    LaunchedEffect(control) {
        while (true) {
            delay(500)
            control.checkSeek()
        }
    }
    LaunchedEffect(control, engine) {
        var saved = Long.MIN_VALUE / 2
        while (true) {
            control.tick()
            engine.onPosition(control.posMs)
            if (control.lenMs > 0 && !control.resuming && abs(control.posMs - saved) > 3000) {
                saved = control.posMs
                session.at(saved, control.lenMs)
            }
            delay(40)
        }
    }
    DisposableEffect(Unit) {
        val bars = (ctx as? Activity)?.window?.let { WindowCompat.getInsetsController(it, view) }
        bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        bars?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { bars?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val vrNow by rememberUpdatedState(vr)
    DisposableEffect(lifecycle, engine) {
        val observer = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) {
                if (control.lenMs > 0 && !control.resuming) session.at(control.posMs, control.lenMs)
                if (vrNow) player.pause() else control.leave()
                engine.watched = false
            } else if (e == Lifecycle.Event.ON_START) {
                engine.watched = true
                engine.resume()
                SubtitleHub.keepAlive(ctx)
                control.comeBack()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(settingsOpen) { if (settingsOpen) player.pause() }
    LaunchedEffect(control.playing) { if (control.playing) everPlayed = true }
    LaunchedEffect(everPlayed, control.lenMs, engine) {
        if (everPlayed && control.lenMs > 0) {
            if (!source.isLocal) delay(4000) // let the picture start first
            engine.start(control.lenMs)
        }
    }
    LaunchedEffect(controls, control.playing, lastTouch) {
        if (controls && control.playing) {
            delay(4000)
            controls = false
        }
    }
    LaunchedEffect(vr) { if (!vr && vrUsed) player.attachViews(control.layout, null, false, false) }

    val active = activeCues(cues, control.posMs)
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .clickable(remember { MutableInteractionSource() }, indication = null) {
                controls = !controls
                lastTouch = System.currentTimeMillis()
            },
    ) {
        AndroidView(factory = { control.layout }, modifier = Modifier.fillMaxSize())
        if (subsOn && active.isNotEmpty()) {
            Subtitles(active, control.posMs, subtitleSize, controls) { fix(it.startMs..it.endMs) }
        }
        control.error?.let { Text(it, Modifier.align(Alignment.Center).padding(24.dp), color = Color.White) }
        control.hint?.let { hint ->
            LaunchedEffect(hint) {
                delay(8000)
                control.hint = null
            }
            Text(
                hint,
                Modifier.align(Alignment.TopCenter).padding(start = 24.dp, top = 64.dp, end = 24.dp)
                    .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(8.dp)).padding(10.dp),
                color = Color.White, fontSize = 13.sp,
            )
        }
        if (!controls) ProgressChip(engine)
        AnimatedVisibility(controls, Modifier.fillMaxSize(), enter = fadeIn(), exit = fadeOut()) {
            Controls(
                control, engine, source.title, language.name, subsOn,
                onBack = onBack,
                onTouch = { lastTouch = System.currentTimeMillis() },
                onVr = { vrSetup = true },
                onToggleSubs = { subsOn = !subsOn },
                onFix = ::fixHere,
                onExport = { exporter.launch(source.title.substringBeforeLast('.') + ".srt") },
                onLanguage = { pickLanguage = true },
                onSettings = onSettings,
            )
        }
        if (vr) {
            VrScreen(
                player, source.title, control.posMs, control.lenMs, control.playing,
                active.joinToString("\n") { it.text }, subsOn,
                onToggleSubtitles = { subsOn = !subsOn },
                onSeek = {
                    control.seekTo(it)
                    engine.onPosition(it)
                },
                onExit = { vr = false },
            )
        }
    }

    fixing?.let { range ->
        FixSubtitlesDialog(engine, range, control.posMs, control.lenMs) {
            fixing = null
            if (resumeAfterFix) player.play()
        }
    }
    if (pickLanguage) {
        LanguagePickerDialog(
            language, WorldModel.isReady(ctx),
            onPick = {
                pickLanguage = false
                if (it.code != language.code) {
                    settings.setVideoLanguage(source.cacheId, it.code)
                    language = it
                }
            },
            onDismiss = { pickLanguage = false },
        )
    }
    if (vrSetup) {
        VrSetupDialog(
            source.title,
            onStart = {
                vrSetup = false
                player.detachViews()
                vrUsed = true
                vr = true
                if (!player.isPlaying) player.play()
            },
            onDismiss = { vrSetup = false },
        )
    }
    BackHandler(vr) { vr = false }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BoxScope.Subtitles(cues: List<Cue>, pos: Long, size: Float, raised: Boolean, onFix: (Cue) -> Unit) {
    Column(
        Modifier.align(Alignment.BottomCenter).padding(start = 24.dp, end = 24.dp, bottom = if (raised) 120.dp else 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        cues.forEach { cue ->
            Text(
                coloured(cue, pos),
                Modifier
                    .combinedClickable(remember { MutableInteractionSource() }, null, onLongClick = { onFix(cue) }, onClick = {})
                    .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                color = Color.White, fontSize = size.sp, textAlign = TextAlign.Center,
                style = TextStyle(shadow = Shadow(Color.Black, blurRadius = 6f)),
            )
        }
    }
}

/** The word being said is yellow, words still to come are dimmed. */
private fun coloured(cue: Cue, pos: Long): AnnotatedString = buildAnnotatedString {
    if (cue.words.isEmpty()) {
        append(cue.text)
        return@buildAnnotatedString
    }
    val space = if (LineBuilder.isNoSpace(cue.lang)) "" else " "
    cue.words.forEachIndexed { i, w ->
        if (i > 0) append(space)
        val c = when {
            pos >= w.startMs && pos < w.endMs + 120 -> Color(0xFFFFE066)
            pos >= w.startMs -> Color.White
            else -> Color.White.copy(alpha = 0.55f)
        }
        withStyle(SpanStyle(color = c)) { append(w.text) }
    }
}

@Composable
private fun BoxScope.ProgressChip(engine: SubtitleEngine) {
    val progress by engine.progress.collectAsState()
    val coverage by engine.coverage.collectAsState()
    val remaking by engine.remaking.collectAsState()
    if (coverage.isEmpty() || (progress >= 1f && remaking.isEmpty())) return
    Row(
        Modifier.align(Alignment.TopEnd).padding(12.dp)
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (remaking.isNotEmpty()) {
            CircularProgressIndicator(Modifier.size(14.dp), color = Accent, strokeWidth = 2.dp)
            Spacer(Modifier.width(6.dp))
            Text("Making ${fmt(remaking[0].first)}–${fmt(remaking[0].last)} again", color = Color.White, fontSize = 12.sp)
        } else {
            CircularProgressIndicator(
                progress = { progress }, modifier = Modifier.size(14.dp), color = Accent, strokeWidth = 2.dp,
                trackColor = Color.White.copy(alpha = 0.2f),
            )
            Spacer(Modifier.width(6.dp))
            Text("Subtitles ${(progress * 100).toInt()}%", color = Color.White, fontSize = 12.sp)
        }
    }
}

@Composable
private fun Controls(
    control: PlayerControl, engine: SubtitleEngine, title: String, language: String, subsOn: Boolean,
    onBack: () -> Unit, onTouch: () -> Unit, onVr: () -> Unit, onToggleSubs: () -> Unit, onFix: () -> Unit,
    onExport: () -> Unit, onLanguage: () -> Unit, onSettings: () -> Unit,
) {
    val status by engine.status.collectAsState()
    val languages by engine.languages.collectAsState()
    val progress by engine.progress.collectAsState()
    val coverage by engine.coverage.collectAsState()
    val eta by engine.eta.collectAsState()
    val undo by engine.undoLabel.collectAsState()
    var menu by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf<Float?>(null) }

    fun seek(ms: Long) {
        control.seekTo(ms)
        engine.onPosition(ms)
        onTouch()
    }

    Box(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.5f)).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
            Text(title, Modifier.weight(1f), color = Color.White, overflow = TextOverflow.Ellipsis, maxLines = 1)
            IconButton(onClick = {
                control.setMute(!control.muted)
                onTouch()
            }) {
                Icon(
                    if (control.muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                    if (control.muted) "Sound on" else "Mute", tint = Color.White,
                )
            }
            IconButton(onClick = onFix) { Icon(Icons.Filled.EditNote, "Fix subtitles", tint = Color.White) }
            IconButton(onClick = onVr) { Icon(Icons.Filled.ViewInAr, "VR mode", tint = Color.White) }
            IconButton(onClick = onToggleSubs) {
                Icon(if (subsOn) Icons.Filled.ClosedCaption else Icons.Filled.ClosedCaptionDisabled, "Subtitles", tint = Color.White)
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More", tint = Color.White) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    @Composable
                    fun item(text: String, enabled: Boolean = true, action: () -> Unit) = DropdownMenuItem(
                        text = { Text(text) },
                        onClick = {
                            menu = false
                            action()
                        },
                        enabled = enabled,
                    )
                    item("Export subtitles (.srt)", action = onExport)
                    item("Spoken language: $language", action = onLanguage)
                    item("Fix subtitles", action = onFix)
                    item("Undo subtitle change", enabled = undo != null, action = engine::undo)
                    item("VR mode", action = onVr)
                    item("Settings", action = onSettings)
                }
            }
        }
        Row(
            Modifier.align(Alignment.Center),
            horizontalArrangement = Arrangement.spacedBy(32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { seek(control.posMs - 10_000) }) {
                Icon(Icons.Filled.Replay10, "Back 10s", Modifier.size(36.dp), tint = Color.White)
            }
            IconButton(
                onClick = {
                    control.togglePlay()
                    onTouch()
                },
                modifier = Modifier.size(72.dp).background(Color.Black.copy(alpha = 0.4f), RoundedCornerShape(36.dp)),
            ) {
                Icon(
                    if (control.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play/Pause",
                    Modifier.size(48.dp), tint = Color.White,
                )
            }
            IconButton(onClick = { seek(control.posMs + 10_000) }) {
                Icon(Icons.Filled.Forward10, "Forward 10s", Modifier.size(36.dp), tint = Color.White)
            }
        }
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val percent = (progress * 100).toInt()
                Text(
                    if (coverage.isEmpty() || percent < 100) "Subtitles: $percent% of video" + if (eta.isNotBlank()) " · $eta" else ""
                    else SubtitleEngine.READY,
                    Modifier.weight(1f), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    overflow = TextOverflow.Ellipsis, maxLines = 1,
                )
                if (languages.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Text(languages.joinToString(" · ") + " → EN", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            CoverageBar(coverage, if (control.lenMs > 0) (control.posMs.toFloat() / control.lenMs).coerceIn(0f, 1f) else 0f)
            Text(
                status, Modifier.padding(top = 4.dp), color = Color.White.copy(alpha = 0.6f), fontSize = 11.sp,
                overflow = TextOverflow.Ellipsis, maxLines = 1,
            )
            val max = control.lenMs.coerceAtLeast(1).toFloat()
            Slider(
                value = (dragging ?: control.posMs.toFloat()).coerceIn(0f, max),
                onValueChange = {
                    dragging = it
                    onTouch()
                },
                valueRange = 0f..max,
                onValueChangeFinished = {
                    dragging?.let { seek(it.toLong()) }
                    dragging = null
                },
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
            )
            Row {
                Text(fmt(dragging?.toLong() ?: control.posMs), Modifier.weight(1f), color = Color.White, fontSize = 12.sp)
                Text(fmt(control.lenMs), color = Color.White, fontSize = 12.sp)
            }
        }
    }
}

/** Which parts of the video already have subtitles, with a mark where you are. */
@Composable
private fun CoverageBar(done: BooleanArray, position: Float) {
    Canvas(Modifier.fillMaxWidth().padding(top = 6.dp).height(8.dp)) {
        drawRoundRect(Color.White.copy(alpha = 0.15f), cornerRadius = CornerRadius(4f, 4f))
        if (done.isNotEmpty()) {
            val w = size.width / done.size
            var i = 0
            while (i < done.size) {
                if (!done[i]) {
                    i++
                    continue
                }
                var j = i
                while (j + 1 < done.size && done[j + 1]) j++
                drawRect(Accent, Offset(i * w, 0f), Size((j - i + 1) * w, size.height))
                i = j + 1
            }
        }
        drawRect(Color.White, Offset(size.width * position - 2, -4f), Size(4f, size.height + 8))
    }
}
