package com.arin.voice

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.arin.chat.ChatViewModel
import com.arin.design.ArinColors
import kotlin.math.PI
import kotlin.math.sin

/**
 * Full-screen ChatGPT-style voice conversation. Listens silently with continuous VAD (zero chimes),
 * runs on-device Edge AI safety/offline processing, routes to your active Custom API, and answers
 * in an expressive female voice with instant barge-in interruption.
 */
@Composable
fun VoiceMode(vm: ChatViewModel, onClose: () -> Unit) {
    val context = LocalContext.current
    var spokenUpTo by remember { mutableIntStateOf(0) }
    var lastLiveText by remember { mutableStateOf("") }
    var lastHeard by remember { mutableStateOf("") }
    // Set when the person interrupts: the cut-off reply is saved but not read out.
    var skipNext by remember { mutableStateOf(false) }
    // Live camera (owner's request, 2026-12-09): while on, each question goes with a photo of what the camera sees.
    val cam = remember { VoiceCamera() }
    var camOn by remember { mutableStateOf(false) }
    val camScope = androidx.compose.runtime.rememberCoroutineScope()
    val voice = remember {
        VoiceController(
            context,
            onHeard = { heard ->
                lastHeard = heard
                if (camOn && cam.capture != null) camScope.launch {
                    cam.shoot(context)?.let { f -> vm.attachNow(android.net.Uri.fromFile(f)) }
                    vm.send(heard)
                } else vm.send(heard)
            },
            onInterrupt = { if (vm.streaming) { skipNext = true; vm.stop() } },
            onRateChanged = { newRate -> vm.settings.voiceRate = newRate },
        )
    }

    val brainLabel = remember {
        val ep = com.arin.llm.CustomApi.current()
        if (vm.provider == com.arin.llm.Provider.Custom && ep.baseUrl.isNotBlank()) {
            com.arin.llm.CustomApi.label(ep.baseUrl)
        } else {
            vm.provider.label
        }
    }
    val voiceBadge = remember {
        "$brainLabel · ${vm.model}"
    }

    // "Hey Arin, set an alarm for six": the part after the wake word is answered at once, nothing to repeat.
    LaunchedEffect(Unit) {
        val cmd = com.arin.app.Launch.wakeCommand
        if (cmd.isNotBlank()) {
            com.arin.app.Launch.wakeCommand = ""
            kotlinx.coroutines.delay(700)
            voice.injectHeard(cmd)
        }
    }
    DisposableEffect(Unit) {
        voice.onIdleClose = { onClose() }
        // One fixed setup, no voice settings (owner's request, 2026-12-08): answers from the main model's Custom API,
        // the phone's speech recognition for listening, and Arin's natural female voice (KokoroVoice) for speaking.
        voice.rate = vm.settings.voiceRate
        voice.naturalVoice = true
        voice.voiceName = NeuralVoice.DEFAULT_FEMALE_VOICE
        voice.voiceEngine = "custom"
        voice.voiceOpenAi = false
        voice.voiceKey = ""
        voice.customTtsUrl = ""
        voice.customTtsKey = ""
        voice.customTtsModel = ""
        voice.smartFillers = true
        voice.expressiveProsody = true
        voice.silentMode = false
        voice.edgeAiEnabled = vm.settings.voiceEdgeAi
        val ep = com.arin.llm.CustomApi.current()
        if (ep.baseUrl.isNotBlank() && !com.arin.llm.LocalModel.isLocal(ep.baseUrl)) {
            voice.customBaseUrl = ep.baseUrl
            voice.customApiKey = vm.settings.key(com.arin.llm.Provider.Custom)
        }
        voice.bargeIn = true
        vm.voiceMode = true
        voice.start()
        onDispose {
            vm.voiceMode = false
            voice.close()
            vm.stop()
        }
    }
    // Speak the reply sentence-by-sentence / clause-by-clause as it streams in.
    LaunchedEffect(Unit) {
        snapshotFlow { vm.streaming to vm.liveText }.collect { (streaming, text) ->
            if (streaming && text.isEmpty() && spokenUpTo != 0) { spokenUpTo = 0; lastLiveText = "" }
            if (streaming) {
                if (text.isEmpty()) voice.replyStarted(lastHeard)
                lastLiveText = text
                val (sentences, next) = VoiceController.nextSentences(text, spokenUpTo, final = false)
                sentences.forEach { voice.say(it) }
                spokenUpTo = next
            }
        }
    }
    LaunchedEffect(Unit) {
        var seen = vm.lastFinished
        snapshotFlow { vm.lastFinished }.collect { msg ->
            if (msg == null || msg === seen) return@collect
            seen = msg
            if (skipNext) {
                skipNext = false
                spokenUpTo = 0
                lastLiveText = ""
                return@collect
            }
            if (msg.failed) voice.say(msg.text) else {
                val full = lastLiveText.ifBlank { msg.text }
                val (rest, _) = VoiceController.nextSentences(full, spokenUpTo.coerceAtMost(full.length), final = true)
                rest.forEach { voice.say(it) }
            }
            spokenUpTo = 0
            lastLiveText = ""
            voice.replyFinished()
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(color = ArinColors.Night, contentColor = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.fillMaxWidth()) {
                    Box(Modifier.align(Alignment.CenterStart)) { com.arin.selffix.AiHelperButtonHere() } // ARIN-PROTECTED: ai-helper in every tab
                    Text(
                        voiceBadge,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF9AA8B8),
                        maxLines = 1,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0x1FFFFFFF))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    androidx.compose.foundation.layout.Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.TextButton(onClick = {
                            val ok = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) ==
                                android.content.pm.PackageManager.PERMISSION_GRANTED
                            if (ok) camOn = !camOn else com.arin.app.Launch.askPermissions?.invoke(arrayOf(android.Manifest.permission.CAMERA))
                        }) { Text(if (camOn) "📷 On" else "📷", color = Color.White) }
                        IconButton(onClick = onClose) {
                            Icon(Icons.Filled.Close, contentDescription = "End voice mode", tint = Color.White)
                        }
                    }
                }
                if (camOn) {
                    Spacer(Modifier.height(12.dp))
                    VoiceCameraView(cam, Modifier.clickable { cam.back = !cam.back })
                    Text("Ask about what the camera sees · tap to flip", style = MaterialTheme.typography.labelSmall, color = Color(0xFF9AA8B8))
                }
                Spacer(Modifier.weight(1f))
                Rings(
                    state = voice.state,
                    level = voice.level,
                    modifier = Modifier.size(260.dp).clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { voice.tap() },
                )
                Spacer(Modifier.height(36.dp))
                Text(
                    when (voice.state) {
                        VoiceState.Starting -> "Getting ready…"
                        VoiceState.Listening -> "Listening"
                        VoiceState.Thinking -> if (vm.status != null) "Searching…" else "Thinking…"
                        VoiceState.Speaking -> when {
                            voice.isFillerSpeaking -> "Thinking aloud…"
                            vm.settings.voiceBargeIn -> "Speak or tap to interrupt"
                            else -> "Tap to interrupt"
                        }
                        VoiceState.Paused -> "Tap to talk"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                )
                if (voice.state == VoiceState.Speaking && !voice.isFillerSpeaking && vm.settings.voiceExpressive) {
                    Spacer(Modifier.height(4.dp))
                    val sub = if (voice.edgeHandledLast) "${voice.currentMood.label} · On-device Edge AI" else voice.currentMood.label
                    Text(
                        sub,
                        style = MaterialTheme.typography.labelSmall,
                        color = ArinColors.Teal.copy(alpha = 0.85f),
                    )
                }
                Spacer(Modifier.height(12.dp))
                val caption = voice.error ?: ExpressiveSpeech.stripVoiceTags(voice.partial).ifBlank { KokoroVoice.status }
                Text(
                    caption,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (voice.error != null) MaterialTheme.colorScheme.error else Color(0xFFB7C2CF),
                    textAlign = TextAlign.Center,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    if (vm.settings.voiceNatural) "Silent full-duplex female voice powered by your Custom API, adaptive prosody, and local Edge AI."
                    else "Uses expressive offline female speech synthesis with local Edge AI. Replies are saved in this chat.",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF6E7887),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Arin's voice visual: three soft rings that breathe while thinking and swell with sound. */
@Composable
private fun Rings(state: VoiceState, level: Float, modifier: Modifier) {
    val t = rememberInfiniteTransition(label = "rings")
    val phase by t.animateFloat(0f, 1f, infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart), label = "phase")
    val loud by animateFloatAsState(if (state == VoiceState.Listening) level else 0f, tween(120), label = "loud")
    Canvas(modifier) {
        val c = Offset(size.width / 2, size.height / 2)
        val base = size.minDimension * 0.22f
        for (i in 0 until 3) {
            val wave = sin((phase + i / 3f) * 2 * PI).toFloat()
            val swing = when (state) {
                VoiceState.Speaking -> 0.10f + 0.06f * wave
                VoiceState.Thinking -> 0.05f * wave
                VoiceState.Listening -> 0.03f * wave + loud * 0.25f
                else -> 0.02f * wave
            }
            val r = base * (1f + i * 0.45f) * (1f + swing)
            drawCircle(
                brush = Brush.sweepGradient(listOf(ArinColors.Teal, ArinColors.Violet, ArinColors.Teal), center = c),
                radius = r,
                center = c,
                alpha = 0.9f - i * 0.25f,
                style = Stroke(width = (10f - i * 2.5f).dp.toPx()),
            )
        }
        drawCircle(
            brush = Brush.radialGradient(listOf(ArinColors.Teal.copy(alpha = 0.55f), ArinColors.Night), center = c, radius = base),
            radius = base * (0.85f + loud * 0.3f),
            center = c,
        )
    }
}

@Suppress("unused")
private val spacing = Arrangement.Center
