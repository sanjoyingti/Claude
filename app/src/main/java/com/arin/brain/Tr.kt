package com.arin.brain

import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The language of the new pages. The words of the app are in assets/brain/words.txt; the owner's own AI translates them once, and the
 * result stays on the phone as a small file that can be changed, shared and brought back. Chats and files are never translated.
 */
object Tr {
    val known = listOf("Assamese", "Bengali", "Hindi", "Marathi", "Tamil", "Telugu", "Kannada", "Malayalam", "Gujarati", "Punjabi", "Odia", "Nepali", "Manipuri", "Bodo", "Urdu", "Arabic", "Chinese", "Japanese", "Korean", "Indonesian", "Vietnamese", "Thai", "Russian", "Turkish", "Spanish", "Portuguese", "French", "German", "Italian", "Polish")
    private val dir get() = File(Prefs.app.filesDir, "brain/lang").apply { mkdirs() }
    var map by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var busy by mutableStateOf("")
    private var stop = false

    fun of(s: String): String = if (map.isEmpty()) s else map[s] ?: s
    fun words(): List<String> = Prefs.app.assets.open("brain/words.txt").bufferedReader().readLines().filter { it.isNotBlank() }
    fun mine(): List<String> = dir.listFiles().orEmpty().filter { it.extension == "json" }.map { it.nameWithoutExtension }.sorted()
    fun file(l: String) = File(dir, l.replace(Regex("[\\\\/:]"), "_") + ".json")
    fun read(l: String): Map<String, String> = runCatching { JSONObject(file(l).readText()).let { j -> j.keys().asSequence().associateWith { j.getString(it) } } }.getOrDefault(emptyMap())
    fun write(l: String, m: Map<String, String>) { file(l).writeText(JSONObject(m).toString(1)); if (Prefs.uiLang == l) map = m }
    fun load() { map = if (Prefs.uiLang.isEmpty()) emptyMap() else read(Prefs.uiLang) }
    fun use(l: String) { Prefs.uiLang = l; load() }
    fun drop(l: String) { file(l).delete(); if (Prefs.uiLang == l) use("") }
    fun halt() { stop = true }

    /** Translates what is still missing, a few dozen texts at a time, so nothing is paid for twice. */
    fun make(l: String) {
        if (busy.isNotEmpty()) return
        stop = false; busy = l
        onMain {
            runCatching {
                val m = LinkedHashMap(read(l)); val all = words(); var left = all.filter { it !in m }
                while (left.isNotEmpty() && !stop) {
                    busy = "$l: ${all.size - left.size} of ${all.size}"
                    val part = left.take(50)
                    val s = Engine.think("Translate these texts of a phone app into $l. Keep names (Arin, Claude Code, Codex, OpenCode, GitHub, Linux, API, MCP, SSH), commands and numbers as they are. Short and natural, as phone apps in that language write.\nAnswer only with a JSON array of ${part.size} strings in the same order.\n" + JSONArray(part), max = 12000)
                    val a = JSONArray(s.substring(s.indexOf('['), s.lastIndexOf(']') + 1))
                    if (a.length() != part.size) throw BrainError("The AI left some texts out. Tap Go on to try again.")
                    part.forEachIndexed { i, w -> m[w] = a.getString(i).ifBlank { w } }
                    withContext(Dispatchers.IO) { file(l).writeText(JSONObject(m as Map<*, *>).toString(1)) }
                    left = left.drop(part.size)
                    if (Prefs.uiLang.isEmpty() || Prefs.uiLang == l) { Prefs.uiLang = l; map = HashMap(m) }
                }
            }.onFailure { Nav.say(it.message ?: "The translation stopped") }
            busy = ""
        }
    }
}
