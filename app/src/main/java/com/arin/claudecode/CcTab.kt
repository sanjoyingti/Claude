package com.arin.claudecode

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.arin.chat.ChatViewModel
import com.arin.data.Message

/**
 * One Claude Code tab (owner's request, 2026-12-11: several Claude Code tabs, strictly isolated from each other).
 * Everything a tab has is its own: its conversation, its live reply and steps, its attachments, its running task and
 * Stop, its model, its REA switch, its AI helper switch, its memory scope, its "What Arin is doing" lines, and in Arin's
 * Linux its own output, home (Claude Code sessions), working folder, tool secret and bridge port (see ClaudeCode.tabPaths).
 * Shared by all tabs on purpose: the Claude sign-in / Custom API set up in Settings, and the installed Claude Code.
 */
class CcTab(val id: String, name: String, model: String = "", rea: Boolean = false, val port: Int = 0) {
    var name by mutableStateOf(name)
    val messages = mutableStateListOf<Message>()
    var liveText by mutableStateOf("")
    var liveThinking by mutableStateOf("")
    val liveCommands = mutableStateListOf<com.arin.data.CommandRun>()
    private var statusNow by mutableStateOf<String?>(null)
    /** What this tab's Claude Code is doing; every step also goes into this tab's own "What Arin is doing" lines. */
    var status: String?
        get() = statusNow
        set(v) { statusNow = v; if (v != null) com.arin.selffix.Activity.log(key, v) }
    /** Files Claude Code delivered with Arin's deliver_file tool this turn (listed under this tab's reply). */
    val delivered = java.util.Collections.synchronizedList(mutableListOf<String>())
    val liveMedia = java.util.concurrent.CopyOnWriteArrayList<com.arin.data.MediaItem>()
    var running by mutableStateOf(false)
    @Volatile var job: kotlinx.coroutines.Job? = null
    val pending = mutableStateListOf<ChatViewModel.CcFile>()
    var attaching by mutableStateOf(false)
    @Volatile var steerPending = false
    @Volatile var stopRequested = false
    @Volatile var consult: String? = null
    @Volatile var lastFailure: String? = null
    @Volatile var helperFixes = 0
    /** "" = the model chosen in Settings (tab 1 always uses that one, as before). */
    var model by mutableStateOf(model)
    /**
     * This tab's own API (tabs 2+; owner's request, 2026-12-11): "pro" = the Claude login, "custom" = a Custom API with
     * its own kind/URL/models/name. Its key is kept in Arin's secrets under this tab's id, never in another tab.
     * Tab 1 keeps using Settings → Claude Code, as before.
     */
    var backend by mutableStateOf("")
    var apiKind by mutableStateOf("")
    var apiBase by mutableStateOf("")
    var apiName by mutableStateOf("")
    var apiModels by mutableStateOf<List<String>>(emptyList())
    var connecting by mutableStateOf(false)
    var connectError by mutableStateOf<String?>(null)
    /** REA for this tab (tab 1 keeps its saved switch). */
    var rea by mutableStateOf(rea)
    @Volatile var loaded = false

    val first: Boolean get() = id == FIRST
    /** Its place in Arin's Linux: "" = tab 1's original files. */
    val engine: String get() = if (first) "" else id
    /** Its key for the activity lines, the AI helper switch and memory: tab 1 keeps "claude-code". */
    val key: String get() = if (first) "claude-code" else "claude-code:$id"

    companion object {
        const val FIRST = "1"
        /** Bridge ports for tabs 2+ (tab 1 keeps 8787; the chat tabs' bridges use 8800–8949). */
        const val PORT_FROM = 8955
        const val PORT_TO = 8999
    }
}
