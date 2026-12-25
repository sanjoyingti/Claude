package com.arin.player.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.sp

/** After the app was closed by a fault: what Android wrote down about it, once. */
@Composable
fun InterruptionDialog(report: String, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("The app was closed last time") },
        text = { Text("Your subtitles are saved and go on. This is why it happened:\n\n$report", fontSize = 13.sp) },
        confirmButton = { TextButton(onClick = onClose) { Text("OK") } },
        dismissButton = {
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(report))
                onClose()
            }) { Text("Copy") }
        },
    )
}
