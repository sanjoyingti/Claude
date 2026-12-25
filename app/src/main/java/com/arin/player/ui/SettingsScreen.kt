package com.arin.player.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arin.player.data.CloudProvider
import com.arin.player.data.EngineMode
import com.arin.player.data.Languages
import com.arin.player.data.LocalModel
import com.arin.player.data.Session
import com.arin.player.data.Settings
import com.arin.player.engine.FastModel
import com.arin.player.engine.JapaneseModel
import com.arin.player.engine.ModelPack
import com.arin.player.engine.ModelManager
import com.arin.player.engine.WorldModel
import com.arin.player.online.OnlineResolver
import com.arin.player.update.UpdateState
import com.arin.player.update.Updater
import kotlinx.coroutines.launch

private const val CF_WORKERS_AI_URL = "https://dash.cloudflare.com/?to=/:account/ai/workers-ai"
private const val CF_TOKENS_URL = "https://dash.cloudflare.com/profile/api-tokens"

@Composable
fun SettingsScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val s = remember { Settings(ctx) }
    val models = remember { ModelManager(ctx) }
    val scope = rememberCoroutineScope()
    BackHandler(onBack = onClose)

    var mode by remember { mutableStateOf(s.mode) }
    var provider by remember { mutableStateOf(s.provider) }
    var key by remember(provider) { mutableStateOf(s.apiKey(provider)) }
    var localModel by remember { mutableStateOf(s.localModel) }
    var cfAccount by remember { mutableStateOf(s.cfAccountId) }
    var cfToken by remember { mutableStateOf(s.cfToken) }
    var subSize by remember { mutableFloatStateOf(s.subtitleSizeSp) }
    var refresh by remember { mutableIntStateOf(0) }
    var language by remember { mutableStateOf(s.defaultLanguage) }
    var pickLanguage by remember { mutableStateOf(false) }
    val downloading by ModelManager.progress.collectAsState()
    val errors by ModelManager.errors.collectAsState()
    val update by Updater.state.collectAsState()
    val ytStatus by OnlineResolver.engineStatus.collectAsState()
    val worldProgress by WorldModel.progress.collectAsState()
    val worldError by WorldModel.error.collectAsState()
    val worldReady = remember(refresh, worldProgress) { WorldModel.isReady(ctx) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }

            Section("Translation engine")
            EngineMode.entries.forEach { m ->
                RadioRow(m.label, m.desc, mode == m) {
                    mode = m
                    s.mode = m
                }
            }

            if (mode != EngineMode.OFFLINE) {
                Section("Cloud")
                CloudProvider.entries.forEach { p ->
                    RadioRow(p.label, p.model, provider == p) {
                        provider = p
                        s.provider = p
                    }
                }
                val name = provider.label.substringBefore(" (")
                OutlinedTextField(
                    value = key,
                    onValueChange = {
                        key = it
                        s.setApiKey(provider, it)
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text("$name API key") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                KeyLink("Get $name API key (free) ↗", "https://${provider.keyHint}")

                Section("Free backup cloud: Cloudflare (optional)")
                Hint("Used automatically when the main cloud's free daily limit runs out (~3½ more free hours a day). Tap the button below → REST API → Create a Workers AI API Token. The Account ID is on the same panel.")
                OutlinedTextField(
                    value = cfAccount,
                    onValueChange = {
                        cfAccount = it
                        s.cfAccountId = it
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text("Cloudflare Account ID") },
                    singleLine = true,
                )
                Hint("32 letters/numbers. Shown under \"Account ID\" in the REST API panel, with a copy button.", Modifier.padding(top = 4.dp))
                KeyLink("Get my Cloudflare Account ID ↗", CF_WORKERS_AI_URL)
                OutlinedTextField(
                    value = cfToken,
                    onValueChange = {
                        cfToken = it
                        s.cfToken = it
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text("Cloudflare API token") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                KeyLink("Get Cloudflare API token ↗", CF_WORKERS_AI_URL)
                KeyLink("Manage Cloudflare tokens ↗", CF_TOKENS_URL)
            }

            if (mode != EngineMode.CLOUD) {
                Section("Offline model")
                Hint("Runs on the phone, free and unlimited. Speech is translated with Google's free offline translator (each language's pack downloads once, ~30 MB, the first time it's heard).")
                PackRow(
                    FastModel, "Fast · 229 MB", refresh,
                    "Many times faster than the models below. For Japanese, Chinese, Korean, Cantonese and English; used by itself for these. Other languages use the model chosen below.",
                ) { refresh++ }
                PackRow(
                    JapaneseModel, "Japanese · 160 MB", refresh,
                    "Together with Fast: writes down Japanese word by word much more exactly, and is just as quick.",
                ) { refresh++ }
                LocalModel.entries.forEach { m ->
                    val ready = remember(refresh, downloading) { models.isReady(m) }
                    val p = downloading[m]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = localModel == m, onClick = {
                            localModel = m
                            s.localModel = m
                        })
                        Column(Modifier.weight(1f)) {
                            Text("${m.label} · ${m.sizeMb} MB")
                            Hint(errors[m]?.let { "Failed: $it" } ?: m.note)
                        }
                        when {
                            p != null -> TextButton(onClick = { models.cancel(m) }) { Text("Cancel") }
                            ready -> TextButton(onClick = {
                                models.delete(m)
                                refresh++
                            }) { Text("Delete") }
                            else -> TextButton(onClick = {
                                models.download(m)
                                localModel = m
                                s.localModel = m
                            }) { Text("Download") }
                        }
                    }
                    if (p != null) {
                        LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(start = 48.dp, end = 8.dp))
                    }
                }
            }

            Section("Spoken language & regional languages")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Default spoken language: ${Languages.byCode(language).name}")
                    Hint("You can also change it per video in the player's ⋮ menu")
                }
                TextButton(onClick = { pickLanguage = true }) { Text("Change") }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("World languages model · 350 MB")
                    Hint(
                        worldError?.let { "Failed: $it" }
                            ?: "Meta's 1,600+ language speech model, on the phone: Khasi, Mizo, Garo, Bodo, Manipuri, Kokborok, Nagamese, Odia, Bhojpuri, Maithili, Konkani, Tulu and many more. Also used automatically when a language isn't recognised.",
                    )
                }
                when {
                    worldProgress != null -> TextButton(onClick = { WorldModel.cancel() }) { Text("Cancel") }
                    worldReady -> TextButton(onClick = {
                        WorldModel.delete(ctx)
                        refresh++
                    }) { Text("Delete") }
                    else -> TextButton(onClick = { WorldModel.download(ctx) }) { Text("Download") }
                }
            }
            worldProgress?.let { p ->
                LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }

            Section("Subtitles")
            Text("Text size: ${subSize.toInt()} sp")
            Slider(
                value = subSize,
                onValueChange = {
                    subSize = it
                    s.subtitleSizeSp = it
                },
                valueRange = 14f..34f,
            )

            Section("Website support (YouTube & 1000+ sites)")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    val version = remember(ytStatus) { OnlineResolver.version(ctx) }
                    Text("Video engine: yt-dlp $version")
                    Hint(ytStatus.ifBlank { "Updates itself daily. Update now if a site stops working." })
                }
                TextButton(
                    onClick = { scope.launch { runCatching { OnlineResolver.updateNow(ctx) } } },
                    enabled = ytStatus != "Updating…",
                ) { Text("Update now") }
            }

            Section("App updates")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Version ${Updater.currentName}")
                    remember { Session.lastInterruption(ctx) }?.let { Hint("Last interruption: $it") }
                    Hint(
                        when (update) {
                            is UpdateState.Checking -> "Checking…"
                            is UpdateState.Downloading -> "Downloading update…"
                            is UpdateState.Available -> "A new version is available"
                            else -> "Updates download and install inside the app"
                        },
                    )
                }
                Button(
                    onClick = { Updater.check(silent = false) },
                    enabled = update !is UpdateState.Checking && update !is UpdateState.Downloading,
                ) { Text("Check for updates") }
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    if (pickLanguage) {
        LanguagePickerDialog(
            Languages.byCode(language), worldReady,
            onPick = {
                s.defaultLanguage = it.code
                language = it.code
                pickLanguage = false
            },
            onDismiss = { pickLanguage = false },
        )
    }
}

@Composable
private fun Hint(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), fontSize = 12.sp)

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(20.dp))
    HorizontalDivider()
    Spacer(Modifier.height(12.dp))
    Text(title, color = Accent, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun RadioRow(title: String, sub: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Spacer(Modifier.width(4.dp))
        Column {
            Text(title)
            Hint(sub)
        }
    }
}

@Composable
private fun KeyLink(label: String, url: String) {
    val ctx = LocalContext.current
    OutlinedButton(
        onClick = {
            runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onFailure { Toast.makeText(ctx, "No browser found. Open $url", Toast.LENGTH_LONG).show() }
        },
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    ) { Text(label) }
}

/** One download of several files, with its progress. */
@Composable
private fun PackRow(pack: ModelPack, title: String, refresh: Int, about: String, onDeleted: () -> Unit) {
    val ctx = LocalContext.current
    val progress by pack.progress.collectAsState()
    val error by pack.error.collectAsState()
    val ready = remember(refresh, progress) { pack.isReady(ctx) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Hint(error?.let { "Failed: $it" } ?: about)
        }
        when {
            progress != null -> TextButton(onClick = { pack.cancel() }) { Text("Cancel") }
            ready -> TextButton(onClick = {
                pack.delete(ctx)
                onDeleted()
            }) { Text("Delete") }
            else -> TextButton(onClick = { pack.download(ctx) }) { Text("Download") }
        }
    }
    progress?.let { p -> LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(end = 8.dp)) }
}
