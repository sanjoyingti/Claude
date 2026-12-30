package com.arin.brain

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * What a chat has made: finished apps and files. An app that was built always gets its card with Install and Download under the answer,
 * also when the AI forgot to hand it over. It looks only in the chat's own folder and at the files this chat itself named, never in another chat.
 */
object Made {
    private val APPS = setOf("apk", "aab")
    private val KINDS = APPS + setOf("zip", "pdf", "docx", "xlsx", "pptx", "mp4", "mp3", "wav", "png", "jpg", "gif", "html", "csv", "txt", "glb", "exe", "jar")
    private val SKIP = setOf(".git", ".gradle", ".cache", "node_modules", "intermediates", "attached", "pictures", "sdk", "android-sdk", ".arin", "__pycache__")
    private val NAMED = Regex("""[\w./~+@()-]+\.(?:apk|aab|zip|pdf|docx|xlsx|pptx|mp4|mp3|glb)\b""", RegexOption.IGNORE_CASE)
    private val GIVE = Regex("""\b(give|send|get|download|dowload|donwload|install|deliver|where|share|hand|link|card|save)\b""", RegexOption.IGNORE_CASE)
    private val WORK = Regex("""\b(change|fix|add|make|build|create|update|remove|improve|write|explain|how|why)\b""", RegexOption.IGNORE_CASE)
    private val APP = Regex("""\b(apk|app|application|game|aab)\b""", RegexOption.IGNORE_CASE)
    private val AGAIN = Regex("""\b(it|file|card|download|result)\b""", RegexOption.IGNORE_CASE)

    /** The kinds of file a message asks for. Empty when it asks for none. */
    fun wanted(text: String): Set<String> {
        if (text.length > 400 || !GIVE.containsMatchIn(text)) return emptySet()
        val low = text.lowercase(); val said = KINDS.filter { Regex("\\b$it\\b").containsMatchIn(low) }.toSet()
        return if (said.isNotEmpty()) said else if (APP.containsMatchIn(low) || AGAIN.containsMatchIn(low)) APPS else emptySet()
    }

    /** Finished files of this chat, the newest first. Call it away from the main thread. */
    fun files(c: Chat, kinds: Set<String> = APPS): List<File> {
        val out = LinkedHashMap<String, File>(); fun add(f: File) { if (f.isFile && f.length() > 0 && f.extension.lowercase() in kinds) out.putIfAbsent(runCatching { f.canonicalPath }.getOrDefault(f.path), f) }
        var seen = 0
        val top = Engine.file(c.folder); top.walkTopDown().maxDepth(12).onEnter { it.name !in SKIP || it == top }.takeWhile { ++seen < 60_000 }.forEach(::add)
        // an app is often built in another folder: the chat's own words and steps say where
        val words = c.msgs.toList().takeLast(24).filter { !it.mine }.joinToString("\n") { m -> m.text + "\n" + m.flow.toList().joinToString("\n") { it.text } + "\n" + m.lanes.toList().flatMap { it.steps.toList() }.joinToString("\n") { it.title + "\n" + it.out } }
        NAMED.findAll(words).map { it.value.replaceFirst("~", "/root") }.distinct().toList().takeLast(80).forEach { p -> if ("/attached/" !in p && "/intermediates/" !in p) add(Engine.file(if (p.startsWith("/")) p else c.folder + "/" + p)) }
        val brought = File(top, "attached").listFiles().orEmpty().filter { it.extension.lowercase() in kinds }.map { it.length() }.toSet() // what the owner put in himself is not a result
        val l = out.values.filter { it.length() !in brought }.sortedByDescending { it.lastModified() }
        return l.filterNot { f -> Regex("unsigned|unaligned", RegexOption.IGNORE_CASE).containsMatchIn(f.name) && l.any { it !== f && it.extension == f.extension && it.lastModified() >= f.lastModified() - 600_000 && !Regex("unsigned|unaligned", RegexOption.IGNORE_CASE).containsMatchIn(it.name) } }
    }

    /** Goes to the harness with a message that asks for a file, so that it knows at once what is there. */
    fun hint(c: Chat, text: String): String = runCatching {
        val k = wanted(text); if (k.isEmpty()) return ""
        val l = files(c, k).take(4)
        "\n(Arin: " + (if (l.isEmpty()) "there is no finished ${k.first()} file in this chat yet" else "finished files of this chat, newest first: " + l.joinToString { "${inside(it)} (${bytes(it.length())}, ${ago(it)})" }) +
            ". Hand over the right one with `arin deliver <file>`; if it is missing or older than the last change, build it first. If it cannot be made, say why.)"
    }.getOrDefault("")
    private fun inside(f: File) = f.path.removePrefix(Engine.file("/").path.trimEnd('/')).ifBlank { f.path }
    private fun ago(f: File) = ((System.currentTimeMillis() - f.lastModified()) / 60_000).let { if (it < 60) "$it minutes ago" else if (it < 2880) "${it / 60} hours ago" else "${it / 1440} days ago" }

    /** At the end of a message: apps built during it get their card, and so does what the owner asked for. */
    fun hand(c: Chat, m: Msg, then: () -> Unit) {
        val i = c.msgs.indexOf(m); val ask = c.msgs.take(maxOf(i, 0)).lastOrNull { it.mine }; val since = (ask?.at ?: m.at) - 1000
        bg.launch(Dispatchers.IO) {
            val give = runCatching {
                val t = ask?.text.orEmpty(); val k = wanted(t).takeIf { it.isNotEmpty() && (!WORK.containsMatchIn(t) || Regex("""\b(give|send|download|where)\b.*\b(apk|zip|file)\b""", RegexOption.IGNORE_CASE).containsMatchIn(t)) }.orEmpty(); val have = m.files.toList().map { it.path }.toSet()
                val fresh = files(c).filter { it.lastModified() >= since }.distinctBy { it.name }.take(3)
                val old = if (fresh.isEmpty() && have.isEmpty() && k.isNotEmpty()) files(c, k).take(1) else emptyList()
                (fresh + old).filter { it.path !in have } to old.firstOrNull()?.let { "This is the newest ${it.extension.uppercase()} of this chat, made ${ago(it)}. No newer one was built now." }
            }.getOrDefault(emptyList<File>() to null)
            withContext(Dispatchers.Main) { give.second?.let { m.notes += it }; give.first.forEach { f -> if (m.files.none { it.name == f.name && it.size == f.length() }) m.files += FileIn(f.name, f.path, Out.mime(f), f.length()) }; if (give.first.isNotEmpty()) then() }
        }
    }
}

/** A file the owner gets: its name, and the buttons to install or download it. */
@Composable
fun GivenCard(f: FileIn) {
    if (f.image) return FileCard(f)
    val p = pal; val app = f.name.endsWith(".apk", true); val there = remember(f.path) { File(f.path).isFile }; var busy by remember(f.path) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(p.panel2).padding(14.dp), Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth().tap("Open ${f.name}") { Nav.go("open", f.path) }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Icon24(if (app) Ico.phone else Ico.file, p.accent, 26.dp)
            Column(Modifier.weight(1f)) { T(f.name, 15f, weight = FontWeight.Medium, lines = 2); T(if (there) bytes(f.size) else "This file is no longer there. Ask for it again.", 12.5f, p.muted) }
        }
        if (there) Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
            if (app) Btn("Install", Modifier.weight(1f), icon = Ico.phone) { Out.view(File(f.path)) }
            Btn(if (busy) "Saving" else "Download", Modifier.weight(1f), if (app) Kind.Soft else Kind.Fill, Ico.down, on = !busy) { busy = true; bg.launch(Dispatchers.IO) { val s = runCatching { Out.download(File(f.path)) }.getOrElse { "It could not be saved: ${it.message}" }; onMain { busy = false; Nav.say(s) } } }
        }
    }
}
