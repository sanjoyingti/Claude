package com.arin.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.arin.builder.ApkInstaller
import com.arin.builder.DownloadsExport
import kotlinx.coroutines.launch

/**
 * The card under every signed APK in the chat. It always has "Save to Phone (Downloads)" and, once a copy is in Downloads
 * (saved automatically or by the button), shows that copy's exact file name and path with a one-tap "Install APK".
 * Ask web on, an attached APK rebuilt: it's only staged in Arin until the button is tapped (Install appears after saving).
 * No emulator or device test here (owner's order, 2026-12-02): emulator tests are only on GitHub, for source builds.
 */
@Composable
fun ApkCard(path: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val apk = remember(path) { java.io.File(path) }
    val onPhone = remember(path) { apk.isFile && apk.length() > 0 }
    /** Staged (Ask web on, attached APK): Install comes only after it's saved to Downloads. */
    val staged = remember(path) { path.contains("/" + ChatViewModel.STAGED_APKS + "/") }
    // Re-read when any save is recorded (e.g. Arin saves the APK once the whole task is finished).
    val version = DownloadsExport.recordedVersion
    var saved by remember(path, version) { mutableStateOf(DownloadsExport.recorded(context, apk) ?: DownloadsExport.savedCopy(apk)) }
    /** The APK can be used: Arin's working copy, or (Ask web on, once saved) only the copy in the Download folder. */
    val exists = onPhone || saved?.uri != null
    var saving by remember(path) { mutableStateOf(false) }
    var error by remember(path) { mutableStateOf<String?>(null) }
    fun gone() = android.widget.Toast.makeText(context,
        "That APK was cleaned up — rebuild it to get a fresh copy.", android.widget.Toast.LENGTH_LONG).show()

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("📦 " + if (onPhone) DownloadsExport.describe(apk) else (saved?.name ?: apk.name), style = MaterialTheme.typography.titleSmall)
            val s = saved
            if (s == null) {
                Text(
                    when {
                        !exists -> "This APK is no longer on the phone."
                        staged -> "Built and signed — kept inside Arin, not in your Download folder yet."
                        else -> "Built and signed — not in your Download folder yet."
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    enabled = onPhone && !saving,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        saving = true; error = null
                        scope.launch {
                            DownloadsExport.saveApkResult(context, apk)
                                .onSuccess { r ->
                                    saved = r
                                    DownloadsExport.record(context, apk, r)
                                    com.arin.terminal.DeviceTest.lastSaved = r
                                    android.widget.Toast.makeText(context, "Saved: ${r.path}", android.widget.Toast.LENGTH_LONG).show()
                                }
                                // Exactly what Android said; nothing is claimed to be in Downloads. Second option: upload, give the link.
                                .onFailure { error = com.arin.builder.ApkUpload.fallbackText(apk, it.message ?: it.javaClass.simpleName) }
                            saving = false
                        }
                    },
                ) {
                    if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Text("💾 Save to Phone (Downloads)")
                }
                if (!staged && onPhone) OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                    runCatching { ApkInstaller.install(context, apk) }
                }) { Text("📲 Install APK") }
            } else {
                // The confirmation banner: the exact saved file name and path, and Install in one tap.
                Text("✅ Saved to Downloads: ${s.name}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                Text(s.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(modifier = Modifier.fillMaxWidth(), onClick = {
                    val u = s.uri
                    if (apk.exists()) runCatching { ApkInstaller.install(context, apk) }
                    else if (u != null) runCatching { ApkInstaller.install(context, u) }.onFailure { gone() }
                    else gone()
                }) { Text("📲 Install APK") }
                // Always there: saves another copy (with a new time in its name).
                if (onPhone) OutlinedButton(
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        saving = true; error = null
                        scope.launch {
                            DownloadsExport.saveApkResult(context, apk, fresh = true)
                                .onSuccess { r ->
                                    saved = r
                                    DownloadsExport.record(context, apk, r)
                                    android.widget.Toast.makeText(context, "Saved: ${r.path}", android.widget.Toast.LENGTH_LONG).show()
                                }
                                .onFailure { error = com.arin.builder.ApkUpload.fallbackText(apk, it.message ?: it.javaClass.simpleName) }
                            saving = false
                        }
                    },
                ) { Text(if (saving) "Saving…" else "💾 Save to Phone (Downloads)") }
            }
            // The reason, and (when the save failed) the tappable download link of the uploaded copy.
            error?.let { com.arin.design.MarkdownText(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    val u = saved?.uri
                    if (apk.exists()) runCatching { ApkInstaller.share(context, apk) }
                    else if (u != null) runCatching { ApkInstaller.share(context, u) }.onFailure { gone() }
                    else gone()
                }) { Text("Share") }
            }
        }
    }
}
