package com.arin.terminal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * The "where should I test it?" card, shown over every tab while [TestTarget.ask] is open. Option 1 is offered
 * first and marked when a Virtual Master VM was found; option 3 only works when there is source code.
 */
@Composable
fun TestTargetDialog() {
    val a = TestTarget.ask ?: return
    val d = a.detection
    val vm = d.virtualDevice
    AlertDialog(
        // Back / tapping outside never decides for you: it means "don't test, just keep it in Downloads".
        onDismissRequest = { a.pick(TestTarget.Choice.DOWNLOADS) },
        title = { Text("Where should I test ${a.appName}?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                a.savedName?.let { Text("Saved to Downloads: $it", style = MaterialTheme.typography.bodyMedium) }
                Text(TestTarget.describe(d), style = MaterialTheme.typography.bodySmall)
                val option: @Composable (String, Boolean, TestTarget.Choice) -> Unit = { label, primary, choice ->
                    if (primary) Button(onClick = { a.pick(choice) }, modifier = Modifier.fillMaxWidth()) { Text(label) }
                    else OutlinedButton(onClick = { a.pick(choice) }, modifier = Modifier.fillMaxWidth()) { Text(label) }
                }
                option(
                    "1. Virtual Master emulator" + when {
                        vm != null -> " — found (${vm.model.ifBlank { vm.serial }})"
                        d.virtualMaster != null -> " — installed, VM not reachable yet"
                        else -> " — not found"
                    },
                    vm != null, TestTarget.Choice.VIRTUAL,
                )
                option(
                    "2. This phone (Wireless debugging)" + if (d.phoneDevice != null || d.phoneNotReady == null) " — ready" else " — needs setup",
                    vm == null && (d.phoneDevice != null || d.phoneNotReady == null), TestTarget.Choice.PHONE,
                )
                if (a.hasSource) option("3. GitHub's emulator (CI)", false, TestTarget.Choice.GITHUB)
                else Text("3. GitHub's emulator — needs the app's source code (not available for a repacked APK).",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                option("4. Only save to Downloads (skip testing)", false, TestTarget.Choice.DOWNLOADS)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { a.pick(TestTarget.Choice.DOWNLOADS) }) { Text("Skip") } },
    )
}
