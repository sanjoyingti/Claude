package com.arin.player.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arin.player.data.EngineMode
import com.arin.player.data.Settings
import com.arin.player.engine.ModelManager
import com.arin.player.online.isNetworkUri

@Composable
fun HomeScreen(onOpen: (Uri) -> Unit, onBrowse: (String) -> Unit, onSettings: () -> Unit, settingsVersion: Int) {
    val ctx = LocalContext.current
    val settings = remember(settingsVersion) { Settings(ctx) }
    val models = remember { ModelManager(ctx) }
    val clipboard = LocalClipboardManager.current
    var url by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var recent by remember { mutableStateOf(settings.recentUrls) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            // so the subtitles can be finished in the background
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            onOpen(uri)
        }
    }

    fun play(text: String) {
        val u = text.trim().let { if ("://" !in it && it.isNotEmpty()) "https://$it" else it }
        val uri = Uri.parse(u)
        if (uri.host.isNullOrBlank() || !isNetworkUri(uri)) {
            error = "Paste a video link (http, https, rtsp…)"
            return
        }
        error = null
        settings.addRecentUrl(u)
        recent = settings.recentUrls
        onOpen(uri)
    }

    val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Arin player", Modifier.weight(1f), fontSize = 28.sp, fontWeight = FontWeight.Bold)
                IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "Settings") }
            }
            Text("Plays any video and writes English subtitles for whatever language is spoken.", color = dim)
            Spacer(Modifier.height(32.dp))
            Button(onClick = { picker.launch(arrayOf("video/*")) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Icon(Icons.Filled.VideoLibrary, null)
                Spacer(Modifier.width(8.dp))
                Text("Open video")
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Icon(Icons.Filled.FolderOpen, null)
                Spacer(Modifier.width(8.dp))
                Text("Browse all files (MKV, AVI…)")
            }
            Spacer(Modifier.height(28.dp))
            Text("Play online", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = url,
                onValueChange = {
                    url = it
                    error = null
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Paste video link (.mp4, .mkv, .m3u8…)") },
                leadingIcon = { Icon(Icons.Filled.Link, null) },
                trailingIcon = {
                    IconButton(onClick = {
                        clipboard.getText()?.text?.let {
                            url = it.trim()
                            error = null
                        }
                    }) { Icon(Icons.Filled.ContentPaste, "Paste") }
                },
                isError = error != null,
                supportingText = error?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { play(url) }),
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
            Button(onClick = { play(url) }, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                Icon(Icons.Filled.Language, null)
                Spacer(Modifier.width(8.dp))
                Text("Play link")
            }
            Text(
                "Works with YouTube, Facebook, Instagram, X, Vimeo and 1000+ sites, or any direct video link.",
                color = dim, fontSize = 12.sp,
            )
            TextButton(onClick = {
                val u = url.trim().ifBlank { "https://www.google.com" }
                onBrowse(if ("://" in u) u else "https://$u")
            }) { Text("Open a website and pick the video from it") }
            if (recent.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text("Recent links", color = dim, fontSize = 13.sp)
                recent.forEach { link ->
                    Row(
                        Modifier.fillMaxWidth().clickable { play(link) }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.History, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(link, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Spacer(Modifier.height(32.dp))
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Subtitles, null, Modifier.size(20.dp), tint = Accent)
                        Spacer(Modifier.width(8.dp))
                        Text("Subtitle engine: ${settings.mode.label}", fontWeight = FontWeight.SemiBold)
                    }
                    val cloud = settings.apiKey().isNotBlank()
                    val local = models.isReady(settings.localModel)
                    if (settings.mode != EngineMode.OFFLINE) {
                        Text("${if (cloud) "✓" else "✗"} Cloud: ${settings.provider.label}${if (cloud) "" else " — no API key"}")
                    }
                    if (settings.mode != EngineMode.CLOUD) {
                        Text("${if (local) "✓" else "✗"} Offline model: ${settings.localModel.label}${if (local) "" else " — not downloaded"}")
                    }
                    if (!cloud && !local) {
                        Text("Open Settings to add a key or download a model.", color = MaterialTheme.colorScheme.secondary)
                    }
                }
            }
        }
    }
}
