package com.arin.player.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arin.player.engine.SubtitleEngine
import java.util.Locale

private fun exact(ms: Long) = fmt(ms) + String.format(Locale.US, ".%d", ms % 1000 / 100)

/** Delete a wrong subtitle, have a part made again, undo, or start all over. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FixSubtitlesDialog(engine: SubtitleEngine, initial: LongRange, posMs: Long, lenMs: Long, onDismiss: () -> Unit) {
    val cues by engine.cues.collectAsState()
    val undo by engine.undoLabel.collectAsState()
    var from by remember { mutableLongStateOf(initial.first) }
    var to by remember { mutableLongStateOf(initial.last) }
    var confirmAll by remember { mutableStateOf(false) }
    val max = if (lenMs > 0) lenMs else Long.MAX_VALUE
    val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)

    fun around(ms: Long) {
        from = (posMs - ms / 2).coerceAtLeast(0)
        to = (from + ms).coerceAtMost(max)
    }

    if (confirmAll) {
        AlertDialog(
            onDismissRequest = { confirmAll = false },
            title = { Text("Start all over?") },
            text = { Text("All subtitles of this video are deleted and made again from the beginning. You can bring the old ones back with Undo.") },
            confirmButton = {
                Button(onClick = {
                    engine.startOver()
                    onDismiss()
                }) { Text("Start over") }
            },
            dismissButton = { TextButton(onClick = { confirmAll = false }) { Text("Cancel") } },
        )
        return
    }

    val problem = rangeProblem(from, to, lenMs)
    val hours = lenMs >= 3_600_000
    val inside = cues.filter { it.midMs in from..to }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Fix subtitles") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Part to fix: ${exact(from)} – ${exact(to)}", fontWeight = FontWeight.SemiBold)
                TimeRow("Start", from, hours, false) { from = it.coerceAtLeast(0) }
                TimeRow("End", to, hours, true) { to = it.coerceAtLeast(0) }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SuggestionChip(onClick = {
                        from = initial.first
                        to = initial.last
                    }, label = { Text("This line") })
                    SuggestionChip(onClick = { around(10_000) }, label = { Text("10 s") })
                    SuggestionChip(onClick = { around(30_000) }, label = { Text("30 s") })
                    SuggestionChip(onClick = { around(120_000) }, label = { Text("2 min") })
                }
                if (problem != null) {
                    // says above what to change
                } else if (inside.isEmpty()) {
                    Text("No subtitles in this part", color = dim, fontSize = 13.sp)
                } else {
                    inside.take(6).forEach { Text("${fmt(it.startMs)}  ${it.text}", color = dim, fontSize = 13.sp) }
                    if (inside.size > 6) Text("… and ${inside.size - 6} more", color = dim, fontSize = 13.sp)
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        engine.remake(from..to)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = problem == null,
                ) { Text(if (inside.isEmpty()) "Make subtitles for this part" else "Delete and make again") }
                OutlinedButton(
                    onClick = {
                        engine.delete(from..to)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = problem == null && inside.isNotEmpty(),
                ) { Text("Only delete") }
                OutlinedButton(onClick = { engine.undo() }, modifier = Modifier.fillMaxWidth(), enabled = undo != null) {
                    Icon(Icons.AutoMirrored.Filled.Undo, null)
                    Spacer(Modifier.width(8.dp))
                    Text(undo?.let { "Undo: $it" } ?: "Nothing to undo")
                }
                TextButton(onClick = { confirmAll = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Start all subtitles over")
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

@Composable
private fun TimeRow(label: String, ms: Long, hours: Boolean, last: Boolean, onChange: (Long) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(36.dp), fontSize = 14.sp)
        Step("−1 s") { onChange(ms - 1000) }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.Center) { TimeInput(label, ms, hours, last, onChange) }
        Step("+1 s") { onChange(ms + 1000) }
    }
}

@Composable
private fun Step(text: String, onClick: () -> Unit) =
    TextButton(onClick, Modifier.width(44.dp), contentPadding = PaddingValues(0.dp)) { Text(text, fontSize = 13.sp) }
