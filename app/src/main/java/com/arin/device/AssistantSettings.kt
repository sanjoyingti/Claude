package com.arin.device

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.arin.voice.WakeService
import com.arin.voice.WakeWord
import kotlinx.coroutines.delay

/** Settings → Phone & assistant (owner's request, 2026-12-09). Everything in one place, each with one button. */
@Composable
fun AssistantSettings() {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    // Re-check what's allowed when the owner comes back from Android's settings.
    LaunchedEffect(Unit) { while (true) { delay(1500); tick++ } }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }

    Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Phone & assistant", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)

        // ---- wake word ----
        var on by remember { mutableStateOf(WakeService.enabled(ctx)) }
        var word by remember { mutableStateOf(WakeService.word(ctx)) }
        var sens by remember { mutableStateOf(WakeService.sensitivity(ctx)) }
        var saved by remember { mutableStateOf(true) }
        val problem = remember(word) { WakeWord.problem(word) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Wake word", style = MaterialTheme.typography.bodyLarge)
                Text(
                    when {
                        !on -> "Off"
                        WakeWord.status.isNotBlank() -> WakeWord.status
                        WakeService.isRunning() && WakeWord.ready(ctx) || tick < 0 -> "Listening for “${WakeService.word(ctx)}” — works locked and with Arin closed. Say the command right after it."
                        else -> "Starting…" + (WakeService.lastError?.let { " ($it)" } ?: "")
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = on, onCheckedChange = {
                on = it
                if (it) perms.launch(DeviceTools.PERMISSIONS)
                WakeService.configure(ctx, it, if (problem == null) word else WakeService.word(ctx), sens)
            })
        }
        OutlinedTextField(
            value = word, onValueChange = { word = it; saved = false },
            label = { Text("Your wake word") }, placeholder = { Text("Hey Arin") }, singleLine = true,
            isError = problem != null, supportingText = { Text(problem ?: "Any English word or phrase. Two words work best.") },
            modifier = Modifier.fillMaxWidth(),
        )
        Button(enabled = !saved && problem == null, onClick = { WakeService.configure(ctx, on, word, sens); saved = true }) {
            Text(if (saved) "Saved ✓" else "Save wake word")
        }

        // ---- what Android must allow for it to work everywhere ----
        Spacer(Modifier.height(4.dp))
        Text("So it works on the lock screen and with Arin closed:", style = MaterialTheme.typography.labelMedium)
        val missing = remember(tick) { DeviceTools.missing(ctx) }
        Need(if (missing.isEmpty()) "Phone actions allowed ✓" else "Allow phone actions (calendar, contacts, location, calls, SMS, mic, camera)", missing.isEmpty()) {
            perms.launch(DeviceTools.PERMISSIONS)
        }
        val overlay = remember(tick) { Settings.canDrawOverlays(ctx) }
        Need(if (overlay) "Open over other apps ✓" else "Allow \"Display over other apps\" (so the wake word can open Arin)", overlay) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val battery = remember(tick) { ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName) }
        Need(if (battery) "Battery: unrestricted ✓" else "Battery: let Arin run in the background (else the phone may stop the wake word)", battery) {
            @android.annotation.SuppressLint("BatteryLife")
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
            runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val fsi = remember(tick) { ctx.getSystemService(android.app.NotificationManager::class.java).canUseFullScreenIntent() }
            Need(if (fsi) "Full-screen alerts ✓" else "Allow full-screen alerts (shows Arin over the lock screen)", fsi) {
                runCatching { ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }

        // ---- screen control ----
        Spacer(Modifier.height(4.dp))
        val access = remember(tick) { ArinAccessibility.on() }
        Need(if (access) "Screen control is on ✓" else "Turn on screen control (Accessibility → Installed apps → Arin screen control)", access) {
            ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        Text(
            "Lets Arin read the screen and tap, type and scroll in other apps when you ask. On Android 13+, if it's greyed out: " +
                "Settings → Apps → Arin → ⋮ → Allow restricted settings, then try again.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        var bubble by remember { mutableStateOf(ArinAccessibility.bubbleWanted(ctx)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Floating \"ask about my screen\" button", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Switch(checked = bubble, onCheckedChange = { bubble = it; ArinAccessibility.setBubble(ctx, it) })
        }

        // ---- scheduled tasks ----
        Spacer(Modifier.height(4.dp))
        Text("Scheduled tasks", style = MaterialTheme.typography.bodyLarge)
        val items = remember(tick) { Schedules.list(ctx) }
        if (items.isEmpty()) Text(
            "None yet. Ask in any chat or by voice, e.g. \"every morning at 8, tell me today's calendar\".",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        items.forEach { it ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(it.at)}" +
                        (if (it.repeat != "none") " · ${it.repeat}" else "") + " — " + it.task,
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 2,
                )
                TextButton(onClick = { Schedules.remove(ctx, it.id); tick++ }) { Text("Remove") }
            }
        }
    }
}

@Composable
private fun Need(text: String, done: Boolean, onClick: () -> Unit) {
    if (done) Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
    else OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(text, style = MaterialTheme.typography.bodySmall) }
}
