package com.arin.claudecode

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arin.terminal.Linux
import com.arin.terminal.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Saved slash-commands & OpenClaude skills stored in Arin's Linux and synced into every tab's $HOME/.claude/commands. */
object SlashCommands {
    private const val DIR = "/root/.arin/commands"

    private val DEFAULTS = mapOf(
        "audit-apk" to "Inspect the attached or current APK using apkanalyzer, aapt2, apktool, jadx, and osv-scanner. Summarize permissions, components, native libraries, signing info, and security findings.",
        "patch-smali" to "Decode the target APK with apktool or apkeditor, locate the requested smali/resource files, apply the exact patch, rebuild and sign with rebuild-sign.sh, and verify with arin-verify-apk.",
        "rebuild" to "Rebuild and sign the current modified Android project or decoded APK using rebuild-sign.sh / arin-build, fix any errors, and verify the output APK with arin-verify-apk.",
    )

    private fun dir(context: Context): File = File(Linux.rootfs(context), DIR.removePrefix("/"))

    fun ensureDefaults(context: Context) {
        if (!Linux.installed(context)) return
        val d = dir(context).apply { mkdirs() }
        DEFAULTS.forEach { (name, body) ->
            val f = File(d, "$name.md")
            if (!f.exists()) runCatching { f.writeText(body) }
        }
    }

    fun list(context: Context): List<Pair<String, String>> {
        ensureDefaults(context)
        val d = dir(context)
        if (!d.exists()) return DEFAULTS.entries.map { it.key to it.value }
        return d.listFiles { f -> f.isFile && f.name.endsWith(".md") }
            ?.sortedBy { it.name }
            ?.map { it.name.removeSuffix(".md") to runCatching { it.readText().trim() }.getOrDefault("") }
            ?: emptyList()
    }

    fun save(context: Context, rawName: String, prompt: String) {
        val clean = rawName.trim().removePrefix("/").replace(Regex("[^A-Za-z0-9_-]"), "-")
        if (clean.isBlank() || prompt.isBlank()) return
        val d = dir(context).apply { mkdirs() }
        runCatching { File(d, "$clean.md").writeText(prompt.trim()) }
    }

    fun delete(context: Context, name: String) {
        runCatching { File(dir(context), "$name.md").delete() }
    }

    /** Sync saved commands into an isolated tab's $HOME/.claude/commands folder. */
    fun syncIntoHome(context: Context, tabHomeLinuxPath: String) {
        ensureDefaults(context)
        val srcDir = dir(context)
        if (!srcDir.exists()) return
        val dstDir = File(Linux.rootfs(context), tabHomeLinuxPath.removePrefix("/") + "/.claude/commands").apply { mkdirs() }
        srcDir.listFiles { f -> f.isFile && f.name.endsWith(".md") }?.forEach { f ->
            runCatching { f.copyTo(File(dstDir, f.name), overwrite = true) }
        }
    }
}

/** Interactive Claude/ChatGPT-style card for OpenClaude's AskUserQuestion and ExitPlanMode tools. */
data class InteractiveCard(
    val kind: String, // "question" or "plan"
    val title: String,
    val options: List<String>,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InteractivePromptCard(
    card: InteractiveCard,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    if (card.kind == "plan") "Plan ready for approval" else "Question from OpenClaude",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                TextButton(onClick = onDismiss) { Text("Dismiss") }
            }
            if (card.title.isNotBlank()) {
                Text(card.title, style = MaterialTheme.typography.bodyMedium)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (card.kind == "plan") {
                    Button(onClick = { onSelect("Approve plan — proceed with implementation.") }) { Text("Approve plan") }
                    OutlinedButton(onClick = { onSelect("Pause — let's adjust the plan before coding.") }) { Text("Request changes") }
                } else {
                    card.options.forEach { opt ->
                        OutlinedButton(onClick = { onSelect(opt) }) { Text(opt) }
                    }
                }
            }
        }
    }
}

/** Per-tab isolated git status & diff viewer with one-tap rollback. */
@Composable
fun TabDiffDialog(chatId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val slug = ("chat_" + chatId).replace(Regex("[^A-Za-z0-9._-]"), "_")
    val tabDir = "/root/files/tabs/$slug"
    var diffText by remember { mutableStateOf("Loading tab changes…") }
    var busy by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            busy = true
            diffText = withContext(Dispatchers.IO) {
                if (!Linux.installed(context)) "Arin's Linux is not installed yet."
                else {
                    val r = Shell.run(
                        context,
                        "if [ -d '$tabDir/.git' ]; then cd '$tabDir' && echo '=== STATUS ===' && git status -s && echo && echo '=== DIFF ===' && git diff | head -n 300; " +
                            "else echo 'No files or git changes in this tab yet ($tabDir).'; fi",
                        20_000,
                    )
                    r.stdout.trim().ifBlank { "No uncommitted changes in this tab." }
                }
            }
            busy = false
        }
    }

    LaunchedEffect(chatId) { refresh() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tab changes & git diff") },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(diffText, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            withContext(Dispatchers.IO) {
                                Shell.run(context, "[ -d '$tabDir/.git' ] && cd '$tabDir' && git checkout -- . 2>&1 || true", 20_000)
                            }
                            refresh()
                        }
                    },
                ) { Text("Rollback") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

/** Slash-commands & OpenClaude skills manager dialog. */
@Composable
fun SlashCommandsDialog(onRun: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var items by remember { mutableStateOf(SlashCommands.list(context)) }
    var newName by remember { mutableStateOf("") }
    var newPrompt by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Slash commands & skills") },
        text = {
            Column(
                Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items.forEach { (name, body) ->
                    Surface(shape = RoundedCornerShape(10.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("/$name", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            Text(body.take(140), style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { onRun("/$name\n$body"); onDismiss() }) { Text("Run") }
                                TextButton(onClick = { SlashCommands.delete(context, name); items = SlashCommands.list(context) }) { Text("Delete") }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("Add custom command", style = MaterialTheme.typography.labelLarge)
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Name (e.g. patch-apk)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = newPrompt,
                    onValueChange = { newPrompt = it },
                    label = { Text("Instructions") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = newName.isNotBlank() && newPrompt.isNotBlank(),
                    onClick = {
                        SlashCommands.save(context, newName, newPrompt)
                        items = SlashCommands.list(context)
                        newName = ""
                        newPrompt = ""
                    },
                ) { Text("Save command") }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}


/** In-chat search dialog to quickly find and copy any message or code block in this conversation. */
@Composable
fun ChatSearchDialog(
    messages: List<com.arin.data.Message>,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val matches = remember(query, messages) {
        val q = query.trim()
        if (q.isBlank()) messages.takeLast(12).reversed()
        else messages.filter { it.text.contains(q, ignoreCase = true) }.reversed()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Search in this chat") },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search messages or code…") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (matches.isEmpty()) {
                        Text("No matching messages.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        matches.take(20).forEach { m ->
                            Surface(shape = RoundedCornerShape(10.dp), tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        if (m.fromUser) "You" else "Arin",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(m.text.take(220), style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = { onCopy(m.text); onDismiss() }) { Text("Copy") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
