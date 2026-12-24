package com.arin.player.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arin.player.data.Languages
import com.arin.player.data.SpokenLanguage

@Composable
fun LanguagePickerDialog(
    selected: SpokenLanguage, worldReady: Boolean, onPick: (SpokenLanguage) -> Unit, onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val shown = Languages.all.filter {
        q.isEmpty() || it.name.contains(q, true) || it.region.contains(q, true) || it.code.equals(q, true)
    }
    val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
        title = { Text("Spoken language") },
        text = {
            Column {
                Text(
                    "Choose the language spoken in the video for the best subtitles. Regional languages use the World languages model (download once in Settings).",
                    color = dim, fontSize = 12.sp,
                )
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    placeholder = { Text("Search: Khasi, Mizo, Assam, Nagaland…") },
                    singleLine = true,
                )
                LazyColumn(Modifier.fillMaxWidth().height(380.dp)) {
                    items(shown, key = { it.code }) { l ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onPick(l) }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = l.code == selected.code, onClick = { onPick(l) })
                            Column {
                                Text(l.name, fontSize = 15.sp)
                                val note = buildList {
                                    if (l.region.isNotEmpty()) add(l.region)
                                    if (l.code == Languages.AUTO.code) add("detects automatically")
                                    if (l.experimental) add("experimental — no speech model knows it yet")
                                    else if (l.usesWorldModel && l.code != Languages.AUTO.code) {
                                        add(if (worldReady) "world languages model" else "needs World languages model")
                                    }
                                }.joinToString(" · ")
                                if (note.isNotEmpty()) Text(note, color = dim, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        },
    )
}
