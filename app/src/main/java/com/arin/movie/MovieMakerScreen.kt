package com.arin.movie

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.arin.chat.ChatViewModel

/**
 * Movie Maker: one box in, a film out. Your own model plans the film (characters, shots, dialogue);
 * free tools render it in Arin's Linux; optional real motion uses your own free Hugging Face GPU quota.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MovieMakerScreen(vm: ChatViewModel, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.refreshMovie() }
    val colors = MaterialTheme.colorScheme
    // Explicit colours so the box is readable in both light and dark themes.
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = colors.onSurface,
        unfocusedTextColor = colors.onSurface,
        focusedPlaceholderColor = colors.onSurfaceVariant,
        unfocusedPlaceholderColor = colors.onSurfaceVariant,
        cursorColor = colors.primary,
        focusedBorderColor = colors.primary,
        unfocusedBorderColor = colors.outline,
        focusedContainerColor = colors.surface,
        unfocusedContainerColor = colors.surface,
    )

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = colors.onBackground) }
            Column {
                Text("Movie Maker", style = MaterialTheme.typography.titleLarge, color = colors.onBackground)
                // Which model is directing — the one picked in chat, shown like the chat header.
                Text("Director: ${vm.movieDirectorLabel}", style = MaterialTheme.typography.labelMedium, color = colors.primary)
                com.arin.selffix.ModelSwitcher(vm) // switch the director's API or model (only when you tap)
            }
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            com.arin.selffix.AiHelperButton(vm) // ARIN-PROTECTED: ai-helper in every tab
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Describe a film or paste a script. Your model writes the characters, shots and dialogue; " +
                    "Arin makes a photoreal picture and voice for every shot, adds real motion when free GPU is " +
                    "available, checks each shot, and cuts it all into one video with subtitles.",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
            )

            val script = vm.movieScript
            OutlinedTextField(
                value = script,
                onValueChange = { vm.movieScript = it },
                placeholder = { Text("e.g. A short film about a lighthouse keeper who befriends a storm…") },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 320.dp),
            )
            com.arin.selffix.ActivityBar("movie") // what Arin is doing (helper help marked 🟣)
            Row(verticalAlignment = Alignment.CenterVertically) {
                com.arin.selffix.AttachButton(onUris = { vm.movieAttach(it) }, onProblem = { vm.notice = it })
                Text("Attach a script, photos, videos or any file", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            if (vm.movieRefImages.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    vm.movieRefImages.forEach { path ->
                        val label = java.io.File(path).name.substringAfter('_', java.io.File(path).name)
                        OutlinedButton(onClick = { vm.removeMovieRefImage(path) }) {
                            Text("🖼 $label ×", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            Button(onClick = { vm.makeMovie(script) }, enabled = !vm.movieBusy && script.isNotBlank()) {
                Text(if (vm.movieBusy) "Working…" else "Make movie")
            }

            // ---- the saved film: resume / add motion / stop ----
            if (vm.movieHasProject) {
                Surface(color = colors.surfaceVariant, contentColor = colors.onSurface, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text("🎬 ${vm.movieTitle.ifBlank { "Current film" }}", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Saved on your phone. Finished shots are kept, so you can close Arin and continue later.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        // Delete the saved film, after a confirmation (owner's request, 2026-12-13).
                        var askDelete by rememberSaveable { mutableStateOf(false) }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (vm.movieBusy) {
                                OutlinedButton(onClick = { vm.stopMovie() }) { Text("Stop") }
                            } else {
                                OutlinedButton(onClick = { vm.resumeMovie() }) { Text("Resume") }
                                OutlinedButton(onClick = { vm.addMotionToMovie() }) { Text("Add motion") }
                            }
                            OutlinedButton(onClick = { askDelete = true }) { Text("Delete project") }
                        }
                        if (askDelete) androidx.compose.material3.AlertDialog(
                            onDismissRequest = { askDelete = false },
                            title = { Text("Delete this project?") },
                            text = { Text("\"${vm.movieTitle.ifBlank { "Current film" }}\" — its plan, pictures, voices, clips and movie are deleted from Arin. " +
                                "Movies you already saved to your phone stay. This can't be undone.") },
                            confirmButton = { TextButton(onClick = { askDelete = false; vm.deleteMovieProject() }) { Text("Delete") } },
                            dismissButton = { TextButton(onClick = { askDelete = false }) { Text("Cancel") } },
                        )
                    }
                }
            }

            vm.movieError?.let { err ->
                Surface(color = colors.errorContainer, contentColor = colors.onErrorContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                    Text(err, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }

            if (vm.movieBusy || vm.movieProgress.isNotEmpty() || vm.movieLog.isNotEmpty()) {
                Surface(color = colors.surfaceVariant, contentColor = colors.onSurface, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        // Live time (owner's request, 2026-12-13): ticking while it's made; how long it took when done.
                        var now by rememberSaveable { mutableStateOf(System.currentTimeMillis()) }
                        androidx.compose.runtime.LaunchedEffect(vm.movieBusy) {
                            while (vm.movieBusy) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1000) }
                        }
                        fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d h %02d min %02d s".format(s / 3600, s % 3600 / 60, s % 60) else "%d min %02d s".format(s / 60, s % 60) }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Progress", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            vm.movieFraction?.takeIf { vm.movieBusy }?.let {
                                Text("${(it * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                            }
                        }
                        if (vm.movieBusy && vm.movieStartedAt > 0L)
                            Text("⏱ ${clock(now - vm.movieStartedAt)} so far", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                        else if (!vm.movieBusy && vm.movieTookMs > 0L && vm.movieReady)
                            Text("⏱ Made in ${clock(vm.movieTookMs)}", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                        if (vm.movieBusy) {
                            Spacer(Modifier.height(6.dp))
                            Text(vm.movieStep, style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(8.dp))
                            val f = vm.movieFraction
                            if (f != null) {
                                LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth().height(6.dp))
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(6.dp))
                            }
                            if (vm.movieActivity.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Text(vm.movieActivity, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        vm.movieLog.takeLast(4).forEach {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        if (vm.movieProgress.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Text(vm.movieProgress, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                        if (vm.movieBusy) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Keeps going if you leave Arin or turn the screen off — progress is in your notifications.",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Everything made so far, playable while the film goes on (owner's request, 2026-12-07).
            if (vm.movieHasProject) ShotsSoFar(vm.movieShots)

            if (vm.movieBusy || vm.movieHasProject || vm.movieChat.isNotEmpty()) {
                DirectorChat(vm, fieldColors)
            }

            if (vm.movieReady) {
                Surface(color = colors.primaryContainer, contentColor = colors.onPrimaryContainer, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(
                            if (vm.moviePartial) "Your movie is ready — some shots are missing" else "Your movie is ready 🎬",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        vm.movieSummary?.let { s ->
                            Text(
                                "${s.shots - s.missing} shots · ${s.seconds.toInt()} s · ${s.motion} with real motion" +
                                    (if (s.missing > 0) " · ${s.missing} missing (tap Resume to retry)" else ""),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Row {
                            Button(onClick = { vm.playMovie() }) { Text("Play") }
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(onClick = { vm.shareMovie() }) { Text("Share / Save") }
                        }
                    }
                }
            }

            MotionSettings(vm, fieldColors)

            Text(
                "Real motion is optional and uses your own free Hugging Face GPU time (only a few clips a day). " +
                    "When it runs out, shots get a camera move over the picture instead, and Add motion upgrades them " +
                    "later. Faces stay similar but not identical between shots — no free tool can guarantee that yet. " +
                    "Nothing paid is ever used.",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun MotionSettings(vm: ChatViewModel, fieldColors: androidx.compose.material3.TextFieldColors) {
    val colors = MaterialTheme.colorScheme
    val uri = LocalUriHandler.current
    var open by rememberSaveable { mutableStateOf(false) }
    Surface(color = colors.surfaceVariant, contentColor = colors.onSurface, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Real motion & subtitles", style = MaterialTheme.typography.titleSmall)
                    Text(
                        // The models switched on (owner's request, 2026-12-13): only these are used.
                        vm.movieModelSteps.flatMap { it.second }.filter { vm.movieUses(it.id) }
                            .joinToString { "${it.name} (${it.where})" }.ifBlank { "No model switched on" },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null)
            }
            // One tab opens or collapses every setting, models included (owner's request, 2026-12-13).
            if (open) {
            // The film's shape (owner's request, 2026-12-06): vertical for phone videos, or wide.
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Video shape", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                androidx.compose.material3.FilterChip(selected = vm.movieFormat == "9:16", onClick = { vm.updateMovieFormat("9:16") },
                    label = { Text("Vertical 9:16") })
                androidx.compose.foundation.layout.Spacer(Modifier.padding(4.dp))
                androidx.compose.material3.FilterChip(selected = vm.movieFormat == "16:9", onClick = { vm.updateMovieFormat("16:9") },
                    label = { Text("Wide 16:9") })
            }
            // Every model with its own switch and name tag (owner's request, 2026-12-13): only those switched on are used.
            MovieModelSwitches(vm, fieldColors)
            if (vm.movieModelOn["kaggle_ltx23"] == true || vm.movieModelOn["kaggle_ltx23_lora"] == true || vm.movieModelOn["kaggle_ltx23_hdr"] == true || vm.movieModelOn["kaggle_ltx23_sfb"] == true || vm.movieModelOn["kaggle_ltx23_helper"] == true || vm.movieModelOn["kaggle_ltx23_motion"] == true) {
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text("LTX Rora (LTX-2.3 LoRA)", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Assists LTX-2.3 (Video+Audio) only. Defaults to Lightricks' distilled LoRA (rank 384, v1.1); paste any Hugging Face LoRA link or set strength to 0 to disable.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = vm.movieLtxLora,
                        onValueChange = { vm.updateMovieLtxLora(it) },
                        label = { Text("LTX Rora link (Hugging Face)") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    OutlinedTextField(
                        value = vm.movieLtxLoraWeight,
                        onValueChange = { vm.updateMovieLtxLoraWeight(it) },
                        label = { Text("LTX Rora strength (0 – 2; 0.8 recommended)") },
                        singleLine = true,
                        colors = fieldColors,
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    )
                    TextButton(onClick = { vm.resetMovieLtxLora() }) { Text("Reset to Lightricks' distilled LoRA") }
                    if (vm.movieModelOn["kaggle_ltx23_hdr"] == true) {
                        Text(
                            "IC-LoRA HDR (Lightricks/LTX-2.3-22b-IC-LoRA-HDR) is gated on Hugging Face — accept its license on Hugging Face and keep a Hugging Face token saved below so Modal/Kaggle can download it.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
            OutlinedTextField(
                value = vm.movieWan21SexLoraUrl,
                onValueChange = { vm.saveWan21SexLoraUrl(it) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Wan 2.1 (T2V-1.3B) Sex helper LoRA URL") },
                supportingText = { Text("For Wan 2.1 (T2V-1.3B) only (not Wan 2.2 A14B). Direct Hugging Face URL is prefilled; the cloud GPU downloads it automatically when enabled.") },
                singleLine = true,
                colors = fieldColors,
            )
            OfflineVideoDownload(vm)
            if (vm.moviePictures == "perchance")
                TextButton(onClick = { com.arin.movie.Perchance.watch(true) }) { Text("Show Perchance page") }
            if (vm.movieKaggle) KaggleAccounts(vm, fieldColors)
            if (vm.movieKaggle || vm.movieServiceModal) ModalAccount(vm, fieldColors)
            if (!vm.movieServiceCustom && (vm.movieKaggle || vm.movieCustomServiceUrl.isNotBlank())) CustomServiceAccount(vm, fieldColors)
            // Hugging Face tokens stay reachable even when Hugging Face is off (owner's request, 2026-12-07):
            // they also check the Perchance pictures for distorted bodies. Folded under their own tab until tapped.
            var hfOpen by rememberSaveable { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().clickable { hfOpen = !hfOpen }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Hugging Face tokens (${(listOf(vm.movieHfToken) + vm.movieExtraTokens).count { it.isNotBlank() }})",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Icon(if (hfOpen) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null)
            }
            if (hfOpen) {
            SavedKeys(
                title = "Hugging Face tokens",
                keys = (listOf(vm.movieHfToken) + vm.movieExtraTokens).filter { it.isNotBlank() },
                onRemove = { vm.removeAnyMovieToken(it) },
                onAdd = { vm.saveNewMovieToken(it) },
                fieldColors = fieldColors,
                status = { vm.connection["hf:$it"] },
            )
            Text(
                (if (vm.movieUseHf) "When a token's free time is used up (or it expired), the next one is used. When all are used up, " +
                    "characters still talk — offline on the phone (slower), with offline voices. "
                else "Hugging Face is off for motion and speaking. ") +
                    "The tokens also check every Perchance picture for distorted bodies.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            TextButton(onClick = { uri.openUri("https://huggingface.co/settings/tokens") }) { Text("Get a free token (Read access is enough)") }
            }
            // Are Hugging Face and Kaggle connected? (owner's request) — checked on tap, shown under each key.
            TextButton(onClick = { vm.checkConnections(clearRests = true) }) { Text("Check connections") }
                OutlinedTextField(
                    value = vm.movieSpace,
                    onValueChange = { vm.updateMovieSpace(it) },
                    label = { Text("Video Space") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Image-to-video Space (Wan 2.2). Change it if this one goes offline.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = vm.movieTalkSpace,
                    onValueChange = { vm.updateMovieTalkSpace(it) },
                    label = { Text("Talking Space") },
                    singleLine = true,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "A Hugging Face Space that makes a picture speak from a voice (SadTalker, Hallo, EchoMimic…), using the " +
                        "tokens above. Without a token, or when all are used up, the phone does it offline.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Burn subtitles into the video", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = vm.movieSubtitles, onCheckedChange = { vm.updateMovieSubtitles(it) })
                }
            }
        }
    }
}

/**
 * One switch per model, grouped by what it makes, each with its name tag: what it makes (Picture, Voice, Video,
 * Lip-sync, Check) and where it runs (owner's request, 2026-12-13). Any one, all, or any mix; a model switched off is
 * never used.
 */
@Composable
private fun MovieModelSwitches(vm: ChatViewModel, fieldColors: androidx.compose.material3.TextFieldColors) {
    val colors = MaterialTheme.colorScheme
    // Kaggle and Hugging Face on or off as a whole (owner's request, 2026-12-13): off = none of its models is used.
    listOf("Kaggle" to vm.movieServiceKaggle, "Modal" to vm.movieServiceModal, "Hugging Face" to vm.movieServiceHf, "Custom service" to vm.movieServiceCustom).forEach { (service, on) ->
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(service, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Switch(checked = on, onCheckedChange = { vm.setMovieService(service, it) })
        }
        if (service == "Custom service" && on) {
            CustomServiceAccount(vm, fieldColors, startOpen = true)
        }
    }
    vm.movieModelSteps.forEach { (step, models) ->
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(step, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = { vm.setMovieStep(step, true) }) { Text("All on") }
            TextButton(onClick = { vm.setMovieStep(step, false) }) { Text("All off") }
        }
        models.forEach { m ->
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(m.name, style = MaterialTheme.typography.bodyMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ModelTag(m.job, colors.primaryContainer, colors.onPrimaryContainer)
                        androidx.compose.foundation.layout.Spacer(Modifier.padding(2.dp))
                        ModelTag(m.where, colors.secondaryContainer, colors.onSecondaryContainer)
                    }
                    if (m.note.isNotBlank()) Text(m.note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                Switch(checked = vm.movieModelOn[m.id] == true, onCheckedChange = { vm.setMovieModel(m.id, it) })
            }
        }
        if (models.none { vm.movieUses(it.id) }) Text(
            when (step) {
                "Pictures" -> if (vm.kaggleFromText()) "No picture model on: Wan 2.1/2.2 on Kaggle or Modal films each shot straight from its text."
                    else "No picture model on: shots without a picture can't be made."
                "Voices" -> "No voice model on: no voices, subtitles only."
                "Moving shots" -> "No video model on: shots stay still, with a camera move."
                else -> "No lip-sync model on: voices play over the shots."
            },
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun ModelTag(text: String, bg: androidx.compose.ui.graphics.Color, fg: androidx.compose.ui.graphics.Color) {
    Surface(color = bg, contentColor = fg, shape = MaterialTheme.shapes.small) {
        Text(text, Modifier.padding(horizontal = 6.dp, vertical = 1.dp), style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * Downloads the offline video model (Wan 2.2 Turbo, its text encoder and decoder, and the engine) by itself, with a
 * progress bar (owner's request, 2026-12-13). Shown when a phone Wan 2.2 Turbo model is switched on. It keeps going when
 * Movie Maker is closed.
 */
@Composable
private fun OfflineVideoDownload(vm: ChatViewModel) {
    if (!vm.movieUses("wan_pic") && !vm.movieUses("wan_motion") && !vm.movieUses("wan21_motion")) return
    val colors = MaterialTheme.colorScheme
    androidx.compose.runtime.LaunchedEffect(Unit) { vm.checkOfflineVideo() }
    // Low RAM: the owner picks the apps to keep; the rest are closed before the build (owner's request, 2026-12-13).
    if (vm.ramPromptOpen) androidx.compose.material3.AlertDialog(
        onDismissRequest = { vm.dismissRamPrompt() },
        title = { Text("Free RAM for the build?") },
        text = {
            Column {
                Text("Free RAM: %.1f GB · the engine build (all 8 cores) works best with about %.0f GB. Tick the apps to KEEP open; Arin closes the other apps running in the background."
                    .format(vm.ramFreeGb, vm.buildRamGb), style = MaterialTheme.typography.bodySmall)
                if (vm.ramNote.isNotBlank()) Text(vm.ramNote, style = MaterialTheme.typography.bodySmall, color = colors.error,
                    modifier = Modifier.padding(top = 6.dp))
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()).padding(top = 6.dp)) {
                    vm.ramApps.forEach { (name, pkg) ->
                        Row(Modifier.fillMaxWidth().clickable { vm.toggleRamKeep(pkg) }, verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Checkbox(checked = pkg in vm.ramKeep, onCheckedChange = { vm.toggleRamKeep(pkg) })
                            Text(name, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.closeAppsAndStart() }) { Text("Close apps & start") } },
        dismissButton = { TextButton(onClick = { vm.continueAnyway() }) { Text("Continue anyway") } },
    )
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text("Offline video model (Wan 2.2 Turbo only; Wan 2.1 + NTM + Sex helper run in the cloud)", style = MaterialTheme.typography.titleSmall)
        when {
            vm.offlineDlRunning -> {
                val f = vm.offlineDlFraction
                if (f != null) androidx.compose.material3.LinearProgressIndicator(progress = { f }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                else androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                Text(vm.offlineDlText, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                TextButton(onClick = { vm.stopOfflineVideoDownload() }) { Text("Stop") }
            }
            vm.offlineVideoReady == true -> Text("Offline video model ready ✓", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            else -> {
                if (vm.offlineDlText.isNotBlank()) Text(vm.offlineDlText, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                androidx.compose.material3.Button(onClick = { vm.downloadOfflineVideo() }) {
                    Text(if (vm.offlineDlText.contains("stopped")) "Continue download" else "Download offline video model")
                }
                Text("Builds the engine and downloads the model files once (resumes if stopped). Wi-Fi recommended.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

/** Saved keys show as "saved ••••1234" with Remove; a new one is typed once, then hidden. */
@Composable
private fun SavedKeys(
    title: String,
    keys: List<String>,
    onRemove: (String) -> Unit,
    onAdd: (String) -> Unit,
    fieldColors: androidx.compose.material3.TextFieldColors,
    status: (String) -> String? = { null },
) {
    val colors = MaterialTheme.colorScheme
    var adding by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
    if (keys.isEmpty() && !adding) Text("None saved", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    keys.forEachIndexed { i, k ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("✓ Key ${i + 1} saved  ••••${k.takeLast(4)}", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { onRemove(k) }) { Text("Remove") }
        }
        status(k)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("✓")) colors.primary else colors.error) }
    }
    if (adding) {
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            label = { Text("Paste the key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            colors = fieldColors,
            modifier = Modifier.fillMaxWidth(),
        )
        Row {
            TextButton(onClick = { if (draft.isNotBlank()) onAdd(draft.trim()); draft = ""; adding = false }) { Text("Save") }
            TextButton(onClick = { draft = ""; adding = false }) { Text("Cancel") }
        }
    } else TextButton(onClick = { adding = true }) { Text("+ Add a key") }
}

/** Modal (owner's request, 2026-12-14): one token (ID + secret), typed once, then shown only as saved. */
@Composable
private fun ModalAccount(vm: ChatViewModel, fieldColors: androidx.compose.material3.TextFieldColors) {
    val colors = MaterialTheme.colorScheme
    val uri = LocalUriHandler.current
    var open by rememberSaveable { mutableStateOf(false) }
    var id by rememberSaveable { mutableStateOf("") }
    var secret by rememberSaveable { mutableStateOf("") }
    val saved = vm.movieModalTokenId.isNotBlank() && vm.movieModalTokenSecret.isNotBlank()
    Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Modal" + if (saved) " (saved)" else "", style = MaterialTheme.typography.titleSmall)
            Text("A100-80GB / H100 GPU · used only when the Modal switch is on",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null)
    }
    if (!open) return
    if (saved) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("✓ Modal token saved", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { vm.removeModalToken() }) { Text("Remove") }
        }
    } else {
        OutlinedTextField(value = id, onValueChange = { id = it }, label = { Text("Modal token ID") }, singleLine = true,
            colors = fieldColors, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = secret, onValueChange = { secret = it }, label = { Text("Modal token secret") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), colors = fieldColors, modifier = Modifier.fillMaxWidth())
        Row {
            TextButton(onClick = {
                if (id.isNotBlank() && secret.isNotBlank()) { vm.saveModalToken(id.trim(), secret.trim()); id = ""; secret = "" }
            }) { Text("Save") }
            TextButton(onClick = { uri.openUri("https://modal.com/settings/tokens") }) { Text("Get a token") }
        }
        Text("On modal.com: sign up, then Settings → API Tokens → New Token. It shows a token ID (ak-…) and a secret (as-…).",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CustomServiceAccount(
    vm: ChatViewModel,
    fieldColors: androidx.compose.material3.TextFieldColors,
    startOpen: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    var open by rememberSaveable { mutableStateOf(startOpen) }
    var showManual by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf(vm.movieCustomServiceName) }
    var url by rememberSaveable { mutableStateOf(vm.movieCustomServiceUrl) }
    var key by rememberSaveable { mutableStateOf(vm.movieCustomServiceKey) }
    val saved = vm.movieCustomServiceUrl.isNotBlank()
    val yetaModels = listOf(
        "seedance-2.0-mini", "seedance-2.0-fast", "seedance-2.0-pro", "seedance-2.5",
        "koray-1.0", "seahorse-2.0",
        "seedance-2.0-mini-uncensored", "seedance-2.0-fast-uncensored", "seedance-2.0-pro-uncensored",
        "seedance-2.5-uncensored", "seedance-2.5-flash-uncensored",
        "happywan-uncensored", "wan-3.0-uncensored",
    )
    var yetaModel by rememberSaveable {
        mutableStateOf(
            Regex("""[?&]model=([^&]+)""").find(vm.movieCustomServiceUrl)?.groupValues?.get(1)
                ?: "seedance-2.0-fast"
        )
    }
    var yetaRes by rememberSaveable {
        mutableStateOf(
            Regex("""[?&]resolution=([^&]+)""").find(vm.movieCustomServiceUrl)?.groupValues?.get(1)
                ?: "720p"
        )
    }
    var yetaSecs by rememberSaveable {
        mutableStateOf(
            Regex("""[?&]seconds=([^&]+)""").find(vm.movieCustomServiceUrl)?.groupValues?.get(1)
                ?: "5"
        )
    }
    val existingApiKey = vm.key(com.arin.llm.Provider.Custom).trim()
    Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                (vm.movieCustomServiceName.ifBlank { "Custom service" }) + if (saved) " (saved)" else "",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                if (saved) vm.movieCustomServiceUrl.take(90) else "Tap to pick a Yeta video model or enter any HTTP video endpoint",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
        Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null)
    }
    if (!open) return
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceVariant.copy(alpha = 0.45f),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Quick setup: Yeta Video API", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                yetaModels.forEach { m ->
                    androidx.compose.material3.FilterChip(
                        selected = yetaModel == m,
                        onClick = { yetaModel = m },
                        label = { Text(m) },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("480p", "720p", "1080p").forEach { r ->
                    androidx.compose.material3.FilterChip(
                        selected = yetaRes == r,
                        onClick = { yetaRes = r },
                        label = { Text(r) },
                    )
                }
                listOf("5", "8", "10").forEach { s ->
                    androidx.compose.material3.FilterChip(
                        selected = yetaSecs == s,
                        onClick = { yetaSecs = s },
                        label = { Text("${s}s") },
                    )
                }
            }
            val effectiveKey = key.trim().ifBlank { existingApiKey }
            if (effectiveKey.isBlank()) {
                OutlinedTextField(
                    value = key, onValueChange = { key = it },
                    label = { Text("Yeta API key") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    colors = fieldColors, modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(
                    "Using your saved API key automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(onClick = {
                    val yUrl = "https://platform.yeta.ai/v1/videos?model=$yetaModel&resolution=$yetaRes&seconds=$yetaSecs"
                    name = "Yeta"; url = yUrl
                    vm.saveCustomService("Yeta", yUrl, effectiveKey)
                }) { Text("Save & Use Yeta") }
                if (saved) {
                    TextButton(onClick = { vm.removeCustomService(); name = ""; url = ""; key = "" }) { Text("Remove") }
                }
                TextButton(onClick = { showManual = !showManual }) { Text(if (showManual) "Hide manual" else "Manual URL") }
            }
            if (showManual) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("Service name (e.g. RunPod, Beam, Yeta)") },
                    singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url, onValueChange = { url = it },
                    label = { Text("Endpoint URL (https://…)") },
                    singleLine = true, colors = fieldColors, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = key, onValueChange = { key = it },
                    label = { Text("API key / Bearer token (optional)") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    colors = fieldColors, modifier = Modifier.fillMaxWidth(),
                )
                TextButton(onClick = {
                    if (url.isNotBlank()) vm.saveCustomService(name.trim().ifBlank { "Custom" }, url.trim(), key.trim())
                }) { Text("Save manual endpoint") }
            }
        }
    }
}

/** Kaggle accounts Arin uses for its free GPUs, in turn: typed once, then shown only as saved, with their status. */
@Composable
private fun KaggleAccounts(vm: ChatViewModel, fieldColors: androidx.compose.material3.TextFieldColors) {
    val colors = MaterialTheme.colorScheme
    val uri = LocalUriHandler.current
    var adding by rememberSaveable { mutableStateOf(false) }
    var user by rememberSaveable { mutableStateOf("") }
    var key by rememberSaveable { mutableStateOf("") }
    // Folded under their own tab until tapped (owner's request, 2026-12-07): any number of accounts, without
    // covering the page.
    var open by rememberSaveable { mutableStateOf(false) }
    val connected = vm.movieKaggleAccounts.count { vm.connection["kaggle:${it.first}"]?.startsWith("✓") == true }
    Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Kaggle accounts (${vm.movieKaggleAccounts.size})", style = MaterialTheme.typography.titleSmall)
            Text(
                (if (connected > 0) "$connected connected · " else "") + "free, about 30 GPU hours a week each",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            )
        }
        Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, contentDescription = null)
    }
    if (!open) return
    vm.movieKaggleAccounts.forEach { (u, _) ->
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("✓ $u saved", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { vm.removeKaggleAccount(u) }) { Text("Remove") }
            }
            vm.connection["kaggle:$u"]?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("✓")) colors.primary else colors.error) }
        }
    }
    if (vm.movieKaggleAccounts.isEmpty() && !adding) adding = true
    if (adding) {
        OutlinedTextField(value = user, onValueChange = { user = it }, label = { Text("Kaggle username") }, singleLine = true,
            colors = fieldColors, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("Kaggle API token") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), colors = fieldColors, modifier = Modifier.fillMaxWidth())
        Row {
            TextButton(onClick = {
                if (user.isNotBlank() && key.isNotBlank()) { vm.addKaggleAccount(user.trim(), key.trim()); user = ""; key = ""; adding = false }
            }) { Text("Save") }
            if (vm.movieKaggleAccounts.isNotEmpty()) TextButton(onClick = { user = ""; key = ""; adding = false }) { Text("Cancel") }
            TextButton(onClick = { uri.openUri("https://www.kaggle.com/settings") }) { Text("Get a token") }
        }
        Text("On kaggle.com: Settings → verify your phone number (needed for free GPUs), then API → Generate New Token.",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    } else TextButton(onClick = { adding = true }) { Text("+ Add another Kaggle account") }
    if (vm.movieKaggleAccounts.size > 1)
        Text("The shots are split between all the accounts and they film at the same time. When one account's weekly GPU time " +
            "is used up (or its token stops working), its shots go to the others. Kaggle allows one " +
            "account per person: only add accounts of different people who agreed.",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
}

/** Talk to the director while the film is being made: notes steer the shots that aren't filmed yet. */
@Composable
private fun DirectorChat(vm: ChatViewModel, fieldColors: androidx.compose.material3.TextFieldColors) {
    val colors = MaterialTheme.colorScheme
    var note by rememberSaveable { mutableStateOf("") }
    Surface(color = colors.surfaceVariant, contentColor = colors.onSurface, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Director chat", style = MaterialTheme.typography.titleSmall)
            Text(
                "Steer the film any time — e.g. “make it night”, “more close-ups of Mara”, “end on the sea”. " +
                    "Changes apply to shots not filmed yet.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            vm.movieChat.takeLast(8).forEach { line ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (line.fromUser) Arrangement.End else Arrangement.Start) {
                    Surface(
                        color = if (line.fromUser) colors.primaryContainer else colors.surface,
                        contentColor = if (line.fromUser) colors.onPrimaryContainer else colors.onSurface,
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Text(line.text, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (vm.movieSteering) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(vm.movieActivity.ifBlank { "${vm.movieDirectorLabel} is rewriting the shots…" }, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    placeholder = { Text("Message the director") },
                    colors = fieldColors,
                    shape = RoundedCornerShape(24.dp),
                    maxLines = 4,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = { vm.sendMovieNote(note); note = "" },
                    enabled = note.isNotBlank() && !vm.movieSteering,
                ) { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send", tint = if (note.isNotBlank()) colors.primary else colors.onSurfaceVariant) }
            }
        }
    }
}
