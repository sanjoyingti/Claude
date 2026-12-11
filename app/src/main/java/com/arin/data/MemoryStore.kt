package com.arin.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Something Arin has learned about the person, kept only on this phone.
 *
 * Tab isolation (owner's strict rule, 2026-12-01): what a model saves in a chat belongs to THAT chat ([chat]) and is
 * never shown in another tab. Only facts the owner types in Settings → Memory ([owner]) go to every chat. Memories saved
 * before this rule (no chat, not the owner's) still go everywhere only when they read like a lasting fact about the
 * person — anything about an app, a build, a project, a file or a task stays out of every chat.
 */
@Serializable
data class Memory(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val added: Long = System.currentTimeMillis(),
    /** The chat it was saved in ("" = not tied to a chat). */
    val chat: String = "",
    /** Typed by the owner in Settings → Memory: shared with every chat. */
    val owner: Boolean = false,
) {
    /** Whether a model working in [chatId] may see it. */
    fun visibleIn(chatId: String): Boolean = owner || chat == chatId || (chat.isEmpty() && !taskLike.containsMatchIn(text))

    companion object {
        private val taskLike = Regex("""(?i)\b(app|apps|apk|build|built|building|project|repo|github|code|coding|file|files|folder|zip|task|working on|feature|screen|bug|error|fix|install|rea|website|site|chat|tab)\b""")
    }
}

class MemoryStore(context: Context) {
    private val file = File(context.filesDir, "memory.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** Kept small so it doesn't crowd out the conversation. */
    private val maxItems = 200

    @Synchronized
    fun list(): List<Memory> = runCatching { json.decodeFromString<List<Memory>>(file.readText()) }.getOrDefault(emptyList())

    /** Adds [text] unless an item with the same wording is already there. Returns true if added. */
    @Synchronized
    fun add(text: String, chat: String = "", owner: Boolean = false): Boolean {
        val clean = text.trim().removeSuffix(".").trim()
        if (clean.length < 3 || clean.length > 300) return false
        val items = list()
        if (items.any { it.text.equals(clean, ignoreCase = true) && it.chat == chat && it.owner == owner }) return false
        write((items + Memory(text = clean, chat = chat, owner = owner)).takeLast(maxItems))
        return true
    }

    @Synchronized
    fun remove(id: String) = write(list().filterNot { it.id == id })

    @Synchronized
    fun clear() { file.delete() }

    private fun write(items: List<Memory>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(items))
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}
