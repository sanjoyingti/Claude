package com.arin.data

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

/** "Arin wants to change itself" — Yes / No, over every screen. Back or tapping outside means No. */
@Composable
fun SelfChangeDialog() {
    val a = Features.ask ?: return
    AlertDialog(
        onDismissRequest = { a.reply(false) },
        title = { Text(a.title) },
        text = { Text(a.text) },
        confirmButton = { Button(onClick = { a.reply(true) }) { Text("Yes") } },
        dismissButton = { TextButton(onClick = { a.reply(false) }) { Text("No") } },
    )
}
