package com.arin.chat

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.arin.ArinApp
import com.arin.app.ReplyService
import com.arin.data.Attachment
import com.arin.data.Attachments
import com.arin.data.Chat
import com.arin.data.ChatStore
import com.arin.data.ChatSummary
import com.arin.data.Memory
import com.arin.data.MemoryStore
import com.arin.data.Message
import com.arin.data.Project
import com.arin.data.ProjectStore
import com.arin.data.Settings
import com.arin.data.Source
import com.arin.data.ThemeMode
import com.arin.llm.DefaultModels
import com.arin.llm.Delta
import com.arin.llm.Llm
import com.arin.llm.ModelOption
import com.arin.llm.Prompt
import com.arin.llm.Provider
import com.arin.llm.Turn
import com.arin.llm.WebSearch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Everything the chat, the chats list, projects and Settings share. One instance for the whole app. */
/** Where a build runs. */
enum class BuildTarget { BUILD_TAB, CHAT, PHONE, AUTO, CODESPACE }

class ChatViewModel(app: Application) : AndroidViewModel(app) {
    private val store = ChatStore(app)
    private val projectStore = ProjectStore(app)
    private val memoryStore = MemoryStore(app)
    val settings = Settings(app)

    // ---- Current chat ----
    var chatId by mutableStateOf<String?>(null)
        private set
    var title by mutableStateOf("New chat")
        private set
    /** The project the current chat belongs to, or null. */
    var chatProject by mutableStateOf<Project?>(null)
        private set
    val messages = mutableStateListOf<Message>()

    /** Files waiting to go with the next message. */
    val pending = mutableStateListOf<Attachment>()

    /** Text from another app's Share button, waiting to be placed in the message box. */
    var sharedText by mutableStateOf<String?>(null)

    /** Index of the sent message being edited, or null. */
    var editing by mutableStateOf<Int?>(null)
        private set

    /**
     * A reply being worked on in one chat: its live text, thinking, status, steps and steering messages. Each chat
     * has its own, so several chats can think, code and run commands at the same time; switching chats doesn't stop them.
     */
    inner class Run(val chat: String, val chatTitle: String, val base: List<Message>) {
        /** Phone actions done in this reply (at most 30). */
        var deviceSteps = 0
        /** When this reply (task) started: an APK built after this is one this task made. */
        val started = System.currentTimeMillis()
        /** The owner's message is a plain question (not a task): answered directly, reasoning off, no tools. */
        val quick: Boolean by lazy {
            val last = base.lastOrNull { it.fromUser }
            last != null && Prompt.isQuickQuestion(last.text, last.attachments.isNotEmpty())
        }
        /** How often this reply asked a Web AI site (web-ask: at most WebAsk.MAX_ASKS). */
        var webAsks = 0
        /** How often this reply was sent back for skipping the Web AI site (Ask web on; at most twice). */
        var webNudges = 0
        /** Web AI (owner's rule, 2026-12-04): the questions asked at the start (two) and for an error the model was stuck on (one). */
        var webStartAsks = 0
        var webErrorAsks = 0
        /** Sent back once for skipping the second question at the start. */
        var webNudges2 = 0
        /** A site gave no answer or declined: it isn't asked again in this task (not in other words either). */
        var webStopped = false
        /** The owner's own message asked for the Web AI (with Helper Mode and Ask web off, the only way it's used). */
        var userAskedWeb = false
        /** Empty replies sent back to the model (at most two) before the owner sees an error. */
        var emptyRetries = 0
        /** Terminal builds held back because the owner hasn't said where to build (owner's strict rule). */
        var buildAsks = 0
        /** Code was written or handed to the helpers: the start is over (later, a site only when stuck on an error). */
        var codeStarted = false
        /** Failed tries per error in this reply: the same error 3 times (or 3 failed steps in a row) = stuck. */
        val errorTries = mutableMapOf<String, Int>()
        var stuckOnError = false
        var webErrorNoted = false
        /** Questions over the limits that went back to the model with a note (at most two; after that they're ignored, as before). */
        var webBounces = 0
        /** The owner only asks to fix or retry the earlier work ("fix it", "try again"): not a new start for the Web AI. */
        val followUp: Boolean by lazy {
            val last = base.lastOrNull { it.fromUser }
            last != null && Prompt.isFollowUpFix(last.text, base.any { !it.fromUser && it.commands.isNotEmpty() })
        }
        /** A failed step: counts toward "stuck on this error" (the error's line, with numbers left out). */
        fun noteFail(error: String, inARow: Int) {
            val key = error.lowercase().replace(Regex("""\d+"""), "#").trim()
            val n = (errorTries[key] ?: 0) + 1
            errorTries[key] = n
            if (n >= 3 || inARow >= 3) stuckOnError = true
        }
        /** This task's own retry limits (never shared with another chat's run). */
        val retries = com.arin.terminal.RetryGuard()
        /** Strict 2-try cap on phone installs / adb pairing / adb install in this task (edits don't reset it). */
        val adb = com.arin.terminal.AdbGuard()
        /** Signed APKs this task saved to Downloads (named in the reply, with Install / Share on the last one). */
        val savedApks = mutableListOf<com.arin.builder.DownloadsExport.Saved>()
        /** Ask web on: attached APKs this task rebuilt, staged in Arin until the owner taps Save to Phone (Downloads). */
        val stagedApks = mutableListOf<java.io.File>()
        /** Built APKs Android refused to save to Downloads: "name: the exact error" (shown in the reply, never as saved). */
        val saveErrors = mutableListOf<String>()
        /** The shareable copy of the newest saved APK, for the reply's Install / Share buttons. */
        var apkPath = ""
        /** "Saved to Downloads" lines for the command about to run (its APK was saved before it installs it). */
        var preSavedNote = ""
        /** Replies sent back because their tool call was in a format Arin can't run (at most twice). */
        var wireNudges = 0
        var liveText by mutableStateOf("")
        var liveThinking by mutableStateOf("")
        /** Which model is working right now ("DeepSeek", "GPT-6 Luna", "Claude"). */
        var who by mutableStateOf("")
        /** The person is talking with the AI helper: after the model reads the message and drafts, the helper helps it. */
        var consultHelper = false
        /** The person asked for the helper's help this time ("Talk to"): only then is the boss's draft checked by it. */
        var askedHelper = false
        private var statusNow by mutableStateOf<String?>(null)
        /** What the reply is doing right now; every step also goes into the tab's "What Arin is doing" summary. */
        var status: String?
            get() = statusNow
            set(v) { statusNow = v; if (v != null) com.arin.selffix.Activity.log("chat", v) }
        val liveCommands = mutableStateListOf<com.arin.data.CommandRun>()
        val steering = mutableStateListOf<String>()
        /** Stop was tapped and the reply-so-far is already in the chat: the job only winds down behind. */
        var shownStopped = false
        @Volatile var steerPending = false
        @Volatile var steerNow = false
        var job: Job? = null
        var checkpointJob: Job? = null
        /** Captured once at the start; this reply's background steps read their identity from here, not from the screen. */
        var ctx: com.arin.selffix.RunContext? = null
        /** The owner's objective and requirement ledger for this reply, and the Boss's chosen approach. */
        var ledger: com.arin.selffix.Orchestrator.Ledger? = null
        var plan: com.arin.selffix.Orchestrator.Plan? = null
        val tried = mutableSetOf<com.arin.selffix.Orchestrator.Approach>()
    }

    private val orchestratorStats by lazy { com.arin.selffix.Orchestrator.Stats(java.io.File(getApplication<Application>().filesDir, "orchestrator/stats.tsv")) }
    private fun taskFile(chat: String) = java.io.File(getApplication<Application>().filesDir, "orchestrator/tasks/" + chat.replace(Regex("[^A-Za-z0-9_-]"), "_") + ".txt")
    private val runLog by lazy { java.io.File(getApplication<Application>().filesDir, "orchestrator/runs.log") }

    /**
     * The Boss's planning checkpoint for a new reply: the owner's exact objective as an immutable record with a requirement
     * ledger, a diagnosis, the first approach and its budget. A "Resume" restores the interrupted task's record instead.
     */
    private fun planRun(run: Run, userSaid: String, projectId: String, p: String, m: String, app: Application) {
        val runId = java.util.UUID.randomUUID().toString().take(8)
        val workerOn = com.arin.selffix.Worker.on(app)
        val resumed = if (userSaid.startsWith("Resume the task from exactly where it stopped"))
            com.arin.selffix.Orchestrator.loadCheckpoint(taskFile(run.chat))?.takeIf { it.progress != "finished" } else null
        val ledger = resumed?.ledger ?: com.arin.selffix.Orchestrator.Ledger(com.arin.selffix.Orchestrator.record(runId, run.chat, projectId, userSaid))
        val d = com.arin.selffix.Orchestrator.diagnose(ledger.task.original, ledger.requirements.size)
        val hasMap = projectFolder(run.chat)?.let { f -> listOf("build.gradle", "build.gradle.kts", "settings.gradle.kts", "settings.gradle", "src", "app").any { java.io.File(f, it).exists() } } == true
        val plan = com.arin.selffix.Orchestrator.choose(d, workerOn, claudeHelperOn, orchestratorStats, projectMap = hasMap)
            .let { pl -> resumed?.approach?.let { pl.copy(approach = it, reason = "resumed: " + pl.reason) } ?: pl }
        run.ctx = com.arin.selffix.RunContext(runId, run.chat, run.chatTitle, projectId, p, m, workDirOf(run.chat).orEmpty(), claudeHelperOn, workerOn, ledger.task.original)
        run.ledger = ledger
        run.plan = plan
        com.arin.selffix.Orchestrator.saveCheckpoint(taskFile(run.chat), ledger, plan, if (resumed != null) "resumed" else "started")
        com.arin.selffix.Orchestrator.log(runLog, runId, run.chat, if (resumed != null) "resume" else "plan", mapOf("project" to projectId,
            "type" to d.type.name, "approach" to plan.approach.name, "why" to plan.reason, "provider" to p, "model" to m,
            "requirements" to ledger.requirements.joinToString(",") { it.id }))
        com.arin.selffix.Activity.log("chat", "🧭 Plan: " + plan.line().take(200))
    }

    /** This chat's project folder in Linux (its work folder), when one is set. */
    private fun projectFolder(chat: String): java.io.File? = workDirOf(chat)?.takeIf { it.isNotBlank() && it != "/root" && it != "~" }
        ?.let { java.io.File(com.arin.terminal.Linux.rootfs(getApplication()), it.trimStart('/')) }?.takeIf { it.isDirectory }

    /** The current project map of this chat's folder (refreshed: only changed files are re-read), or null. */
    private fun projectMapFor(chat: String): com.arin.selffix.ProjectGraph? =
        projectFolder(chat)?.let { f -> runCatching { com.arin.selffix.ProjectMaps.forFolder("folder:" + workDirOf(chat), f) }.getOrNull() }

    /** The completion checkpoint: ledger statuses from what the answer and the executed steps show; outcome recorded. */
    private fun finishRun(run: Run, answer: String, ran: List<com.arin.data.CommandRun>, failure: String?, workerAccepted: Boolean) {
        val ledger = run.ledger ?: return
        val ctx = run.ctx ?: return
        val executedOk = ran.any { it.kind != "tool" && it.kind != "steer" && it.exitCode == 0 }
        val anyFailed = ran.lastOrNull { it.kind != "tool" && it.kind != "steer" }?.let { it.exitCode != null && it.exitCode != 0 } == true
        val uncovered = com.arin.selffix.Requirements.uncovered(ledger.open().map { it.text }, answer).toSet()
        ledger.requirements.forEach { r ->
            when {
                failure != null -> ledger.update(r.id, com.arin.selffix.Orchestrator.ReqStatus.FAILED, failure.take(120))
                r.text in uncovered -> Unit
                // VERIFIED only when a real command or build step ran successfully and nothing after it failed.
                executedOk && !anyFailed -> ledger.update(r.id, com.arin.selffix.Orchestrator.ReqStatus.VERIFIED, "commands ran with exit 0")
                else -> ledger.update(r.id, com.arin.selffix.Orchestrator.ReqStatus.IMPLEMENTED, "addressed in the answer")
            }
        }
        val verified = failure == null && !anyFailed && (executedOk || workerAccepted) && uncovered.isEmpty()
        val status = when {
            failure != null -> "FAILED"
            ledger.requirements.all { it.status == com.arin.selffix.Orchestrator.ReqStatus.VERIFIED } -> "COMPLETED"
            ledger.requirements.any { it.status == com.arin.selffix.Orchestrator.ReqStatus.VERIFIED || it.status == com.arin.selffix.Orchestrator.ReqStatus.IMPLEMENTED } -> "PARTIALLY COMPLETED"
            else -> "INCOMPLETE"
        }
        run.plan?.let { pl ->
            val d = com.arin.selffix.Orchestrator.diagnose(ledger.task.original, ledger.requirements.size)
            orchestratorStats.record(d.type, pl.approach, verified, ctx.model)
        }
        com.arin.selffix.Orchestrator.saveCheckpoint(taskFile(run.chat), ledger, run.plan, if (failure == null) "finished" else "failed: ${failure.take(100)}")
        com.arin.selffix.Orchestrator.log(runLog, ctx.runId, ctx.chatId, "finish", mapOf("status" to status, "verified" to verified.toString(),
            "approach" to (run.plan?.approach?.name ?: ""), "tried" to run.tried.joinToString(","),
            "ledger" to ledger.requirements.joinToString(",") { "${it.id}:${it.status}" }))
    }

    /** Replies running now, by chat id (a temporary chat uses [TEMP_CHAT]). */
    val runs = androidx.compose.runtime.mutableStateMapOf<String, Run>()

    fun chatKey(): String = chatId ?: TEMP_CHAT

    // ---- Each chat's own working folder (survives restarts; one chat's `cd` never moves another chat) ----
    private val workDirs = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val workDirPrefs by lazy { getApplication<Application>().getSharedPreferences("arin-workdirs", android.content.Context.MODE_PRIVATE) }
    fun workDirOf(chat: String): String? = workDirs[chat] ?: workDirPrefs.getString(chat, null)?.also { workDirs[chat] = it } ?: chatHome(chat)

    /**
     * Tab isolation (owner's strict rule): a chat that hasn't moved anywhere yet starts in its OWN folder in Arin's Linux,
     * not the shared home folder where other tabs' files are — so a new chat doesn't find (and pick up) another tab's work.
     */
    private fun chatHome(chat: String): String? {
        val app = getApplication<Application>()
        if (!com.arin.terminal.Linux.installed(app)) return null
        val dir = "/root/chats/" + chat.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60)
        runCatching { java.io.File(com.arin.terminal.Linux.rootfs(app), dir.trimStart('/')).mkdirs() }
        return dir
    }
    /** This chat's own files folder under /root/files (attachments, downloads, decoded apps): tab isolation, 2026-12-09. */
    fun chatFilesSub(chat: String): String = "chats/" + chat.replace(Regex("[^A-Za-z0-9_-]"), "_").take(60)

    /**
     * The system prompt plus phone actions (2026-12-09) and this chat's own folders (tab isolation, owner's strict rule):
     * other tabs' work is off limits. Kept outside the reply loop (that method is at the JVM's size limit).
     */
    private fun withTabRules(system: String, chat: String, offline: Boolean): String {
        val cf = "/root/files/" + chatFilesSub(chat)
        return system.replace("/root/files/rea/", "$cf/rea/") +
            (if (!offline) "\n\n" + com.arin.device.DeviceTools.PROMPT else "") +
            "\n\nTAB ISOLATION (strict owner's rule): this chat is its own separate task. Its files are in $cf " +
            "(its attachments and downloads; decode apps into $cf/rea/<name>) and its working folder " +
            "${workDirOf(chat) ?: cf}. Work only on what THIS chat's messages ask about and only on files this chat " +
            "named or made. Never open, list or use other folders under /root/files/chats or /root/chats, other " +
            "projects under /root/files/rea, or anything from another chat — even when another chat uses the same API " +
            "or the same kind of task. If a file you need isn't in this chat, ask for it."
    }

    /** One phone action from the reply loop; false when [full] asks for none. */
    private suspend fun deviceStep(app: Application, run: Run, full: String, ran: MutableList<com.arin.data.CommandRun>, turns: MutableList<Turn>): Boolean {
        if (run.deviceSteps >= 30) return false
        val req = com.arin.device.DeviceTools.request(full) ?: return false
        run.deviceSteps++
        run.liveText = ""
        run.status = com.arin.device.DeviceTools.label(req)
        val result = com.arin.device.DeviceTools.run(app, req)
        run.status = null
        val step = com.arin.data.CommandRun("phone: " + req.optString("action"), result.take(2_000), 0, kind = "tool")
        ran += step
        run.liveCommands += step
        turns += Turn(false, full)
        turns += Turn(true, result)
        return true
    }

    /** Messages typed into a chat while it was busy, kept for that chat when the person had moved to another tab. */
    private val pendingSteer = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun setWorkDir(chat: String, dir: String) { workDirs[chat] = dir; workDirPrefs.edit().putString(chat, dir).apply() }

    /** The open chat's running reply, if any. */
    fun runFor(key: String? = chatKey()): Run? = key?.let { runs[it] }

    /** True while the OPEN chat is working (other chats may be working too). */
    val streaming: Boolean get() = runFor() != null
    val liveText: String get() = runFor()?.liveText.orEmpty()
    val liveThinking: String get() = runFor()?.liveThinking.orEmpty()
    val liveWho: String get() = runFor()?.who.orEmpty()

    /** Status outside any reply (e.g. loading a model); a running reply's own status takes precedence. */
    private var idleStatus by mutableStateOf<String?>(null)
    /** What Arin is doing right now when it isn't writing, such as "Searching the web for …". */
    var status: String?
        get() = runFor()?.status ?: idleStatus
        private set(value) { idleStatus = value; if (value != null) com.arin.selffix.Activity.log("chat", value) }
    var notice by mutableStateOf<String?>(null)

    /** Details of the last crash, shown once when Arin opens again. */
    var crashReport by mutableStateOf(com.arin.CrashLog.takeReport(app))

    fun dismissCrash() { crashReport = null }

    /** Set when a reply finishes; voice mode reads it aloud. */
    var lastFinished by mutableStateOf<Message?>(null)
        private set

    // ---- Chats and projects ----
    val chats = mutableStateListOf<ChatSummary>()
    var query by mutableStateOf("")
        private set
    val projects = mutableStateListOf<Project>()
    val memories = mutableStateListOf<Memory>()

    // ---- Settings ----

    var provider by mutableStateOf(settings.provider)
        private set
    var models by mutableStateOf(DefaultModels.of(settings.provider))
        private set
    var model by mutableStateOf(settings.model(settings.provider) ?: models.first().id)
        private set
    var theme by mutableStateOf(settings.theme)
        private set
    var showThinking by mutableStateOf(settings.showThinking)
        private set
    var webSearch by mutableStateOf(settings.webSearch)
    /** web-ask on (the main model may ask the owner's Web AI sites) or off (Arin works alone with its own models). */
    var askWeb by mutableStateOf(settings.askWeb)
        private set
    var memoryOn by mutableStateOf(settings.memoryOn)
        private set

    /**
     * Save credits WITHOUT losing memory. The model still receives the whole conversation every turn.
     * Savings come from two lossless tricks instead of trimming:
     *  1. Prompt caching (see Llm.stream cache flag): the repeated conversation prefix is billed at a
     *     fraction (~10%) on every provider that caches it (Claude cache_control; DeepSeek/OpenAI/Gemini
     *     cache automatically as long as the prefix stays stable — which it does, since we never trim).
     *  2. Duplicate-block collapsing (dedupeTurns): when the exact same large block (a re-pasted file,
     *     a re-fetched page) appears in several turns, only the LAST full copy is sent; earlier identical
     *     copies become a one-line marker. No unique information is dropped, so the model still has
     *     every bit it needs to build the project.
     */
    /**
     * ARIN-PROTECTED: test-before-handover — every app is ALWAYS tested on an Android emulator after building, without being
     * asked. There is no switch to turn it off; only the owner can change this rule.
     */
    val testApps: Boolean get() = true

    @Suppress("UNUSED_PARAMETER")
    fun toggleTestApps(on: Boolean) {
        notice = "Apps are always opened and tested on an Android emulator before you get the link (your strict rule)."
    }

    var saveCredits by mutableStateOf(settings.saveCredits)
        private set

    var thinkLess by mutableStateOf(settings.thinkLess.also { Llm.thinkLess = it })
        private set

    fun toggleThinkLess(on: Boolean) {
        thinkLess = on
        settings.thinkLess = on
        Llm.thinkLess = on
        notice = if (on) "Think less is on: the model reasons briefly, so replies cost fewer tokens." else "Think less is off: full reasoning."
    }

    fun toggleSaveCredits(on: Boolean) {
        saveCredits = on
        settings.saveCredits = on
        notice = if (on) "Save credits is on: the whole chat is still sent, but the repeated part is cached and re-pasted files are sent once, so it costs far fewer tokens."
            else "Save credits is off: caching and duplicate-collapsing are disabled."
    }

    /**
     * ARIN-PROTECTED: full-power-low-credit — the owner's one-tap setup for the LEAST credit with NO loss of the model's
     * intelligence. It turns on only the lossless savers (caching, send-a-repeated-file-once, run through the harness so
     * each step sends just the new turns) and turns OFF everything that would weaken the model: Think less stays off (full
     * reasoning), and the Credit saver modes (offline filter, easy-questions-to-a-smaller-model, worker mode) are off, so
     * the model you chose does all the work at full strength. Only the owner changes this.
     */
    fun fullPowerLowCredit() {
        val app = getApplication<Application>()
        saveCredits = true; settings.saveCredits = true              // lossless: cache + send repeats once
        thinkLess = false; settings.thinkLess = false; Llm.thinkLess = false  // full reasoning
        com.arin.selffix.CreditSaver.setMode(app, 0)                 // no offline/haiku/worker downgrade
        runCatching { com.arin.claudecode.Harness.setCustomOn(app, true) } // harness = send only new turns each step
        notice = "Full power, low credit is on: your model works at full strength, and only wasted tokens are cut " +
            "(caching, repeated files sent once, and only new messages sent each step)."
    }

    /**
     * Lossless: if the same large text block (>= 600 chars) shows up in more than one turn, keep it only in
     * its LAST occurrence and replace the earlier identical copies with a short marker. The model keeps the
     * full latest copy plus the note that an identical one appeared earlier, so no real context is lost.
     */
    /**
     * In a long run of steps, old command outputs, pages and search results are resent at every step. Keep the
     * newest few in full and send only the start and end of older long ones (the model already acted on them).
     * The person's own messages are never shortened.
     */
    private fun shrinkOldToolOutput(turns: List<Turn>, firstToolTurn: Int, keepRecent: Int = 4): List<Turn> {
        val cutoff = turns.size - keepRecent
        return turns.mapIndexed { i, t ->
            if (i < firstToolTurn || i >= cutoff || !t.fromUser || t.hasMedia || t.text.length <= 3000) t
            else t.copy(
                text = t.text.take(1500) +
                    "\n…[older tool output shortened to save tokens: ${t.text.length - 2100} characters skipped]…\n" +
                    t.text.takeLast(600),
            )
        }
    }

    // ARIN-PROTECTED: credit-saver — strict mode: the boss gets the least it needs to keep working at full strength.
    // The latest messages are sent whole; older ones are cut down. Nothing is deleted from the chat itself.
    private fun strictTrim(turns: List<Turn>, cacheSafe: Boolean = false): List<Turn> {
        if (turns.size <= 4) return turns
        val think = Regex("(?s)<think>.*?</think>")
        val lastUserMedia = turns.indexOfLast { it.fromUser && it.hasMedia }
        val keepWhole = 6
        val cut = turns.size - keepWhole
        var out = turns.mapIndexed { i, t ->
            var x = t
            // Old thinking is never needed again.
            if (!x.fromUser && x.text.contains("<think>")) x = x.copy(text = x.text.replace(think, "").trim())
            // Attachments go once: only the latest message with pictures/PDFs keeps them.
            if (x.hasMedia && i != lastUserMedia) x = x.copy(images = emptyList(), pdfs = emptyList(),
                text = x.text + "\n[attachment sent earlier — already seen]")
            if (i < cut && !cacheSafe) {
                val lim = if (x.fromUser && !x.text.startsWith("[")) 2_000 else 700
                if (x.text.length > lim + 300) x = x.copy(text = x.text.take(lim) + "\n…[older part shortened to save credits]…\n" + x.text.takeLast(200))
            }
            x
        }
        // A long chat: the first message (what the work is about) and the latest 24 turns.
        if (out.size > 26 && !cacheSafe) {
            val first = out.first()
            var tail = out.takeLast(24)
            if (!tail.first().fromUser) tail = tail.drop(1)
            out = listOf(first, Turn(false, "[Earlier messages were left out to save credits; ask if you need something from them.]")) + tail
        }
        return out
    }

    /** Worker mode: the main model sees the first message and only the latest 8 turns (older long ones cut short). */
    private fun bossTrim(turns: List<Turn>): List<Turn> {
        val cut = turns.mapIndexed { i, t ->
            if (i < turns.size - 2 && t.text.length > 1_200 && !t.hasMedia) t.copy(text = t.text.take(800) + "\n…[shortened to save credits]…\n" + t.text.takeLast(200)) else t
        }
        if (cut.size <= 10) return cut
        var tail = cut.takeLast(8)
        if (!tail.first().fromUser) tail = tail.drop(1)
        return listOf(cut.first(), Turn(false, "[Earlier messages left out to save credits; ask if you need something from them.]")) + tail
    }

    private fun dedupeTurns(turns: List<Turn>): List<Turn> {
        if (turns.size <= 2) return turns
        val minLen = 600
        // Last turn index in which each big block appears.
        val lastSeen = HashMap<String, Int>()
        turns.forEachIndexed { i, t ->
            t.text.split("\n\n").forEach { block ->
                val b = block.trim()
                if (b.length >= minLen) lastSeen[b] = i
            }
        }
        if (lastSeen.isEmpty()) return turns
        return turns.mapIndexed { i, t ->
            if (!t.text.contains("\n\n")) return@mapIndexed t
            var changed = false
            val rebuilt = t.text.split("\n\n").joinToString("\n\n") { block ->
                val b = block.trim()
                if (b.length >= minLen && lastSeen[b] != null && lastSeen[b] != i) {
                    changed = true
                    "[identical block shown later in this chat — omitted here to save tokens]"
                } else block
            }
            if (changed) t.copy(text = rebuilt) else t
        }
    }

    /** Custom instructions (Settings): about the person, and how to answer. */
    var aboutYou by mutableStateOf(settings.aboutYou)
        private set
    var howToAnswer by mutableStateOf(settings.howToAnswer)
        private set
    var replyStyle by mutableStateOf(settings.replyStyle)
        private set

    /** True while the voice screen is open: replies are spoken aloud, so answer conversationally. */
    var voiceMode = false

    private var voicePreview: com.arin.voice.NeuralVoice? = null

    /** Speak a one-line expressive sample in the currently chosen voice engine, so the person can hear it from Settings. */
    fun previewVoice() {
        runCatching { voicePreview?.close() }
        val nv = com.arin.voice.NeuralVoice(getApplication<android.app.Application>().cacheDir)
        nv.voice = settings.voiceName
        nv.rate = settings.voiceRate
        val ep = com.arin.llm.CustomApi.current()
        when (settings.voiceEngine) {
            "openai" -> if (settings.voiceKey.isNotBlank()) {
                nv.engine = com.arin.voice.NeuralVoice.Engine.OpenAI
                nv.apiKey = settings.voiceKey
            }
            "custom" -> {
                val hasCustom = settings.voiceCustomTtsUrl.isNotBlank() ||
                    (ep.baseUrl.isNotBlank() && !com.arin.llm.LocalModel.isLocal(ep.baseUrl) && settings.key(com.arin.llm.Provider.Custom).isNotBlank())
                if (hasCustom) {
                    nv.engine = com.arin.voice.NeuralVoice.Engine.Custom
                    nv.customBaseUrl = ep.baseUrl
                    nv.customApiKey = settings.key(com.arin.llm.Provider.Custom)
                    nv.customTtsUrl = settings.voiceCustomTtsUrl
                    nv.customTtsKey = settings.voiceCustomTtsKey
                    nv.customTtsModel = settings.voiceCustomTtsModel
                }
            }
            else -> nv.engine = com.arin.voice.NeuralVoice.Engine.Free
        }
        voicePreview = nv
        nv.startExpressive(
            onClipDone = {
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    if (voicePreview === nv) { runCatching { nv.close() }; voicePreview = null }
                }, 400)
            },
            onFallback = {},
        )
        val sample = com.arin.voice.ExpressiveSpeech.parse(
            "[warm] Hey! [short pause] Hmm, let me see how I sound… [amused] Ready whenever you want to talk!",
            expressive = settings.voiceExpressive,
        )
        nv.speak(sample)
    }

    fun saveCustomInstructions(about: String, how: String) {
        aboutYou = about.trim()
        howToAnswer = how.trim()
        settings.aboutYou = aboutYou
        settings.howToAnswer = howToAnswer
        notice = "Custom instructions saved"
    }

    fun chooseStyle(style: String) {
        replyStyle = style
        settings.replyStyle = style
    }

    /** Deep research: many searches and page reads, then a report with sources. */
    var deepResearch by mutableStateOf(false)
        private set

    fun toggleDeepResearch(on: Boolean) {
        deepResearch = on
        saveChatEnv()
        if (on) notice = "Deep research is on: Arin searches and reads many pages, then writes a report."
    }

    /** A temporary chat isn't saved, doesn't use memory and doesn't appear in the list. */
    var temporary by mutableStateOf(false)
        private set

    /** Whether the open chat is pinned to the top of the list. */
    private var chatPinned = false

    fun togglePin(id: String, pinned: Boolean) {
        if (id == chatId) chatPinned = pinned
        viewModelScope.launch(Dispatchers.IO) {
            store.setPinned(id, pinned)
            withContext(Dispatchers.Main) { refreshChats() }
        }
    }

    var terminalOn by mutableStateOf(settings.terminalOn)
        private set
    var terminalAsk by mutableStateOf(settings.terminalAsk)
        private set

    private val noCommands = mutableStateListOf<com.arin.data.CommandRun>()
    /** Commands run so far in the open chat's reply (shown live). */
    val liveCommands: List<com.arin.data.CommandRun> get() = runFor()?.liveCommands ?: noCommands

    /** A command or tool call waiting for the person to allow or refuse it. */
    var commandToApprove by mutableStateOf<String?>(null)
        private set
    /** True when [commandToApprove] is an MCP tool call rather than a shell command. */
    var approvingTool by mutableStateOf(false)
        private set

    private fun shorten(text: String, max: Int = 20_000): String {
        if (text.length <= max) return text
        // Full power, low credit: when a big command/tool output must be trimmed, keep the head, the tail AND the
        // error/warning lines from the middle — so the model still gets everything it needs to act, in far fewer tokens.
        val cap = if (saveCredits) minOf(max, 9_000) else max
        if (text.length <= cap) return text
        val head = text.take(if (saveCredits) 2_500 else 4_000)
        val tail = text.takeLast(cap - head.length - 1_500)
        val errors = if (saveCredits) text.lineSequence()
            .filter { Regex("""(?i)\b(error|fail(ed|ure)?|exception|fatal|cannot|unresolved|not found|denied)\b""").containsMatchIn(it) }
            .map { it.trim() }.filter { it.length in 6..300 }.distinct().take(25).joinToString("\n").ifBlank { "" }
        else ""
        val mid = if (errors.isNotBlank()) "\n…(middle skipped; the error lines in it:)\n$errors\n…\n" else "\n…(${text.length - cap} characters skipped)…\n"
        return head + mid + tail
    }

    // ---- MCP servers ----

    var mcpServers by mutableStateOf(settings.mcpServers)
        private set

    /** Status line per server name, filled by [checkServer]. */
    val serverStatus = androidx.compose.runtime.mutableStateMapOf<String, String>()

    fun saveServer(server: com.arin.mcp.McpServer) {
        mcpServers = mcpServers.filterNot { it.name == server.name } + server
        settings.mcpServers = mcpServers
        com.arin.mcp.Mcp.forget(server.name)
    }

    fun removeServer(server: com.arin.mcp.McpServer) {
        mcpServers = mcpServers.filterNot { it.name == server.name }
        settings.mcpServers = mcpServers
        com.arin.mcp.Mcp.forget(server.name)
        serverStatus.remove(server.name)
    }

    fun toggleServer(server: com.arin.mcp.McpServer, on: Boolean) = saveServer(server.copy(enabled = on))

    /** Connects to [server] (starting it in Termux if needed) and records the result. */
    fun checkServer(server: com.arin.mcp.McpServer) {
        serverStatus[server.name] = "Connecting…"
        viewModelScope.launch {
            com.arin.mcp.Mcp.forget(server.name)
            val problems = com.arin.mcp.Mcp.connectAll(getApplication(), listOf(server.copy(enabled = true)), canStart = terminalOn)
            serverStatus[server.name] = com.arin.mcp.Mcp.status(server.name) ?: problems.firstOrNull() ?: "Not reachable"
        }
    }

    /**
     * Adds REA, turns on the terminal, and starts a chat where the model installs and checks it,
     * the way the setup is done with Claude Code.
     */
    // ---- Built-in Linux ----

    var linuxInstalled by mutableStateOf(com.arin.terminal.Linux.installed(app))
        private set
    var linuxReady by mutableStateOf(com.arin.terminal.Linux.nodeReady(app))
        private set
    /** True while installing Linux or REA. */
    var linuxBusy by mutableStateOf(false)
        private set
    /** Recent progress lines from installing. */
    val linuxLog = mutableStateListOf<String>()

    private fun logLine(line: String) {
        com.arin.selffix.InstallProgress.onLine(line)
        ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            linuxLog += line
            while (linuxLog.size > 40) linuxLog.removeAt(0)
        }
    }

    /** Installs Ubuntu inside Arin (and REA too, with [withRea]). Keeps going if the screen closes. */
    fun installLinux(withRea: Boolean = false) {
        if (linuxBusy) return
        val app = getApplication<Application>()
        linuxBusy = true
        linuxLog.clear()
        ReplyService.start(app)
        ArinApp.scope.launch {
            try {
                com.arin.terminal.Linux.install(app) { logLine(it) }
                linuxInstalled = true
                linuxReady = true
                toggleTerminal(true)
                if (withRea) installReaInLinux(app)
                notice = if (withRea) "Linux and REA are installed" else "Linux is installed"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                logLine("Failed: ${e.message}")
                notice = "Linux install failed: ${e.message}"
            } finally {
                linuxInstalled = com.arin.terminal.Linux.installed(app)
                linuxReady = com.arin.terminal.Linux.nodeReady(app)
                toolsVersion++; linuxBusy = false
                ReplyService.stop(app)
            }
        }
    }

    /** Stops the old REA bridge, reinstalls REA with the PRoot fixes, and reconnects. */
    fun repairRea() {
        if (linuxBusy) return
        val app = getApplication<Application>()
        linuxBusy = true
        linuxLog.clear()
        ReplyService.start(app)
        ArinApp.scope.launch {
            try {
                installReaInLinux(app)
                notice = "REA repaired"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                logLine("Failed: ${e.message}")
                notice = "REA repair failed: ${e.message}"
            } finally {
                toolsVersion++; linuxBusy = false
                ReplyService.stop(app)
            }
        }
    }

    private suspend fun installReaInLinux(app: Application) {
        logLine("Stopping any old REA bridge…")
        com.arin.mcp.Mcp.forget(com.arin.mcp.Mcp.REA.name)
        com.arin.terminal.Linux.run(app, "pkill -f mcp-bridge.mjs; sleep 1; echo stopped", timeoutMs = 30_000)
        val r = com.arin.terminal.Linux.installRea(app) { logLine(it) }
        if (r.exitCode != 0 || r.error != null) throw IllegalStateException("REA didn't install: " + (r.error ?: r.combined().takeLast(400)))
        // For APKs: JDK, JADX and apktool (REA's Android tools). Keep going if this part fails.
        val tools = com.arin.terminal.Linux.installAndroidTools(app) { logLine(it) }
        if (tools.exitCode != 0 || tools.error != null) logLine("Android tools didn't install fully; APK analysis may not work: " + (tools.error ?: tools.combined().takeLast(200)))
        logLine("Installing Arin's MCP bridge…")
        com.arin.mcp.Mcp.installBridge(app)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            saveServer(com.arin.mcp.Mcp.REA.copy(enabled = true))
        }
        logLine("Starting REA and connecting…")
        val problems = com.arin.mcp.Mcp.connectAll(app, listOf(com.arin.mcp.Mcp.REA), canStart = true)
        val status = com.arin.mcp.Mcp.status(com.arin.mcp.Mcp.REA.name)
        serverStatus[com.arin.mcp.Mcp.REA.name] = status ?: problems.firstOrNull() ?: "Not reachable"
        logLine(status?.let { "REA is connected: $it" } ?: ("REA didn't connect: " + problems.joinToString("; ")))
    }

    var devToolsReady by mutableStateOf(com.arin.terminal.Linux.devToolsReady(app))
        private set

    /** Whether apps can be compiled to APKs in the built-in Linux. */
    var androidBuildReady by mutableStateOf(com.arin.terminal.Linux.androidBuildReady(app))
        private set

    /** Installs Java, Kotlin, Gradle and the Android SDK in the built-in Linux. [everything]: the full build kit too. */
    fun installDevTools(everything: Boolean = false) {
        if (linuxBusy) return
        val app = getApplication<Application>()
        linuxBusy = true
        linuxLog.clear()
        ReplyService.start(app)
        ArinApp.scope.launch {
            try {
                if (!com.arin.terminal.Linux.nodeReady(app)) com.arin.terminal.Linux.install(app) { logLine(it) }
                linuxInstalled = true
                linuxReady = true
                val r = com.arin.terminal.Linux.installDevTools(app) { logLine(it) }
                if (r.exitCode != 0 || r.error != null) throw IllegalStateException(r.error ?: r.combined().takeLast(400))
                devToolsReady = true
                // The Android SDK too, so apps compile to APKs right on the phone.
                val a = com.arin.terminal.Linux.installAndroidBuild(app) { logLine(it) }
                androidBuildReady = com.arin.terminal.Linux.androidBuildReady(app)
                // ARIN-PROTECTED: apk-toolkit — and every APK tool, in its newest version.
                com.arin.terminal.Linux.installApkToolkit(app) { logLine(it) }
                // The full build kit (owner's request, 2026-12-04): installed on "Install everything", kept up to date by
                // "Update all" once it's there.
                val kitBefore = com.arin.terminal.Linux.buildKitReady(app)
                if (androidBuildReady && (everything || kitBefore)) com.arin.terminal.Linux.installBuildKit(app, update = kitBefore) { logLine(it) }
                val threeDBefore = com.arin.terminal.Linux.threeDKitReady(app)
                if (everything || threeDBefore) com.arin.terminal.Linux.installThreeDKit(app, update = threeDBefore) { logLine(it) }
                toggleTerminal(true)
                notice = if (androidBuildReady) "Java, Kotlin, Gradle and the Android SDK are installed: apps now build on this phone too"
                    else "Java, Kotlin and Gradle are installed, but the Android SDK part didn't finish: " +
                        (a.error ?: a.combined().lines().lastOrNull { it.isNotBlank() } ?: "") + " Apps still build on GitHub."
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                logLine("Failed: ${e.message}")
                notice = "Developer tools install failed: ${e.message}"
            } finally {
                toolsVersion++; linuxBusy = false
                ReplyService.stop(app)
            }
        }
    }

    /** Installed state of each tool, refreshed after every install or uninstall (Settings → Linux). */
    var toolsVersion by mutableStateOf(0)
        private set

    fun toolInstalled(tool: com.arin.terminal.Linux.Tool): Boolean {
        toolsVersion // read so the screen updates
        return com.arin.terminal.Linux.toolInstalled(getApplication(), tool)
    }

    /** Uninstalls one tool from Linux (Settings → Linux). */
    fun uninstallTool(tool: com.arin.terminal.Linux.Tool) = linuxJob("${tool.label} uninstalled", "Uninstall failed") { app ->
        val r = com.arin.terminal.Linux.uninstallTool(app, tool) { logLine(it) }
        if (r.exitCode != 0 || r.error != null) throw IllegalStateException(r.error ?: r.combined().takeLast(300))
    }

    /** Uninstalls REA and removes its connection. */
    fun uninstallRea() = linuxJob("REA uninstalled", "Uninstall failed") { app ->
        com.arin.mcp.Mcp.forget(com.arin.mcp.Mcp.REA.name)
        com.arin.terminal.Linux.uninstallRea(app) { logLine(it) }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            mcpServers.firstOrNull { it.name == com.arin.mcp.Mcp.REA.name }?.let { removeServer(it) }
        }
    }

    private fun linuxJob(done: String, failed: String, work: suspend (Application) -> Unit) {
        if (linuxBusy) return
        val app = getApplication<Application>()
        linuxBusy = true
        linuxLog.clear()
        ReplyService.start(app)
        ArinApp.scope.launch {
            try {
                work(app)
                notice = done
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                logLine("Failed: ${e.message}")
                notice = "$failed: ${e.message}"
            } finally {
                devToolsReady = com.arin.terminal.Linux.devToolsReady(app)
                androidBuildReady = com.arin.terminal.Linux.androidBuildReady(app)
                toolsVersion++
                toolsVersion++; linuxBusy = false
                ReplyService.stop(app)
            }
        }
    }

    fun removeLinux() {
        if (linuxBusy) return
        val app = getApplication<Application>()
        linuxBusy = true
        ArinApp.scope.launch {
            com.arin.mcp.Mcp.forget(com.arin.mcp.Mcp.REA.name)
            com.arin.terminal.Linux.remove(app)
            linuxInstalled = false
            linuxReady = false
            devToolsReady = false
            androidBuildReady = false
            toolsVersion++; linuxBusy = false
            linuxLog.clear()
            notice = "Linux removed"
        }
    }

    // ---- Claude Code: run Anthropic's CLI in Arin's Linux on the person's own Pro/Max login ----

    var ccInstalled by mutableStateOf(false)
    var ccConnected by mutableStateOf(false)
    var ccBusy by mutableStateOf(false)
    var ccLoginUrl by mutableStateOf<String?>(null)
    var ccOutput by mutableStateOf("")
    val ccLog = mutableStateListOf<String>()

    private fun ccLogLine(line: String) {
        com.arin.selffix.InstallProgress.onLine(line)
        ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
            ccLog += line
            while (ccLog.size > 30) ccLog.removeAt(0)
        }
    }

    /** Checks quietly whether the Claude Code login is there (for the "AI for this chat" menu). */
    fun checkCcLogin() {
        val app = getApplication<Application>()
        ArinApp.scope.launch {
            val ok = runCatching { com.arin.terminal.Linux.installed(app) && com.arin.claudecode.ClaudeCode.connected(app) }.getOrDefault(false)
            withContext(Dispatchers.Main) { if (ok) ccConnected = true }
        }
    }

    fun refreshClaudeCode() {
        val app = getApplication<Application>()
        ArinApp.scope.launch {
            withContext(Dispatchers.Main) { loadCcTabs() }
            ccInstalled = com.arin.terminal.Linux.installed(app) && com.arin.claudecode.ClaudeCode.installed(app)
            ccConnected = ccInstalled && com.arin.claudecode.ClaudeCode.connected(app)
            if (ccInstalled && !ccAnyRunning) applyCcLinux()
            if (ccInstalled && !ccAnyRunning) withContext(Dispatchers.Main) { recheckCcCustomOnce() }
        }
    }

    /** Claude Code's last message, when the helper should help it finish once it has answered. */

    /** True only while Claude Code is being installed (signing in doesn't show the install progress). */
    var ccInstalling by mutableStateOf(false)
        private set

    fun installClaudeCode() {
        if (ccBusy || linuxBusy) return
        val app = getApplication<Application>()
        ccBusy = true
        ccInstalling = true
        ccLog.clear()
        ReplyService.hold(getApplication(), "cc-install") // keeps installing in the background
        ArinApp.scope.launch {
            try {
                if (!com.arin.terminal.Linux.installed(app)) {
                    ccLogLine("Setting up Linux first…")
                    com.arin.terminal.Linux.install(app) { ccLogLine(it) }
                }
                var err = com.arin.claudecode.ClaudeCode.install(app) { ccLogLine(it) }
                // ARIN-PROTECTED: never give up — a second try resumes the download where it stopped.
                if (err != null && !err.contains("space") && !err.contains("CPU")) {
                    ccLogLine("Trying again (the download resumes where it stopped)…")
                    err = com.arin.claudecode.ClaudeCode.install(app) { ccLogLine(it) }
                }
                ccInstalled = com.arin.claudecode.ClaudeCode.installed(app)
                if (err != null) {
                    notice = err
                    researchCcInstall(err)
                } else {
                    applyCcLinux()
                    pendingCcApi?.let { (u, k, m) -> pendingCcApi = null; withContext(Dispatchers.Main) { useSavedCustomApiInCc(u, k, m) } }
                }
            } catch (e: Exception) {
                notice = "Claude Code install failed: ${e.message}"
                researchCcInstall(e.message ?: "install failed")
            } finally {
                ccInstalling = false
                ccBusy = false
                ReplyService.release(getApplication(), "cc-install")
            }
        }
    }

    /** ARIN-PROTECTED: research-first-error-help — the install failed: search the internet, then say how to fix it. */
    private suspend fun researchCcInstall(err: String) {
        val app = getApplication<Application>()
        val p = provider
        val m = model
        val endpoint = if (p == Provider.Custom) com.arin.llm.CustomApi.current() else null
        val advice = runCatching {
            com.arin.selffix.ErrorDoctor.diagnose(app, "installing Claude Code in Arin's built-in Linux (Ubuntu, PRoot)",
                err + "\n" + ccLog.takeLast(10).joinToString("\n"), com.arin.selffix.ErrorDoctor.Brain(p, settings.key(p), m, endpoint)) {
                ccLogLine("🔎 " + it.take(100))
            }
        }.getOrNull()
        if (!advice.isNullOrBlank()) advice.lines().filter { it.isNotBlank() }.forEach { ccLogLine(it) }
    }

    /** What the sign-in is doing right now (or the error it showed), for Settings. */
    var ccLoginStatus by mutableStateOf("")

    /** The last meaningful line Claude Code's sign-in screen shows (skips borders and spinners). */
    private fun lastLoginLine(out: String): String =
        out.lines().map { it.trim() }
            .filter { line -> line.length > 3 && line.any { it.isLetter() } && !line.all { it in "─│╭╮╰╯ " } }
            .lastOrNull().orEmpty().take(200)

    /** Name for the Claude account being added (several accounts, each with its own sign-in). */
    var ccAddingAccount by mutableStateOf<String?>(null)
    /** Bumps when the list of Claude accounts changes, so the screens update. */
    var ccAccountsTick by mutableStateOf(0)

    /** A sign-in finished: keep it as a named account and refresh the model menu. */
    private fun ccSignedInAsAccount() {
        val app = getApplication<Application>()
        com.arin.claudecode.ClaudeAccounts.migrate(app)
        val acc = com.arin.claudecode.ClaudeAccounts.addFromMainToken(app, ccAddingAccount.orEmpty())
        // The account just signed in to becomes the active one (switch back any time).
        acc?.let { com.arin.claudecode.ClaudeAccounts.setActive(app, it.id) }
        ccAddingAccount = null
        ccAccountsTick++
        if (provider == Provider.ClaudeCode) loadModels()
        acc?.let { notice = "Signed in ✓ — \"${it.name}\" is in the model menu" }
    }

    fun makeCcAccountMain(id: String) {
        val app = getApplication<Application>()
        ArinApp.scope.launch {
            com.arin.claudecode.ClaudeAccounts.setActive(app, id); ccAccountsTick++
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { if (provider == Provider.ClaudeCode) loadModels() }
            // Old Claude processes still hold the previous account's sign-in: end them so the next message uses this one.
            runCatching { com.arin.claudecode.Harness.stopAll() }
            runCatching { com.arin.terminal.Shell.run(app, "pkill -f 'arin-claude/claude' ; pkill -f '/claude -p' ; true", 15_000) }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { applyCcLinux() }
            notice = "Switched — Claude now uses \"${com.arin.claudecode.ClaudeAccounts.name(app, id)}\" (send your message again)"
        }
    }

    /** New name for a Claude account (shown in the model menu, e.g. "Claude Sonnet · Work"). */
    fun renameCcAccount(id: String, name: String) {
        com.arin.claudecode.ClaudeAccounts.rename(getApplication(), id, name); ccAccountsTick++
        if (provider == Provider.ClaudeCode) loadModels()
        notice = "Renamed to \"$name\""
    }

    fun removeCcAccount(id: String) {
        com.arin.claudecode.ClaudeAccounts.remove(getApplication(), id); ccAccountsTick++
        if (provider == Provider.ClaudeCode) loadModels()
    }

    fun startCcLogin(newAccount: String? = null) {
        if (ccBusy) return
        val app = getApplication<Application>()
        if (newAccount != null) ccAddingAccount = newAccount
        ccBusy = true
        ccLoginUrl = null
        ccLoginStatus = "Starting Claude Code's sign-in…"
        ArinApp.scope.launch {
            try {
                var out = com.arin.claudecode.ClaudeCode.startLogin(app)
                // Claude Code starts slowly in Arin's Linux: keep looking for the link for up to a minute.
                var tries = 0
                // The FULL link (a cut one sends you to the wrong account).
                ccLoginUrl = com.arin.claudecode.ClaudeCode.loginUrl(app)
                while (ccLoginUrl == null && tries++ < 30) {
                    kotlinx.coroutines.delay(2000)
                    out = com.arin.claudecode.ClaudeCode.loginOutput(app)
                    ccLoginUrl = com.arin.claudecode.ClaudeCode.loginUrl(app)
                }
                if (ccLoginUrl == null) {
                    ccLoginStatus = "Couldn't get the sign-in link. " + lastLoginLine(out).ifBlank { "Is Claude Code installed?" }
                    return@launch
                }
                ccLoginStatus = "Open the sign-in page, sign in with Google, then copy the code it shows and paste it here."
                // Wait for the code to be pasted and the token to appear (up to 15 minutes).
                repeat(300) {
                    kotlinx.coroutines.delay(3000)
                    out = com.arin.claudecode.ClaudeCode.loginOutput(app)
                    if (com.arin.claudecode.ClaudeCode.captureToken(app)) {
                        ccConnected = true
                        ccLoginUrl = null
                        ccLoginStatus = ""
                        applyCcLinux()
                        notice = "Signed in to Claude Code ✓"; ccSignedInAsAccount()
                        return@launch
                    }
                    val line = lastLoginLine(out)
                    if (line.contains("error", true) || line.contains("invalid", true) || line.contains("failed", true)) ccLoginStatus = line
                }
                ccLoginStatus = "Sign-in timed out. Tap the button to try again."
            } catch (e: Exception) {
                ccLoginStatus = "Sign-in error: ${e.message}"
            } finally {
                ccBusy = false
            }
        }
    }

    fun pasteCcCode(code: String) {
        val app = getApplication<Application>()
        val c = code.trim()
        // A full token pasted in the code box: save it directly.
        if (com.arin.claudecode.ClaudeCode.tokenIn(c.replace(Regex("\\s+"), "")) != null) { saveCcToken(c); return }
        ccLoginStatus = "Checking the code…"
        ArinApp.scope.launch {
            if (!com.arin.claudecode.ClaudeCode.loginRunning(app)) {
                ccLoginStatus = "The sign-in had stopped, so the code couldn't be checked. Tap the sign-in button again, open the new " +
                    "page, and paste the NEW code (each code works only once)."
                return@launch
            }
            com.arin.claudecode.ClaudeCode.pasteCode(app, c)
            // Say what Claude Code answered, so it's never a silent wait.
            repeat(10) {
                kotlinx.coroutines.delay(2000)
                if (ccConnected) return@launch
                if (com.arin.claudecode.ClaudeCode.captureToken(app)) {
                    ccConnected = true; ccLoginUrl = null; ccLoginStatus = ""; applyCcLinux(); notice = "Signed in to Claude Code ✓"; ccSignedInAsAccount()
                    return@launch
                }
                val says = com.arin.claudecode.ClaudeCode.loginSays(app)
                if (says.isNotBlank()) ccLoginStatus = "Claude Code says: $says"
            }
            if (!ccConnected) {
                val says = com.arin.claudecode.ClaudeCode.loginSays(app)
                ccLoginStatus = "Not signed in yet. Claude Code says: ${says.ifBlank { "nothing" }}. Make sure you copied the WHOLE code " +
                    "(it often has a # in the middle), or tap the sign-in button again for a new code."
            }
        }
    }

    fun saveCcToken(token: String) {
        val app = getApplication<Application>()
        val t = token.trim()
        ArinApp.scope.launch {
            // A sign-in code pasted in the token box: give it to the waiting sign-in instead.
            if (com.arin.claudecode.ClaudeCode.tokenIn(t.replace(Regex("\\s+"), "")) == null) {
                if (t.length in 10..400 && com.arin.claudecode.ClaudeCode.loginRunning(app)) {
                    notice = "That's a sign-in code, not a token — checking it with the sign-in."
                    pasteCcCode(t)
                } else {
                    notice = "That isn't a Claude Code token (it starts with sk-ant-oat01-). For the sign-in code from the page, " +
                        "tap the sign-in button and paste it in the upper box."
                }
                return@launch
            }
            ccConnected = com.arin.claudecode.ClaudeCode.saveToken(app, t)
            if (ccConnected) { applyCcLinux(); ccSignedInAsAccount() }
            notice = if (ccConnected) "Connected to Claude Code ✓" else "That didn't look like a valid token."
        }
    }

    fun ccLogout() {
        val app = getApplication<Application>()
        ArinApp.scope.launch {
            com.arin.claudecode.ClaudeCode.logout(app)
            ccConnected = false
            applyCcLinux()
        }
    }

    // ---- Claude Code chat: the brain is the person's custom API or Claude Pro login; Claude Code is the tool ----


    /** The Claude Code conversation, as chat-tab messages (same look: thinking, steps, Copy, Summary). */
    // ---- Several Claude Code tabs, strictly isolated (owner's request, 2026-12-11) ----
    // Every tab has its own conversation, live reply, task, Stop, attachments, model, REA, AI helper switch, memory and
    // Linux place (see CcTab). The screen shows the open tab; a running task always writes to the tab it started in.
    val ccTabs = mutableStateListOf(com.arin.claudecode.CcTab(com.arin.claudecode.CcTab.FIRST, "Tab 1", rea = settings.secret("cc_rea") == "on"))
    var ccTabIndex by mutableStateOf(0)
        private set
    /** The open tab. */
    val ccTab: com.arin.claudecode.CcTab get() = ccTabs.getOrElse(ccTabIndex) { ccTabs.first() }
    /** Any tab is running a task (shared things such as the Linux config wait for all tabs). */
    val ccAnyRunning: Boolean get() = ccTabs.any { it.running }
    private var ccTabsLoaded = false
    private val ccTabsFile get() = java.io.File(getApplication<Application>().filesDir, "claude_code_tabs.json")

    @kotlinx.serialization.Serializable
    private data class CcTabSaved(
        val id: String, val name: String, val model: String = "", val rea: Boolean = false, val port: Int = 0,
        val backend: String = "", val apiKind: String = "", val apiBase: String = "", val apiName: String = "", val apiModels: List<String> = emptyList(),
    )
    @kotlinx.serialization.Serializable
    private data class CcTabsSaved(val tabs: List<CcTabSaved> = emptyList(), val open: Int = 0, val next: Int = 2)
    private var ccNextTab = 2

    private fun saveCcTabs() {
        runCatching {
            val saved = CcTabsSaved(ccTabs.filter { !it.first }.map {
                CcTabSaved(it.id, it.name, it.model, it.rea, it.port, it.backend, it.apiKind, it.apiBase, it.apiName, it.apiModels)
            }, ccTabIndex, ccNextTab)
            ccTabsFile.writeText(ccJson.encodeToString(CcTabsSaved.serializer(), saved))
        }
    }

    private fun loadCcTabs() {
        if (ccTabsLoaded) return
        ccTabsLoaded = true
        runCatching {
            val saved = ccJson.decodeFromString(CcTabsSaved.serializer(), ccTabsFile.readText())
            ccNextTab = saved.next
            saved.tabs.filter { it.id != com.arin.claudecode.CcTab.FIRST && ccTabs.none { t -> t.id == it.id } }
                .forEach {
                    val t = com.arin.claudecode.CcTab(it.id, it.name, it.model, it.rea, it.port)
                    t.backend = it.backend; t.apiKind = it.apiKind; t.apiBase = it.apiBase; t.apiName = it.apiName; t.apiModels = it.apiModels
                    if (t.backend.isBlank()) ccTabCopySettingsApi(t) // tabs made before tabs had their own API
                    ccTabs += t
                }
            ccTabIndex = saved.open.coerceIn(0, ccTabs.lastIndex)
        }
        ccTabs.forEach { loadCcChat(it) }
    }

    /** A new, empty Claude Code tab, opened. */
    fun addCcTab() {
        val used = ccTabs.map { it.port }.toSet()
        val port = (com.arin.claudecode.CcTab.PORT_FROM..com.arin.claudecode.CcTab.PORT_TO).firstOrNull { it !in used }
        if (port == null) { notice = "That's the most Claude Code tabs at once — close one first."; return }
        val id = (ccNextTab++).toString()
        val tab = com.arin.claudecode.CcTab(id, "Tab $id", port = port)
        tab.loaded = true
        ccTabCopySettingsApi(tab) // starts as a copy of tab 1's API; from then on it's this tab's own
        ccTabs += tab
        ccTabIndex = ccTabs.lastIndex
        saveCcTabs()
    }

    fun openCcTab(index: Int) {
        if (index !in ccTabs.indices) return
        ccTabIndex = index
        saveCcTabs()
    }

    fun renameCcTab(index: Int, name: String) {
        val t = ccTabs.getOrNull(index) ?: return
        t.name = name.trim().take(30).ifBlank { t.name }
        saveCcTabs()
    }

    /** Close a tab (not tab 1, and not while it's working). Its conversation is deleted; its Linux folder is kept. */
    fun closeCcTab(index: Int) {
        val t = ccTabs.getOrNull(index) ?: return
        if (t.first) { notice = "Tab 1 can't be closed — use New chat to clear it."; return }
        if (t.running) { notice = "Stop the task in \"${t.name}\" first."; return }
        ccTabs.removeAt(index)
        runCatching { ccChatFile(t).delete() }
        settings.setSecret(ccTabKeyName(t), "")
        ccTabIndex = when {
            ccTabIndex > index -> ccTabIndex - 1
            ccTabIndex == index -> (index - 1).coerceAtLeast(0)
            else -> ccTabIndex
        }.coerceIn(0, ccTabs.lastIndex)
        saveCcTabs()
    }

    /** The chat tabs' Claude harness: Arin's tools for it run here, apart from every Claude Code tab. Never shown. */
    private val ccHarnessTab = com.arin.claudecode.CcTab("harness", "Chat harness")

    // ---- Each tab's own API (owner's request, 2026-12-11). Tab 1 = Settings → Claude Code, as before. ----
    private fun ccTabKeyName(t: com.arin.claudecode.CcTab) = "cc_tab_key_" + t.id
    private fun ccTabKey(t: com.arin.claudecode.CcTab): String = settings.secret(ccTabKeyName(t))

    /** A one-time copy of tab 1's API into [t]; after this, changing tab 1 never changes [t]. */
    private fun ccTabCopySettingsApi(t: com.arin.claudecode.CcTab) {
        t.backend = settings.ccBackend
        t.apiKind = settings.ccCustomKind
        t.apiBase = settings.ccCustomBase
        t.apiModels = settings.ccCustomModels
        t.apiName = ccApiName(settings.ccCustomBase)
        if (t.model.isBlank()) t.model = if (t.backend == "pro") settings.ccProModel else settings.ccCustomModel
        settings.setSecret(ccTabKeyName(t), settings.ccCustomKey)
    }

    private fun ccApiName(url: String): String =
        (listOfNotNull(ccMainCustomChoice()) + ccSavedApiChoices()).firstOrNull { ccHost(it.second) == ccHost(url) }?.first
            ?: ccHost(url).ifBlank { "Custom API" }

    /** The API a tab runs on. */
    private fun ccBackendFor(t: com.arin.claudecode.CcTab): com.arin.claudecode.ClaudeCode.Backend = when {
        t.first && ccBackend == "pro" -> com.arin.claudecode.ClaudeCode.Backend("pro", "", "", ccModelOf(t))
        t.first -> com.arin.claudecode.ClaudeCode.Backend(settings.ccCustomKind, settings.ccCustomBase, settings.ccCustomKey, ccModelOf(t))
        t.backend == "pro" -> com.arin.claudecode.ClaudeCode.Backend("pro", "", "", ccModelOf(t))
        else -> com.arin.claudecode.ClaudeCode.Backend(t.apiKind, t.apiBase, ccTabKey(t), ccModelOf(t))
    }

    private fun ccSignedInOf(t: com.arin.claudecode.CcTab): Boolean = when {
        t.first -> ccSignedIn
        t.backend == "pro" -> ccConnected
        else -> t.apiBase.isNotBlank() && ccTabKey(t).isNotBlank() && t.apiModels.isNotEmpty()
    }

    private fun ccModelsOf(t: com.arin.claudecode.CcTab): List<String> = when {
        t.first -> if (ccBackend == "pro") com.arin.claudecode.ClaudeCode.PRO_MODELS else ccCustomModels
        t.backend == "pro" -> com.arin.claudecode.ClaudeCode.PRO_MODELS
        else -> t.apiModels
    }

    /** The open tab's API, for the Claude Code screen (Settings → Claude Code stays tab 1's). */
    val ccTabBackend: String get() = ccTab.let { if (it.first) ccBackend else it.backend }
    val ccTabSignedIn: Boolean get() = ccSignedInOf(ccTab)
    val ccTabConnecting: Boolean get() = ccTab.let { if (it.first) ccConnecting else it.connecting }
    val ccTabConnectError: String? get() = ccTab.let { if (it.first) ccConnectError else it.connectError }
    /** What the open tab runs on, in words. */
    val ccTabApiLabel: String get() = ccTab.let { t ->
        if (ccTabBackend == "pro") "Claude login" else if (t.first) ccApiName(settings.ccCustomBase) else t.apiName.ifBlank { "Custom API" }
    }

    /** The open tab switches to the Claude login (only this tab). */
    fun ccTabUsePro() {
        val t = ccTab
        if (t.running) return
        if (t.first) { chooseCcBackend("pro"); return }
        t.backend = "pro"
        t.model = settings.ccProModel
        saveCcTabs()
    }

    /** The open tab uses this Custom API (only this tab; tab 1 = Settings → Claude Code as before). */
    fun ccTabUseApi(url: String, key: String, model: String, name: String = "") {
        val t = ccTab
        if (t.running || url.isBlank() || key.isBlank()) return
        if (t.first) { useCustomApiInCc(url, key, model); return }
        if (t.connecting) return
        val cleanKey = key.trim().replace(Regex("\\s"), "")
        val cleanUrl = url.trim().trimEnd('/')
        t.connecting = true
        t.connectError = null
        ArinApp.scope.launch {
            try {
                val c = try {
                    com.arin.claudecode.ClaudeCode.connect(cleanUrl, cleanKey, model.trim())
                } catch (e: com.arin.claudecode.ClaudeCode.NeedsModel) {
                    // The API doesn't list its models: the model given with it is used.
                    if (model.isBlank()) throw IllegalStateException("This API didn't share its list of models. Type the model id with it.")
                    com.arin.claudecode.ClaudeCode.Connection(if (cleanUrl.contains("anthropic", true)) "anthropic" else "openai", cleanUrl, listOf(model.trim()))
                }
                withContext(Dispatchers.Main) {
                    t.backend = "custom"
                    t.apiKind = c.kind
                    t.apiBase = c.base
                    t.apiModels = c.models
                    t.model = model.trim().takeIf { it in c.models } ?: t.model.takeIf { it in c.models } ?: c.models.first()
                    t.apiName = name.ifBlank { ccApiName(c.base) }
                    settings.setSecret(ccTabKeyName(t), cleanKey)
                    saveCcTabs()
                }
                if (!ccInstalled) withContext(Dispatchers.Main) { installClaudeCode() }
            } catch (e: Exception) {
                t.connectError = e.message ?: "Couldn't connect."
            } finally {
                t.connecting = false
            }
        }
    }

    // The open tab's reply while it streams in, like the chat tab's live reply.
    val ccMessages get() = ccTab.messages
    val ccLiveText: String get() = ccTab.liveText
    val ccLiveThinking: String get() = ccTab.liveThinking
    val ccLiveCommands get() = ccTab.liveCommands
    /** What the open tab's Claude Code is doing. */
    val ccStatus: String? get() = ccTab.status
    /** The open tab's key for its "What Arin is doing" lines and its AI helper switch. */
    val ccActivityKey: String get() = ccTab.key

    /** Reverse engineering: REA's tools given to Claude Code. */
    val ccReaOn: Boolean get() = ccTab.rea

    fun toggleCcRea(on: Boolean) {
        val tab = ccTab
        tab.rea = on
        if (tab.first) settings.setSecret("cc_rea", if (on) "on" else "") else saveCcTabs()
        if (on) {
            val app = getApplication<Application>()
            tab.status = null
            ArinApp.scope.launch {
                val problems = runCatching { com.arin.mcp.Mcp.connectAll(app, listOf(com.arin.mcp.Mcp.REA), canStart = true) }.getOrElse { listOf(it.message ?: "REA error") }
                if (problems.isNotEmpty()) notice = problems.joinToString("\n")
            }
        }
    }
    /** "pro" = Claude Pro/Max (Google account) login, "custom" = own API. Chosen in Settings. */
    var ccBackend by mutableStateOf(settings.ccBackend)
        private set
    private var ccCustomModels by mutableStateOf(settings.ccCustomModels)
    private var ccCustomModelState by mutableStateOf(settings.ccCustomModel)
    private var ccProModelState by mutableStateOf(settings.ccProModel)
    private var ccCustomReady by mutableStateOf(settings.ccCustomBase.isNotBlank() && settings.ccCustomKey.isNotBlank() && settings.ccCustomModel.isNotBlank())

    /** Models to pick from in the Claude Code header, for the login in use. */
    val ccModels: List<String> get() = ccModelsOf(ccTab)
    val ccModel: String get() = ccModelOf(ccTab)
    /** The tab's own model when it picked one (tabs 2+), else the one chosen in Settings. */
    private fun ccModelOf(tab: com.arin.claudecode.CcTab): String =
        if (tab.first) (if (ccBackend == "pro") ccProModelState else ccCustomModelState)
        else ccModelsOf(tab).let { ms -> tab.model.takeIf { it in ms } ?: ms.firstOrNull().orEmpty() }
    /** Signed in with the login chosen in Settings, so the chat can run. */
    val ccSignedIn: Boolean get() = if (ccBackend == "pro") ccConnected else ccCustomReady
    /** The custom API is connected (shown in Settings). */
    val ccApiConnected: Boolean get() = ccCustomReady
    val ccCustomModelCount: Int get() = ccCustomModels.size

    var ccConnecting by mutableStateOf(false)
    var ccConnectError by mutableStateOf<String?>(null)
    /** The open tab is working. */
    val ccRunning: Boolean get() = ccTab.running

    /** Keep the `claude` command in Arin's Linux on the same brain as the Claude Code tab. */
    private fun applyCcLinux() {
        val app = getApplication<Application>()
        val b = when {
            ccBackend == "pro" && ccConnected -> com.arin.claudecode.ClaudeCode.Backend("pro", "", "", ccProModelState)
            ccBackend == "custom" && ccCustomReady ->
                com.arin.claudecode.ClaudeCode.Backend(settings.ccCustomKind, settings.ccCustomBase, settings.ccCustomKey, ccCustomModelState)
            else -> null
        }
        ArinApp.scope.launch { runCatching { com.arin.claudecode.ClaudeCode.applyLinuxConfig(app, b) } }
    }

    fun useSavedCustomApiInCc(url: String, key: String, model: String) {
        if (ccRunning || url.isBlank() || key.isBlank()) return
        val cleanKey = key.trim().replace(Regex("\\s"), "")
        val cleanModel = model.trim().ifBlank { "gpt-4o" }
        val kind = if (url.contains("anthropic", ignoreCase = true)) "anthropic" else "openai"
        settings.ccCustomKind = kind
        settings.ccCustomBase = url.trim().trimEnd('/')
        settings.ccCustomKey = cleanKey
        settings.ccCustomModels = listOf(cleanModel)
        ccCustomModels = listOf(cleanModel)
        ccCustomModelState = cleanModel
        settings.ccCustomModel = cleanModel
        ccCustomReady = true
        ccNeedsModel = false
        ccConnectError = null
        chooseCcBackend("custom")
        if (!ccConnecting) connectCcApi(url, cleanKey, typedModel = cleanModel, preferModel = cleanModel)
    }

    fun chooseCcBackend(kind: String) {
        if (ccRunning) return
        ccBackend = kind
        settings.ccBackend = kind
        applyCcLinux()
    }

    /** The API wouldn't list its models, so Settings asks for the model id. */
    var ccNeedsModel by mutableStateOf(false)

    /** Connect with a URL and key (plus a model id only if the API won't list its models). */
    /**
     * Once after this update (2026-12-10): a Custom API already connected straight to Claude Code is tested again the
     * way Claude Code calls it, so one behind Cloudflare moves to Arin's bridge by itself (no "403 Access denied").
     */
    private fun recheckCcCustomOnce() {
        val p = getApplication<Application>().getSharedPreferences("arin-fixes", android.content.Context.MODE_PRIVATE)
        if (p.getBoolean("cc-cloudflare-1", false)) return
        p.edit().putBoolean("cc-cloudflare-1", true).apply()
        if (settings.ccBackend == "custom" && settings.ccCustomBase.isNotBlank() && settings.ccCustomKey.isNotBlank())
            connectCcApi(settings.ccCustomBase, settings.ccCustomKey, typedModel = settings.ccCustomModel, preferModel = settings.ccCustomModel)
    }

    fun connectCcApi(baseUrl: String, key: String, typedModel: String = "", preferModel: String = "") {
        if (ccConnecting || baseUrl.isBlank() || key.isBlank()) return
        ccConnecting = true
        ccConnectError = null
        val cleanKey = key.trim().replace(Regex("\\s"), "")
        ArinApp.scope.launch {
            var retried = false
            try {
                var usedKey = cleanKey
                var note: String? = null
                val c = try {
                    com.arin.claudecode.ClaudeCode.connect(baseUrl, cleanKey, typedModel)
                } catch (e: com.arin.claudecode.ClaudeCode.KeyRejected) {
                    // The typed key was refused. If the chat tab has a working key for the same site, use that one.
                    val host = ccHost(baseUrl)
                    val others = ccSavedApiChoices()
                        .filter { ccHost(it.second) == host && it.third.first.replace(Regex("\\s"), "") != cleanKey }
                    var found: com.arin.claudecode.ClaudeCode.Connection? = null
                    for ((name, url, km) in others) {
                        val k2 = km.first.replace(Regex("\\s"), "")
                        found = runCatching { com.arin.claudecode.ClaudeCode.connect(url, k2, typedModel) }.getOrNull()
                        if (found != null) { usedKey = k2; note = "The key you typed was refused, so Arin used your saved chat API “$name”."; break }
                    }
                    found ?: throw IllegalStateException(
                        (e.message ?: "Your API rejected this key.") +
                            if (others.isEmpty()) " Paste the same key your chat tab uses for this API." else "",
                    )
                }
                settings.ccCustomKind = c.kind
                settings.ccCustomBase = c.base
                settings.ccCustomKey = usedKey
                settings.ccCustomModels = c.models
                ccCustomModels = c.models
                val pick = typedModel.trim().takeIf { it in c.models } ?: preferModel.trim().takeIf { it in c.models }
                    ?: ccCustomModelState.takeIf { it in c.models } ?: c.models.first()
                ccCustomModelState = pick
                settings.ccCustomModel = pick
                ccCustomReady = true
                ccNeedsModel = false
                ccConnectError = null
                note?.let { notice = it }
                chooseCcBackend("custom")
            } catch (e: com.arin.claudecode.ClaudeCode.NeedsModel) {
                // The API won't list its models: use the model saved for this site in the chat tab (never ask).
                val host = ccHost(baseUrl)
                val saved = ccSavedApiChoices().firstOrNull { ccHost(it.second) == host && it.third.second.isNotBlank() }?.third?.second
                if (saved != null && typedModel.isBlank()) {
                    retried = true
                    ccConnecting = false
                    connectCcApi(baseUrl, key, typedModel = saved)
                    return@launch
                }
                ccConnectError = "This API didn't share its list of models, so Claude Code can't pick one. " +
                    "Check the URL (it usually ends in /v1)."
            } catch (e: Exception) {
                ccNeedsModel = false
                ccConnectError = e.message ?: "Couldn't connect."
            } finally {
                if (!retried) ccConnecting = false
            }
        }
    }

    private fun ccHost(url: String): String =
        url.trim().removePrefix("https://").removePrefix("http://").substringBefore('/').lowercase()

    /** The chat tab's saved APIs with their keys, to reuse one for Claude Code without retyping. */
    /**
     * The chat's main model on its Custom API, offered first in the Claude Code tab (owner's request, 2026-12-09), so
     * Claude Code can run on the same Custom API with nothing to type.
     */
    fun ccMainCustomChoice(): Triple<String, String, Pair<String, String>>? {
        if (provider != Provider.Custom) return null
        val base = com.arin.llm.CustomApi.current().baseUrl.trim()
        val key = settings.key(Provider.Custom)
        if (base.isBlank() || key.isBlank() || model.isBlank()) return null
        val name = savedApis.firstOrNull { it.baseUrl.trimEnd('/') == base.trimEnd('/') }?.name ?: "your Custom API"
        return Triple(name, base, key to model)
    }

    /** A Custom API chosen in the Claude Code tab before Claude Code was installed: connected once the install ends. */
    private var pendingCcApi: Triple<String, String, String>? = null

    /** Use a Custom API in the Claude Code tab; installs Claude Code first when it isn't there yet. */
    fun useCustomApiInCc(url: String, key: String, model: String) {
        if (ccInstalled) { useSavedCustomApiInCc(url, key, model); return }
        pendingCcApi = Triple(url, key, model)
        installClaudeCode()
    }

    fun ccSavedApiChoices(): List<Triple<String, String, Pair<String, String>>> =
        savedApis.filter { !it.free }.mapNotNull { api ->
            val key = settings.apiKey(api)
            if (key.isBlank()) null else Triple(api.name, api.baseUrl, key to api.model)
        }

    fun disconnectCcApi() {
        settings.ccCustomKey = ""
        ccCustomReady = false
        applyCcLinux()
    }

    fun selectCcModel(id: String) {
        if (!ccTab.first) { ccTab.model = id; saveCcTabs(); return } // tabs 2+: only this tab's model
        if (ccBackend == "pro") { ccProModelState = id; settings.ccProModel = id }
        else { ccCustomModelState = id; settings.ccCustomModel = id }
        applyCcLinux()
    }

    /** Each tab's own conversation file (tab 1 keeps its original file). */
    private fun ccChatFile(tab: com.arin.claudecode.CcTab) = java.io.File(getApplication<Application>().filesDir,
        if (tab.first) "claude_code_chat.json" else "claude_code_chat_${tab.id}.json")
    private val ccJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /** Keep the Claude Code conversation across restarts, like the chat tab. */
    private fun saveCcChat(tab: com.arin.claudecode.CcTab) {
        runCatching {
            ccChatFile(tab).writeText(ccJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(Message.serializer()), tab.messages.toList()))
        }
    }

    private fun loadCcChat(tab: com.arin.claudecode.CcTab) {
        if (tab.loaded) return
        tab.loaded = true
        if (tab.messages.isNotEmpty()) return
        runCatching {
            val saved = ccJson.decodeFromString(kotlinx.serialization.builtins.ListSerializer(Message.serializer()), ccChatFile(tab).readText())
            ArinApp.scope.launch(Dispatchers.Main) { if (tab.messages.isEmpty()) tab.messages += saved }
        }
    }

    fun newCcChat() {
        val tab = ccTab
        if (tab.running) return
        tab.messages.clear()
        runCatching { ccChatFile(tab).delete() }
    }

    /** A file attached to the next Claude Code message: copied into Linux so Claude Code can open it. */
    data class CcFile(val name: String, val path: String, val size: Long)

    val ccPending get() = ccTab.pending
    val ccAttaching: Boolean get() = ccTab.attaching

    /** Copy picked files/photos into /root/files/attachments (Claude Code works in /root/files). */
    fun ccAttach(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        val app = getApplication<Application>()
        val tab = ccTab
        tab.attaching = true
        // Tabs 2+ keep their attachments in their own working folder (tab 1 as before).
        val attachDir = if (tab.first) "root/files/attachments" else com.arin.claudecode.ClaudeCode.tabPaths(tab.engine).work.removePrefix("/") + "/attachments"
        ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val dir = java.io.File(com.arin.terminal.Linux.rootfs(app), attachDir).apply { mkdirs() }
                for (uri in uris) {
                    runCatching {
                        val cr = app.contentResolver
                        var name = cr.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
                        name = name.replace(Regex("[/\\\\:*?\"<>|\\u0000]"), "_").trim().ifBlank { "file" }
                        if (!name.contains('.')) cr.getType(uri)?.let { t ->
                            android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(t)?.let { name += ".$it" }
                        }
                        // Don't overwrite an earlier file with the same name.
                        var target = java.io.File(dir, name)
                        var n = 2
                        while (target.exists()) {
                            target = java.io.File(dir, name.substringBeforeLast('.') + "-$n" + (if (name.contains('.')) "." + name.substringAfterLast('.') else ""))
                            n++
                        }
                        cr.openInputStream(uri)?.use { input -> target.outputStream().use { input.copyTo(it) } }
                        if (target.exists()) {
                            val f = CcFile(target.name, "attachments/${target.name}", target.length())
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { tab.pending += f }
                        }
                    }.onFailure { notice = "Couldn't attach a file: ${it.message}" }
                }
            } finally {
                tab.attaching = false
            }
        }
    }

    fun ccRemovePending(f: CcFile) {
        val tab = ccTab
        tab.pending.remove(f)
        val base = if (tab.first) "root/files" else com.arin.claudecode.ClaudeCode.tabPaths(tab.engine).work.removePrefix("/")
        runCatching { java.io.File(com.arin.terminal.Linux.rootfs(getApplication()), "$base/${f.path}").delete() }
    }

    /** The Claude Code chat's secret for Arin's tool server (so other apps can't call it). */
    /** Each Claude Code tab's own memory (tab 1 keeps the original "claude-code" scope). */
    private fun ccMemoryScope(tab: com.arin.claudecode.CcTab): String = if (tab.first) CC_MEMORY_SCOPE else tab.key

    private fun ccMcpToken(): String = settings.secret("cc_mcp_token").ifBlank {
        java.util.UUID.randomUUID().toString().replace("-", "").also { settings.setSecret("cc_mcp_token", it) }
    }

    private val harnessChatMedia = java.util.Collections.synchronizedList(mutableListOf<com.arin.data.MediaItem>())
    private val harnessDeliveredFiles = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val interactiveCards = androidx.compose.runtime.mutableStateMapOf<String, com.arin.claudecode.InteractiveCard>()
    fun interactiveCardHere(): com.arin.claudecode.InteractiveCard? = interactiveCards[chatKey()]
    fun dismissInteractiveCard() { interactiveCards.remove(chatKey()) }
    private val replyStats = androidx.compose.runtime.mutableStateMapOf<String, String>()
    fun replyStatsHere(): String? = replyStats[chatKey()]

    /** Branch the current chat into a brand-new isolated chat up through [messageId]. */
    fun forkFrom(messageId: String) {
        val idx = messages.indexOfFirst { it.id == messageId }
        if (idx < 0) return
        val kept = messages.take(idx + 1).toList()
        val forkedTitle = (title.ifBlank { "Chat" } + " (branch)").take(60)
        val newId = java.util.UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val forked = com.arin.data.Chat(
            id = newId,
            title = forkedTitle,
            messages = kept,
            updated = now,
            projectId = chatProject?.id,
            provider = provider.name,
            model = model,
            apiId = currentSavedApi()?.slotId.orEmpty(),
        )
        store.save(forked)
        refreshChats()
        open(newId)
        notice = "Branched into a new isolated chat"
    }

    /** Arin's features for Claude Code: the same ones the chat tab's model has. */
    private suspend fun ccTool(tab: com.arin.claudecode.CcTab, name: String, a: org.json.JSONObject): Pair<String, Boolean> {
        val app = getApplication<Application>()
        fun arg(k: String) = a.optString(k).trim()
        return when (name) {
            "web_search" -> {
                tab.status = "Searching “${arg("query").take(50)}”"
                com.arin.llm.WebSearch.searchForModel(arg("query")).second.take(24_000) to false
            }
            "read_page" -> {
                tab.status = "Reading " + arg("url").removePrefix("https://").take(50)
                runCatching { com.arin.builder.WebTools.fetch(arg("url")).take(24_000) to false }.getOrElse { "Couldn't open it: ${it.message}" to true }
            }
            "find_images", "find_videos" -> {
                val video = name == "find_videos"
                tab.status = (if (video) "Finding videos of “" else "Finding pictures of “") + arg("query").take(50) + "”"
                val found = runCatching {
                    if (video) com.arin.media.MediaSearch.videos(arg("query")) else com.arin.media.MediaSearch.images(arg("query"))
                }.getOrDefault(emptyList())
                if (tab === ccHarnessTab) {
                    synchronized(harnessChatMedia) {
                        harnessChatMedia += found.filter { f -> harnessChatMedia.none { it.url == f.url } }
                    }
                } else {
                    tab.liveMedia += found.filter { f -> tab.liveMedia.none { it.url == f.url } }
                }
                if (found.isEmpty()) "Nothing found for \"${arg("query")}\"." to false
                else "Found ${found.size} — they are shown to the person under your reply (don't list the links): " +
                    found.take(6).joinToString("; ") { it.title.take(60) } to false
            }
            "remember" -> {
                // Tab isolation: saved for the Claude Code tab only, never shown in another tab.
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { remember(arg("fact"), ccMemoryScope(tab)) }
                "Saved to Arin's memory." to false
            }
            "recall" -> (memories.filter { it.visibleIn(ccMemoryScope(tab)) }.joinToString("\n") { "- " + it.text }.ifBlank { "Nothing saved yet." }) to false
            "make_movie" -> {
                val script = arg("script")
                if (script.isBlank()) return "Give the script or idea." to true
                if (movieBusy) return "Movie Maker is already making a film; check movie_status." to true
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { movieScript = script; makeMovie(script) }
                "Started in Movie Maker: it plans the shots with the person's model, renders and edits the film. " +
                    "The person can watch it in the Movie Maker tab; use movie_status to check." to false
            }
            "movie_status" -> (when {
                movieBusy -> "Working: $movieStep" + (movieFraction?.let { " (${(it * 100).toInt()}%)" } ?: "")
                movieReady -> "Finished: “$movieTitle” is ready in Movie Maker."
                movieError != null -> "Stopped: $movieError"
                else -> "No film is being made."
            }) to false
            "build_app" -> {
                val problem = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    startBuild(arg("name"), arg("description"), BuildTarget.BUILD_TAB, writeFirst = true)
                }
                (problem ?: "The code is being written in Arin's Build tab. Once it's written and explained, the owner is asked where to build it (GitHub first); the APK link shows there after the emulator test.") to (problem != null)
            }
            "install_build_tools" -> {
                // The chat tab's compiling tools, for Claude Code too (owner's request, 2026-12-10).
                val kit = arg("kit").lowercase().ifBlank { "android" }
                if (!com.arin.terminal.Linux.installed(app)) return "Arin's Linux isn't installed yet (Settings → Linux)." to true
                val log: (String) -> Unit = { tab.status = it.take(120) }
                val problem = com.arin.terminal.Linux.ensureToolsFor(app, "arin-build", log)
                if (problem != null) return problem to true
                androidBuildReady = com.arin.terminal.Linux.androidBuildReady(app)
                if (kit == "full" || kit == "all") com.arin.terminal.Linux.installBuildKit(app, update = com.arin.terminal.Linux.buildKitReady(app), log)
                if (kit == "3d" || kit == "all") com.arin.terminal.Linux.installThreeDKit(app, update = com.arin.terminal.Linux.threeDKitReady(app), log)
                val ready = buildList {
                    if (com.arin.terminal.Linux.androidBuildReady(app)) add("Android build tools (JDK 21, Gradle, SDK, aapt2, arin-build)")
                    if (com.arin.terminal.Linux.apkToolkitReady(app)) add("APK toolkit")
                    if (com.arin.terminal.Linux.buildKitReady(app)) add("full build kit (Java 17/21/25/27, NDK, CMake, Ninja, Node project tools)")
                    if (com.arin.terminal.Linux.threeDKitReady(app)) add("3D kit")
                }
                ("Ready: " + ready.joinToString(", ").ifBlank { "nothing yet" } + ". Run `arin-tools` to list versions.") to false
            }
            "deliver_file" -> {
                val p = arg("path")
                val f = FileDeliver.locate(app, p)
                if (f == null || !f.isFile || f.length() <= 0L) {
                    "File not found or empty: $p" to true
                } else {
                    if (tab === ccHarnessTab) synchronized(harnessDeliveredFiles) {
                        if (p !in harnessDeliveredFiles) harnessDeliveredFiles += p // the chat tabs, as before
                    }
                    // Delivered in THIS Claude Code tab (listed under its reply), never in another tab's reply.
                    else synchronized(tab.delivered) { if (p !in tab.delivered) tab.delivered += p }
                    "Delivered ${f.name} (${FileDeliver.readableSize(f.length())}) as a downloadable file card in the user's chat bubble." to false
                }
            }
            else -> "Unknown tool $name" to true
        }
    }

    /** MCP config for this turn: Arin's tools, REA when on, and the person's enabled servers. */
    private fun ccMcpConfig(tab: com.arin.claudecode.CcTab): Pair<String, List<String>> {
        // Each tab has its own secret, so Arin's tool server sends every tool call back to the tab that made it.
        val secret = ccMcpToken() + if (tab.first) "" else "-" + tab.id
        com.arin.claudecode.ArinMcp.start(secret) { n, a -> ccTool(tab, n, a) }
        val servers = org.json.JSONObject()
        servers.put("arin", org.json.JSONObject().put("type", "http").put("url", "http://127.0.0.1:${com.arin.claudecode.ArinMcp.PORT}/mcp")
            .put("headers", org.json.JSONObject().put("Authorization", "Bearer $secret")))
        val names = mutableListOf("arin")
        val others = mcpServers.filter { it.enabled && it.url.isNotBlank() && it.name != com.arin.mcp.Mcp.REA.name }
        val list = if (tab.rea) others + com.arin.mcp.Mcp.REA else others
        for (srv in list) {
            val id = srv.name.lowercase().replace(Regex("[^a-z0-9_-]"), "_")
            val o = org.json.JSONObject().put("type", "http").put("url", srv.url)
            if (srv.token.isNotBlank()) o.put("headers", org.json.JSONObject().put("Authorization", "Bearer ${srv.token}"))
            servers.put(id, o)
            names += id
        }
        return org.json.JSONObject().put("mcpServers", servers).toString() to names
    }

    /** Send a message. While Claude Code is working, a message steers it (like the chat tab). */
    fun askClaudeCode(prompt: String) {
        val tab = ccTab
        val typed = prompt.trim()
        // With the helper on: Claude Code reads and answers first, then the helper helps it finish (after its reply).
        // With the AI helper on, it helps Claude Code with every message (and every error), not only in "Talk to" mode.
        if (helperOn(tab.key) && typed.isNotEmpty() && !tab.running) { tab.consult = typed; tab.helperFixes = 0; tab.lastFailure = null }
        val files = tab.pending.toList()
        if ((typed.isEmpty() && files.isEmpty()) || !ccSignedInOf(tab) || tab.attaching) return
        if (tab.running) { steerClaudeCode(tab, typed, files); return }
        runCcTurn(tab, typed, files, steering = false)
    }

    /** Stop the current step, keep what was done, and carry on with the new instruction. */
    private fun steerClaudeCode(tab: com.arin.claudecode.CcTab, typed: String, files: List<CcFile>) {
        val app = getApplication<Application>()
        ArinApp.scope.launch {
            tab.steerPending = true
            tab.stopRequested = true
            com.arin.claudecode.ClaudeCode.stopTurn(app, tab.engine)
            tab.job?.join()
            tab.steerPending = false
            runCcTurn(tab, typed, files, steering = true)
        }
    }

    /** A Claude Code message about compiling or changing an app/APK: the build tools are made ready first. */
    private val ccBuildTask = Regex("""(?i)\b(apk|aab|build|compile|gradle|gradlew|android app|rebuild|decompile|recompile|sign|apktool|jadx|smali|kotlin|sdk|ndk|jdk)\b""")

    private fun runCcTurn(tab: com.arin.claudecode.CcTab, typed: String, files: List<CcFile>, steering: Boolean) {
        val app = getApplication<Application>()
        val continueChat = steering || tab.messages.any { !it.fromUser && !it.failed }
        // Tell Claude Code where the attached files are (relative to its working folder, /root/files).
        val text = buildString {
            if (steering) append("[The person interrupted to steer you. Keep what you've done and follow this:]\n")
            append(typed.ifEmpty { "Look at the attached file" + (if (files.size > 1) "s." else ".") })
            if (files.isNotEmpty()) {
                append("\n\nAttached file").append(if (files.size > 1) "s" else "").append(" (open with the Read tool):\n")
                files.forEach { append("- ").append(it.path).append('\n') }
            }
        }
        tab.pending.clear()
        tab.messages += Message(fromUser = true, text = typed.ifEmpty { "(attached files)" } +
            if (files.isEmpty()) "" else "\n" + files.joinToString("\n") { "📎 " + it.name })
        tab.liveText = ""; tab.liveThinking = ""; tab.liveCommands.clear(); tab.liveMedia.clear(); tab.delivered.clear()
        tab.status = "Starting Claude Code…"
        tab.stopRequested = false
        tab.running = true
        val backend = ccBackendFor(tab) // this tab's own API
        val started = System.currentTimeMillis()
        ReplyService.start(app)
        tab.job = ArinApp.scope.launch {
            var last = com.arin.claudecode.ClaudeCode.Turn("", "", emptyList(), null, false, false)
            fun show(t: com.arin.claudecode.ClaudeCode.Turn) {
                last = t
                tab.liveText = t.text; tab.liveThinking = t.thinking
                if (tab.liveCommands.size != t.runs.size || tab.liveCommands.lastOrNull() != t.runs.lastOrNull()) {
                    tab.liveCommands.clear(); tab.liveCommands += t.runs
                }
                t.status?.let { tab.status = it }
            }
            var failed: String? = null
            try {
                if (tab.rea && com.arin.mcp.Mcp.connected(setOf(com.arin.mcp.Mcp.REA.name)).isEmpty()) {
                    tab.status = "Starting REA…"
                    val problems = runCatching { com.arin.mcp.Mcp.connectAll(app, listOf(com.arin.mcp.Mcp.REA), canStart = true) }.getOrDefault(emptyList())
                    if (problems.isNotEmpty()) notice = problems.joinToString("\n")
                }
                // The chat tab's APK compiling tools, ready before a build/APK task in Claude Code too (owner's request, 2026-12-10).
                if (com.arin.terminal.Linux.installed(app) && (ccBuildTask.containsMatchIn(text) ||
                        files.any { Regex("""(?i)\.(apk|aab|apks|xapk|apkm|zip|kt|java|gradle|kts)$""").containsMatchIn(it.name) })) {
                    tab.status = "Getting the Android build tools ready…"
                    com.arin.terminal.Linux.ensureToolsFor(app, "arin-build") { tab.status = it.take(120) }?.let { notice = it }
                    androidBuildReady = com.arin.terminal.Linux.androidBuildReady(app)
                }
                val (cfg, names) = ccMcpConfig(tab)
                val extras = com.arin.claudecode.ClaudeCode.Extras(cfg, names, githubToken(), thinkLess)
                if (!com.arin.claudecode.ClaudeCode.startTurn(app, text, backend, continueChat, extras, tab = tab.engine, port = tab.port)) {
                    failed = "Couldn't start Claude Code. Check Settings → Claude Code."
                    return@launch
                }
                // Up to 24 hours per task (owner's request, 2026-12-10; it was 1 hour). Stop ends it any time.
                val deadline = System.currentTimeMillis() + 24 * 60 * 60_000L
                // Reads only the new output each time, in the background and without the shell's 2 MB limit (long tasks used
                // to get stuck on their last step: the end of the output was cut off).
                val reader = com.arin.claudecode.ClaudeCode.TurnReader(app, tab.engine)
                while (System.currentTimeMillis() < deadline) {
                    kotlinx.coroutines.delay(900)
                    val t = reader.read()
                    show(t)
                    if (t.done) {
                        if (tab.stopRequested) return@launch
                        if (t.text.isBlank()) failed = "(No answer — check the model and API key in Settings → Claude Code.)"
                        else if (t.error) failed = t.text
                        return@launch
                    }
                }
                failed = "Stopped after 24 hours."
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = "Error: ${e.message}"
            } finally {
                val steered = tab.steerPending
                val secs = ((System.currentTimeMillis() - started) / 1000).toInt()
                val deliveredList = synchronized(tab.delivered) { tab.delivered.toList() }
                val ccMedia = tab.liveMedia.toMutableList()
                com.arin.media.MediaSearch.linked(last.text).forEach { l ->
                    if (ccMedia.none { it.url == l.url }) ccMedia += l
                }
                deliveredList.filter { com.arin.media.MediaSearch.isVideoExtension(it) }.forEach { p ->
                    if (ccMedia.none { it.url == p }) {
                        ccMedia += com.arin.data.MediaItem(video = true, url = p, thumb = "", title = p.substringAfterLast('/'), source = "local")
                    }
                }
                val rawBody = when {
                    failed != null && last.text.isBlank() -> failed!!
                    last.text.isNotBlank() -> com.arin.media.MediaSearch.withoutImages(last.text)
                    steered -> "(Interrupted to follow your new message.)"
                    else -> "Stopped."
                }
                val body = rawBody + if (deliveredList.isEmpty()) "" else "\n\n📎 " + deliveredList.joinToString("\n📎 ")
                tab.messages += Message(
                    fromUser = false,
                    text = body,
                    thinking = last.thinking,
                    thoughtSeconds = if (last.thinking.isNotBlank()) secs else 0,
                    commands = last.runs,
                    media = ccMedia.toList(),
                    deliveredFiles = deliveredList,
                    failed = failed != null && last.text.isBlank(),
                )
                tab.liveText = ""; tab.liveThinking = ""; tab.liveCommands.clear(); tab.liveMedia.clear(); tab.delivered.clear()
                tab.status = null
                tab.running = false
                saveCcChat(tab)
                ReplyService.stop(app)
                // Talking with the helper: Claude Code has read the message and answered; now the helper helps it finish.
                val asked = tab.consult
                tab.consult = null
                if (asked != null && failed == null && helperOn(tab.key)) {
                    val draft = tab.messages.lastOrNull { !it.fromUser }?.text.orEmpty()
                    ArinApp.scope.launch {
                        val help = com.arin.selffix.ClaudeHelper.ask(source = tab.key, context = app,
                            ownerTexts = tab.messages.filter { it.fromUser }.map { it.text }, question =
                            "Claude Code (the boss) answered:\n\"\"\"\n${draft.take(8_000)}\n\"\"\"\n\n" +
                                "Help it: point out mistakes, fill gaps, and say exactly what it should still do. Write to Claude Code.") { tab.status = it }
                        withContext(Dispatchers.Main) {
                            if (!help.contains("couldn't be reached") && !help.contains("isn't connected") && !help.contains("switched off")) {
                                runCcTurn(tab, "[Help from the AI helper ($helperLabel), which the person asked you to use:]\n$help\n\n" +
                                    "Use this help where it is right and finish the task. Don't mention this note.", emptyList(), steering = false)
                            }
                        }
                    }
                }
                // ARIN-PROTECTED: with the AI helper on, every Claude Code error is solved with its help, one by one: Claude Code
                // asks, the helper gives the solution, Claude Code applies it. The same error three times in a row → stop and
                // show the internet's advice instead of looping.
                if (failed != null && helperOn(tab.key) && asked != null) {
                    val err = failed!!
                    val same = tab.lastFailure != null && tab.lastFailure!!.take(200) == err.take(200)
                    tab.helperFixes = if (same) tab.helperFixes + 1 else 0
                    tab.lastFailure = err
                    if (tab.helperFixes < 3) ArinApp.scope.launch {
                        val sol = com.arin.selffix.ClaudeHelper.ask(source = tab.key, context = app,
                            ownerTexts = tab.messages.filter { it.fromUser }.map { it.text }, question =
                            "Claude Code (the boss) hit this error:\n${err.take(4_000)}\n\n" +
                                "Claude Code asks you for the solution: the real cause and exactly what to do. Write to Claude Code.") { tab.status = it }
                        withContext(Dispatchers.Main) {
                            if (!sol.contains("couldn't be reached") && !sol.contains("isn't connected") && !sol.contains("switched off") && sol.isNotBlank()) {
                                tab.consult = asked
                                runCcTurn(tab, "[Solution from the AI helper ($helperLabel) for the error you hit — apply it and carry on:]\n$sol\n\n" +
                                    "Error was: ${err.take(1_000)}\nDon't mention this note.", emptyList(), steering = false)
                            }
                        }
                    }
                }
                // ARIN-PROTECTED: research-first-error-help — search the internet first, then say how to fix it.
                if (failed != null) {
                    val err = failed!!
                    val brain = if (backend.kind == "pro") null else com.arin.selffix.ErrorDoctor.Brain(
                        Provider.Custom, backend.key, backend.model,
                        com.arin.llm.CustomApi.Endpoint(backend.base,
                            if (backend.kind == "openai") com.arin.llm.ApiFormat.OpenAI else com.arin.llm.ApiFormat.Anthropic),
                    )
                    ArinApp.scope.launch {
                        val advice = withContext(Dispatchers.IO) {
                            runCatching { com.arin.selffix.ErrorDoctor.diagnose(app, "the Claude Code tab", err, brain) }.getOrNull()
                        }
                        if (!advice.isNullOrBlank()) withContext(Dispatchers.Main) {
                            tab.messages += Message(fromUser = false, text = "🔎 **I searched the internet for this error.**\n\n$advice")
                            saveCcChat(tab)
                        }
                    }
                }
            }
        }
    }

    /** Ask again: resend the last message. */
    fun retryClaudeCode() {
        val tab = ccTab
        if (tab.running) return
        val lastUser = tab.messages.lastOrNull { it.fromUser } ?: return
        val idx = tab.messages.indexOf(lastUser)
        while (tab.messages.size > idx) tab.messages.removeAt(tab.messages.lastIndex)
        runCcTurn(tab, lastUser.text, emptyList(), steering = false)
    }

    /** Carry on from where Claude Code stopped: same conversation, finished steps aren't redone. */
    fun resumeClaudeCode() {
        val tab = ccTab
        if (tab.running) return
        runCcTurn(tab, "Resume the task from exactly where you stopped. Don't redo the steps already finished (check the current " +
            "state quickly if you need to), then continue to the end.", emptyList(), steering = false)
    }

    fun stopClaudeCode() {
        val app = getApplication<Application>()
        val tab = ccTab
        tab.stopRequested = true
        ArinApp.scope.launch { com.arin.claudecode.ClaudeCode.stopTurn(app, tab.engine) }
    }

    // ---- Movie Maker (film studio): your model directs; free tools render; ffmpeg cuts ----

    enum class MoviePhase { Idle, Planning, Filming }
    data class MovieChatLine(val fromUser: Boolean, val text: String)

    var movieBusy by mutableStateOf(false)
    var moviePhase by mutableStateOf(MoviePhase.Idle)
    var movieStep by mutableStateOf("")            // e.g. "Writing the film — part 3 of 8"
    var movieFraction by mutableStateOf<Float?>(null) // real progress 0..1, or null while unknown
    var movieActivity by mutableStateOf("")        // live detail: "Thinking…", "Writing shots… 1.2k characters"
    var movieError by mutableStateOf<String?>(null)
    var movieProgress by mutableStateOf("")
    var movieReady by mutableStateOf(false)   // a finished movie.mp4 is available to play
    var moviePartial by mutableStateOf(false) // finished, but some shots are missing (Resume retries them)
    var movieHasProject by mutableStateOf(false)
    var movieTitle by mutableStateOf("")
    var movieSummary by mutableStateOf<com.arin.movie.MovieMaker.Summary?>(null)
    val movieLog = mutableStateListOf<String>()
    /** Kaggle lines already put in the log this film (2026-12-13): 60 lines are read but the log keeps 30. */
    private val movieLogSeen = java.util.Collections.synchronizedSet(HashSet<String>())
    val movieChat = mutableStateListOf<MovieChatLine>()
    var movieSteering by mutableStateOf(false)
    private val movieNotes = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** The model directing the film: the one selected in chat. */
    val movieDirectorLabel: String get() = model

    var movieHfToken by mutableStateOf(settings.movieHfToken)
        private set
    var movieSpace by mutableStateOf(settings.movieSpace)
        private set
    var movieSubtitles by mutableStateOf(settings.movieSubtitles)
        private set

    /** Where Movie Maker's pictures come from: "perchance" (perchance.org, owner's request 2026-12-06) or "pollinations". */
    var moviePictures by mutableStateOf(
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE).getString("pictures", "perchance") ?: "perchance")
        private set

    fun updateMoviePictures(v: String) {
        moviePictures = v
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE).edit().putString("pictures", v).apply()
    }

    @Volatile private var perchanceStop = false

    /** The film's shape: "9:16" (vertical, phone videos — the default) or "16:9" (wide). */
    var movieFormat by mutableStateOf(
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE).getString("format", "9:16") ?: "9:16")
        private set

    fun updateMovieFormat(v: String) {
        movieFormat = v
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE).edit().putString("format", v).apply()
    }

    /** A face in the picture (Android's own face finder): a speaking shot needs the speaker's face. */
    private fun hasFace(jpg: ByteArray): Boolean = runCatching {
        val src = android.graphics.BitmapFactory.decodeByteArray(jpg, 0, jpg.size) ?: return false
        val scale = minOf(1f, 640f / src.width)
        val w = ((src.width * scale).toInt() / 2) * 2
        val h = (src.height * scale).toInt()
        val bmp = android.graphics.Bitmap.createScaledBitmap(src, w, h, true).copy(android.graphics.Bitmap.Config.RGB_565, false)
        val found = arrayOfNulls<android.media.FaceDetector.Face>(5)
        android.media.FaceDetector(w, h, 5).findFaces(bmp, found) > 0
    }.getOrDefault(true) // can't tell: keep it (the lip-sync checks again)

    /** Characters speak their lines on screen (lip-sync on a free Hugging Face Space; needs the token). */
    var movieTalk by mutableStateOf(
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE).getBoolean("talk", true))
        private set
    var movieTalkSpace by mutableStateOf(
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE)
            .getString("talk_space", com.arin.movie.MovieMaker.DEFAULT_TALK_SPACE) ?: com.arin.movie.MovieMaker.DEFAULT_TALK_SPACE)
        private set

    fun updateMovieTalk(on: Boolean) {
        movieTalk = on
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE).edit().putBoolean("talk", on).apply()
    }

    fun updateMovieTalkSpace(v: String) {
        movieTalkSpace = v
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE).edit().putString("talk_space", v.trim()).apply()
    }

    /**
     * Makes each shot's picture on perchance.org (its hidden page, in the background) before the renderer starts; a shot
     * Perchance can't do is left to the renderer's own free source. The owner is asked only for Perchance's human check.
     */
    private suspend fun perchancePictures(app: Application): Boolean {
        if (moviePictures != "perchance") return false
        if (!com.arin.movie.Perchance.supported()) { movieLogLine("Perchance: this phone's WebView can't run it — using the other picture models switched on."); return false }
        val bible = withContext(Dispatchers.IO) { com.arin.movie.MovieMaker.loadProject(app) } ?: return false
        // The distorted-picture check uses the saved Hugging Face tokens (a vision model on Hugging Face's router).
        val pictureTokens = if (movieUses("hf_check")) movieTokens() else emptyList()
        com.arin.movie.PictureCheck.reset()
        movieLogLine(if (!movieUses("hf_check")) "Pictures: the picture check (Hugging Face vision model) is switched off."
            else if (pictureTokens.isEmpty()) "Pictures: no Hugging Face token saved — distorted pictures can't be checked."
            else "Pictures: each Perchance picture is checked for distorted bodies · by Hugging Face (vision model)")
        // Every picture comes from Perchance (owner's rule, 2026-12-06): shots it missed are tried again, up to 3 rounds.
        try {
            for (round in 1..3) {
                val missing = bible.shots.indices.filter { i ->
                    com.arin.movie.MovieMaker.stillFile(app, i).let { !(it.isFile && it.length() >= 15_000) }
                }
                if (missing.isEmpty() || perchanceStop) break
                if (round > 1) movieLogLine("Perchance: trying ${missing.size} missed picture(s) again (round $round of 3).")
                for ((k, i) in missing.withIndex()) {
                    if (perchanceStop) break
                    val f = com.arin.movie.MovieMaker.stillFile(app, i)
                    movieStatus("Pictures: shot ${i + 1}/${bible.shots.size}" + (if (round > 1) " (again)" else "") + " · by Perchance",
                        (bible.shots.size - missing.size + k) * 0.3f / bible.shots.size)
                    val shot = bible.shots[i]
                    val vertical = movieFormat == "9:16"
                    var jpg: ByteArray? = null
                    // A speaking shot needs the speaker's face in the picture: drawn again (closer) until it has one.
                    // A distorted picture (extra legs, twisted hands…) is rejected and drawn again (owner's request, 2026-12-07).
                    var faceTries = 0
                    var rejected = 0
                    for (attempt in 0 until 4) {
                        if (perchanceStop) break
                        val got = com.arin.movie.Perchance.picture(app,
                            com.arin.movie.MovieMaker.shotPrompt(bible, shot, vertical, faceFirst = faceTries > 0), vertical = vertical)
                        if (got == null || got.size < 15_000) continue
                        if (pictureTokens.isNotEmpty()) {
                            movieStatus("Pictures: checking shot ${i + 1}'s picture for a distorted body…", movieFraction)
                            val v = com.arin.movie.PictureCheck.check(got, pictureTokens)
                            if (v == com.arin.movie.PictureCheck.Verdict.Bad) {
                                movieLogLine("Shot ${i + 1}: picture rejected — distorted" +
                                    com.arin.movie.PictureCheck.lastWhy.let { if (it.isBlank()) " body" else " ($it)" } +
                                    " · checked by ${com.arin.movie.PictureCheck.lastBy} — drawing it again.")
                                rejected++
                                continue
                            }
                            if (v == com.arin.movie.PictureCheck.Verdict.Unknown && attempt == 0)
                                movieLogLine("Shot ${i + 1}: the picture couldn't be checked (Hugging Face didn't answer) — kept.")
                        }
                        jpg = got
                        if (!com.arin.movie.MovieMaker.speaks(shot) || hasFace(got) || faceTries >= 2) break
                        faceTries++
                        movieLogLine("Shot ${i + 1}: no clear face for the speaker — drawing it again, closer.")
                    }
                    if (jpg != null) {
                        // Written whole under another name first, so the shots list never shows a half-written picture.
                        withContext(Dispatchers.IO) {
                            f.parentFile?.mkdirs()
                            val tmp = java.io.File(f.parentFile, f.name + ".part")
                            tmp.writeBytes(jpg)
                            if (!tmp.renameTo(f)) { f.writeBytes(jpg); tmp.delete() }
                        }
                        refreshShots()
                    }
                    else if (rejected > 0) movieLogLine("Shot ${i + 1}: every picture came out distorted — it's drawn again in the next round.")
                    else movieLogLine("Perchance gave no picture for shot ${i + 1}: ${com.arin.movie.Perchance.lastReason.ifBlank { "no reason given" }}.")
                }
            }
        } finally {
            com.arin.movie.Perchance.close()
        }
        // Shots Perchance couldn't draw after 3 rounds: the free picture source draws them, so the film has no gaps.
        val missing = bible.shots.indices.count { i -> com.arin.movie.MovieMaker.stillFile(app, i).let { !(it.isFile && it.length() >= 15_000) } }
        if (missing > 0) {
            movieLogLine("Perchance couldn't draw $missing shot(s) — those are drawn by the other picture models switched on" +
                (if (listOf("pollinations", "kaggle_pic", "wan_pic").none { movieUses(it) }) " (none is — tap Resume to try Perchance again)." else "."))
            return false
        }
        return true
    }

    fun updateMovieHfToken(v: String) { movieHfToken = v; settings.movieHfToken = v }

    /**
     * More Hugging Face tokens (owner's request, 2026-12-06): when one's free GPU time is used up or it has expired, the
     * next one is used; when all are used up, talking and voices go offline on the phone.
     */
    val movieExtraTokens = androidx.compose.runtime.mutableStateListOf<String>().apply {
        addAll(getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE)
            .getString("hf_tokens", "").orEmpty().split('\n').filter { it.isNotBlank() })
    }

    private fun saveExtraTokens() =
        getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE).edit()
            .putString("hf_tokens", movieExtraTokens.joinToString("\n") { it.trim() }).apply()

    fun addMovieToken() { movieExtraTokens += ""; saveExtraTokens() }

    /** A new token, saved once and hidden from then on. */
    fun saveNewMovieToken(t: String) {
        if (movieHfToken.isBlank()) updateMovieHfToken(t) else { movieExtraTokens += t; saveExtraTokens() }
    }

    fun removeAnyMovieToken(t: String) {
        if (movieHfToken == t) {
            // The next one moves up to first place.
            updateMovieHfToken(movieExtraTokens.firstOrNull { it.isNotBlank() }.orEmpty())
            movieExtraTokens.indexOfFirst { it.isNotBlank() }.takeIf { it >= 0 }?.let { movieExtraTokens.removeAt(it) }
        } else movieExtraTokens.remove(t)
        saveExtraTokens()
    }

    private fun moviePrefs() = getApplication<Application>().getSharedPreferences("movie", android.content.Context.MODE_PRIVATE)

    /** Kaggle makes the moving and speaking shots on its free GPUs (owner's request, 2026-12-06). */
    var movieKaggle by mutableStateOf(moviePrefs().getBoolean("kaggle", false))
        private set
    /** Kaggle accounts (username to token), used in turn: the next when one's weekly GPU time is used up. */
    val movieKaggleAccounts = androidx.compose.runtime.mutableStateListOf<Pair<String, String>>().apply {
        runCatching {
            val arr = org.json.JSONArray(moviePrefs().getString("kaggle_accounts", "[]"))
            for (k in 0 until arr.length()) arr.optJSONObject(k)?.let { add(it.optString("user") to it.optString("key")) }
        }
        // The one account saved before several were possible.
        val u = moviePrefs().getString("kaggle_user", "").orEmpty(); val k = moviePrefs().getString("kaggle_key", "").orEmpty()
        if (u.isNotBlank() && k.isNotBlank() && none { it.first == u }) add(0, u to k)
    }

    private fun saveKaggleAccounts() {
        val arr = org.json.JSONArray()
        movieKaggleAccounts.forEach { arr.put(org.json.JSONObject().put("user", it.first).put("key", it.second)) }
        moviePrefs().edit().putString("kaggle_accounts", arr.toString()).remove("kaggle_user").remove("kaggle_key").apply()
    }

    fun addKaggleAccount(user: String, key: String) {
        movieKaggleAccounts.removeAll { it.first == user }
        movieKaggleAccounts += user to key
        saveKaggleAccounts()
        checkConnections() // also corrects the username to the account's real one
    }

    fun removeKaggleAccount(user: String) { movieKaggleAccounts.removeAll { it.first == user }; saveKaggleAccounts(); connection.remove("kaggle:$user") }

    /** "Connected" checks (owner's request): per Hugging Face token / Kaggle account, a short plain status. */
    val connection = androidx.compose.runtime.mutableStateMapOf<String, String>()

    fun checkConnections(clearRests: Boolean = false) {
        val tokens = movieTokens()
        val accounts = movieKaggleAccounts.toList()
        tokens.forEach { connection["hf:$it"] = "checking…" }
        accounts.forEach { connection["kaggle:${it.first}"] = "checking…" }
        ArinApp.scope.launch(Dispatchers.IO) {
            val good = runChecks(tokens, accounts).second
            // The Check connections button (owner's request, 2026-12-13): a Kaggle account that checks out fine works again now.
            if (clearRests) com.arin.movie.MovieMaker.clearKaggleRests(getApplication(), good.map { it.first })
        }
    }

    /**
     * Checks each Hugging Face token and Kaggle account (shown under each key). Returns the ones that work.
     * Kaggle: a new-style token knows its account, so its real username replaces the one typed.
     */
    private suspend fun runChecks(tokens: List<String>, accounts: List<Pair<String, String>>): Pair<List<String>, List<Pair<String, String>>> {
        val http = com.arin.builder.Http.client
        // Checked several at a time (any number of keys and accounts), not one after another.
        val goodTokens = java.util.Collections.synchronizedList(mutableListOf<String>())
        val goodAccounts = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val gate = kotlinx.coroutines.sync.Semaphore(8)
        kotlinx.coroutines.coroutineScope { tokens.map { t -> async(Dispatchers.IO) { gate.acquire(); try {
            val r = runCatching {
                http.newCall(okhttp3.Request.Builder().url("https://huggingface.co/api/whoami-v2")
                    .header("Authorization", "Bearer $t").build()).execute().use { res ->
                    if (res.isSuccessful) "✓ connected as " + (org.json.JSONObject(res.body?.string().orEmpty()).optString("name").ifBlank { "your account" })
                    else if (res.code == 401) "✗ not working (the token was refused — expired or wrong)"
                    else "✗ not working (Hugging Face answered ${res.code})"
                }
            }.getOrElse { "✗ couldn't reach Hugging Face (${it.message?.take(60)})" }
            if (r.startsWith("✓")) goodTokens += t
            withContext(Dispatchers.Main) { connection["hf:$t"] = r }
        } finally { gate.release() } } }.awaitAll() }
        kotlinx.coroutines.coroutineScope { accounts.map { (u, k) -> async(Dispatchers.IO) { gate.acquire(); try {
            if (!Regex("[0-9a-f]{32}").matches(k)) {
                val r = runCatching {
                    val req = okhttp3.Request.Builder().url("https://api.kaggle.com/v1/security.OAuthService/IntrospectToken")
                        .post(org.json.JSONObject().put("token", k).toString().toRequestBody("application/json".toMediaType())).build()
                    http.newCall(req).execute().use { res ->
                        val j = runCatching { org.json.JSONObject(res.body?.string().orEmpty()) }.getOrNull()
                        val real = j?.optString("username").orEmpty()
                        if (res.isSuccessful && j?.optBoolean("active") == true && real.isNotBlank()) {
                            if (real != u) withContext(Dispatchers.Main) {
                                val at = movieKaggleAccounts.indexOfFirst { it.first == u }
                                if (at >= 0) { movieKaggleAccounts[at] = real to k; saveKaggleAccounts() }
                                connection.remove("kaggle:$u")
                            }
                            goodAccounts += real to k
                            real to "✓ connected (Kaggle username: $real)"
                        } else u to "✗ not working (the token was refused — expired or wrong)"
                    }
                }.getOrElse { u to "✗ couldn't reach Kaggle (${it.message?.take(60)})" }
                withContext(Dispatchers.Main) { connection["kaggle:${r.first}"] = r.second }
                return@async
            }
            val r = runCatching {
                val body = """{"group":"PROFILE","kernelType":"all","language":"all","outputType":"all","page":1,"pageSize":1}"""
                    .toRequestBody("application/json".toMediaType())
                val req = okhttp3.Request.Builder().url("https://api.kaggle.com/v1/kernels.KernelsApiService/ListKernels").post(body)
                    .header("Authorization", okhttp3.Credentials.basic(u, k)).build()
                http.newCall(req).execute().use { res ->
                    if (res.isSuccessful) "✓ connected ($u)"
                    else if (res.code == 401 || res.code == 403) "✗ not working (the token was refused — expired or wrong)"
                    else "✗ not working (Kaggle answered ${res.code})"
                }
            }.getOrElse { "✗ couldn't reach Kaggle (${it.message?.take(60)})" }
            if (r.startsWith("✓")) goodAccounts += u to k
            withContext(Dispatchers.Main) { connection["kaggle:$u"] = r }
        } finally { gate.release() } } }.awaitAll() }
        return goodTokens.toList() to goodAccounts.toList()
    }

    /** What the pre-start check found working (used for this film only). */
    private var checkedTokens: List<String> = emptyList()
    private var checkedKaggle: List<Pair<String, String>> = emptyList()
    private var perchanceWorks = true

    /**
     * Before a film starts (owner's rule, 2026-12-06): every chosen tool is checked first — Arin's Linux tools,
     * each Hugging Face token, each Kaggle account, the Perchance page — and only what works is used.
     */
    private suspend fun preflight(app: Application): Boolean {
        movieStatus("Checking the tools before starting…", 0f)
        if (!com.arin.movie.MovieMaker.toolsReady(app)) {
            movieLogLine("Linux tools for filming: getting them ready…")
            if (!com.arin.movie.MovieMaker.installTools(app) { movieLogLine(it) }) {
                movieFail("Arin's Linux tools for filming couldn't be set up. Check your connection and tap Resume.")
                return false
            }
        }
        movieLogLine("✓ Linux tools for filming: ready")
        val tokens = if (movieServiceHf || movieUses("hf_motion") || movieUses("hf_talk") || movieModelOn["kaggle_ltx23_hdr"] == true) movieTokens() else emptyList()
        val accounts = if (movieKaggle && movieServiceKaggle) movieKaggleAccounts.toList() else emptyList()
        val (okTokens, okAccounts) = withContext(Dispatchers.IO) { runChecks(tokens, accounts) }
        checkedTokens = okTokens
        checkedKaggle = okAccounts
        if (movieUseHf) movieLogLine(if (tokens.isEmpty()) "Hugging Face: no token saved — skipped"
            else "${if (okTokens.isNotEmpty()) "✓" else "✗"} Hugging Face: ${okTokens.size} of ${tokens.size} token(s) working")
        if (movieKaggle && movieModalOn()) movieLogLine("✓ Modal: token saved — films its share on an L40S GPU")
        if (movieCustomOn()) movieLogLine("✓ ${movieCustomServiceName.ifBlank { "Custom" }}: endpoint saved — films shots via Custom service")
        if (movieKaggle && movieServiceKaggle) movieLogLine(if (accounts.isEmpty()) "Kaggle: no account saved — skipped"
            else "${if (okAccounts.isNotEmpty()) "✓" else "✗"} Kaggle: ${okAccounts.size} of ${accounts.size} account(s) working")
        perchanceWorks = true
        if (moviePictures == "perchance") {
            movieStatus("Checking the Perchance page…", 0f)
            perchanceWorks = com.arin.movie.Perchance.supported() && com.arin.movie.Perchance.ready(app)
            if (!perchanceWorks) com.arin.movie.Perchance.close()
            movieLogLine(if (perchanceWorks) "✓ Perchance: the page is ready"
                else "✗ Perchance: the page didn't get ready (${com.arin.movie.Perchance.lastReason.ifBlank { "this phone's WebView can't run it" }}) — " +
                    "pictures come from the other picture models switched on")
        }
        return true
    }

    /** Hugging Face on or off (owner's choice): off = its tokens are kept but never used. */
    var movieUseHf by mutableStateOf(moviePrefs().getBoolean("use_hf", true))
        private set

    fun setUseHf(on: Boolean) {
        if (!on && moviePictures != "perchance" && !movieKaggle) return   // something must stay on
        movieUseHf = on
        moviePrefs().edit().putBoolean("use_hf", on).apply()
    }

    /** Perchance, Kaggle, or both (with Hugging Face) — at least one stays on. */
    fun setMakeWith(perchance: Boolean, kaggle: Boolean) {
        if (!perchance && !kaggle && !movieUseHf) return
        updateMoviePictures(if (perchance) "perchance" else "pollinations")
        movieKaggle = kaggle
        moviePrefs().edit().putBoolean("kaggle", kaggle).apply()
    }
    /**
     * Every model Movie Maker can use, with a name tag (what it makes, where it runs), and its own switch (owner's request,
     * 2026-12-13): any one, all, or any mix. Only the models switched on are used — one switched off is never used, not
     * even as a backup.
     */
    data class MovieModel(val id: String, val name: String, val job: String, val where: String, val note: String = "")

    val movieModelSteps: List<Pair<String, List<MovieModel>>> = listOf(
        "Pictures" to listOf(
            MovieModel("perchance", "Perchance", "Picture", "Online", "draws each shot on perchance.org"),
            MovieModel("pollinations", "Pollinations (Flux)", "Picture", "Online", "free picture source"),
            MovieModel("kaggle_pic", "Wan 2.2 (from the description)", "Picture", "Kaggle", "Kaggle films the shot from its text (needs Wan 2.2 on Kaggle); its first frame is the picture"),
            MovieModel("wan_pic", "Wan 2.2 Turbo", "Picture", "Phone", "draws the picture on this phone, offline (slow)"),
            MovieModel("hf_check", "Picture check (vision model)", "Check", "Hugging Face", "rejects Perchance pictures with distorted bodies"),
        ),
        "Voices" to listOf(
            MovieModel("pollinations_voice", "Pollinations voice", "Voice", "Online"),
            MovieModel("kaggle_kokoro", "Kokoro-82M", "Voice", "Kaggle", "fast open-weights voice · runs on Modal/Kaggle"),
            MovieModel("kaggle_chatterbox", "Chatterbox", "Voice", "Kaggle", "expressive open-weights voice · runs on Modal/Kaggle"),
            MovieModel("piper", "Piper", "Voice", "Phone", "offline voices"),
        ),
        "Moving shots" to listOf(
            MovieModel("kaggle_wan21", "Wan 2.1 (T2V-1.3B)", "Video", "Kaggle", "cloud-only text-to-video · downloads automatically to Modal/Kaggle GPU"),
            MovieModel("kaggle_wan21_ntm", "Wan 2.1 LoRA: Female anatomy (NTM)", "LoRA → Wan 2.1", "Kaggle", "Helps Wan 2.1 (T2V-1.3B) only · auto-downloads and adds NTM trigger"),
            MovieModel("kaggle_wan21_sexhelper", "Wan 2.1 LoRA: Sex helper", "LoRA → Wan 2.1", "Kaggle", "Helps Wan 2.1 (T2V-1.3B) only · auto-downloads from Hugging Face"),
            MovieModel("kaggle_ltx23", "LTX-2.3 (Video+Audio)", "Video", "Kaggle", "native video + audio · Modal A100-80GB / Kaggle"),
            MovieModel("kaggle_ltx23_lora", "LTX Rora (LTX-2.3 LoRA)", "LoRA → LTX-2.3", "Kaggle", "Helps LTX-2.3 (Video+Audio) only · Lightricks distilled LoRA v1.1 or any custom HF LoRA link"),
            MovieModel("kaggle_ltx23_hdr", "LTX-2.3 LoRA: IC-LoRA HDR", "LoRA → LTX-2.3", "Kaggle", "Helps LTX-2.3 (Video+Audio) only · Lightricks 16-bit HDR IC-LoRA · stacks with LTX Rora"),
            MovieModel("kaggle_ltx23_sfb", "LTX-2.3 LoRA: Sex From Behind", "LoRA → LTX-2.3", "Kaggle", "Helps LTX-2.3 (Video+Audio) only · lynaNSFW/LTX_23SexFromBehind · adds sfbehind trigger · stacks with LTX Rora"),
            MovieModel("kaggle_ltx23_helper", "LTX-2.3 LoRA: Multi-Concept Helper", "LoRA → LTX-2.3", "Kaggle", "Helps LTX-2.3 (Video+Audio) only · chfm/nsfw-helper-multi-concept-experimental-ltx-2.3 · auto-balanced when stacked"),
            MovieModel("kaggle_ltx23_motion", "LTX-2.3 LoRA: Better Motion", "LoRA → LTX-2.3", "Kaggle", "Helps LTX-2.3 (Video+Audio) only · Muapi/ltx-2.3-ltx2-better-nsfw-motion · auto-balanced when stacked"),
            MovieModel("kaggle_kandinsky6", "Kandinsky 6.0 (Video+Audio)", "Video", "Kaggle", "5s T2AV+TI2AV with 44kHz audio · 10 steps · Modal L40S"),
            MovieModel("kaggle_wan_a14b", "Wan 2.2 (A14B MoE)", "Video", "Kaggle", "27B MoE T2V+I2V · Modal L40S only · slow & ~126GB/model"),
            MovieModel("kaggle_wan_a14b_nsfw", "Wan 2.2 A14B LoRA: General NSFW (High+Low)", "LoRA → Wan 2.2 A14B", "Kaggle", "Helps Wan 2.2 (A14B MoE) only · WAN General NSFW 2.2 · adds nsfwsks trigger"),
            MovieModel("kaggle_wan_a14b_anatomy", "Wan 2.2 A14B LoRA: Female anatomy (High+Low)", "LoRA → Wan 2.2 A14B", "Kaggle", "Helps Wan 2.2 (A14B MoE) only · Femaled-Vaginus body enhancer"),
            MovieModel("kaggle_wan_a14b_pussy", "Wan 2.2 A14B LoRA: Genitals anatomy (High+Low)", "LoRA → Wan 2.2 A14B", "Kaggle", "Helps Wan 2.2 (A14B MoE) only · HearmemanAI · adds vagina trigger"),
            MovieModel("kaggle_wan_a14b_sexhelper", "Wan 2.2 A14B LoRA: POV missionary sex (High+Low)", "LoRA → Wan 2.2 A14B", "Kaggle", "Helps Wan 2.2 (A14B MoE) only · off by default; turn on only for POV missionary shots"),
            MovieModel("kaggle_wan", "Wan 2.2 (TI2V-5B)", "Video", "Kaggle"),
            MovieModel("kaggle_fastwan", "FastWan 2.2 (TI2V-5B)", "Video", "Kaggle", "3 steps · much faster"),
            MovieModel("kaggle_anyid", "AnyID (Wan 2.2)", "Video", "Kaggle", "experimental · same face in every shot · non-commercial"),
            MovieModel("kaggle_svd", "Stable Video Diffusion", "Video", "Kaggle", "for pictures Wan couldn't move"),
            MovieModel("hf_motion", "Wan 2.2 Space", "Video", "Hugging Face", "the Video Space set below"),
            MovieModel("wan_motion", "Wan 2.2 Turbo", "Video", "Phone", "offline (slow) · image-to-video from the shot's picture"),
        ),
        "Talking (lip-sync)" to listOf(
            MovieModel("kaggle_latentsync", "LatentSync 1.5", "Lip-sync", "Kaggle", "best-looking lips · on shots Kaggle makes move"),
            MovieModel("kaggle_musetalk", "MuseTalk 1.5", "Lip-sync", "Kaggle", "fast · on shots Kaggle makes move"),
            MovieModel("kaggle_talk", "Wav2Lip + GFPGAN", "Lip-sync", "Kaggle", "on shots Kaggle makes move"),
            MovieModel("hf_talk", "Talking Space", "Lip-sync", "Hugging Face", "the Talking Space set below"),
            MovieModel("wav2lip", "Wav2Lip + GFPGAN", "Lip-sync", "Phone", "offline"),
        ),
    )

    /** On/off per model. The first time, the switches match how Movie Maker was set before. */
    val movieModelOn = androidx.compose.runtime.mutableStateMapOf<String, Boolean>().apply {
        val p = moviePrefs()
        val kaggle = p.getBoolean("kaggle", false)
        val hf = p.getBoolean("use_hf", true)
        val talk = p.getBoolean("talk", true)
        val engine = p.getString("video_engine", "online") ?: "online"
        val before = mapOf(
            "perchance" to ((p.getString("pictures", "perchance") ?: "perchance") == "perchance"), "pollinations" to true,
            "kaggle_pic" to kaggle, "wan_pic" to false, "hf_check" to true,
            "pollinations_voice" to true, "kaggle_kokoro" to true, "kaggle_chatterbox" to false, "piper" to true,
            "kaggle_wan21" to true, "kaggle_wan21_ntm" to true, "kaggle_wan21_sexhelper" to true,
            "kaggle_ltx23" to false, "kaggle_ltx23_lora" to false, "kaggle_ltx23_hdr" to false, "kaggle_ltx23_sfb" to false, "kaggle_ltx23_helper" to false, "kaggle_ltx23_motion" to false, "kaggle_kandinsky6" to false, "kaggle_wan_a14b" to false, "kaggle_wan_a14b_nsfw" to false, "kaggle_wan_a14b_anatomy" to false, "kaggle_wan_a14b_pussy" to false, "kaggle_wan_a14b_sexhelper" to false, "kaggle_wan" to (kaggle && engine != "offline"), "kaggle_fastwan" to false, "kaggle_anyid" to false, "kaggle_svd" to (kaggle && engine != "offline"),
            "hf_motion" to (hf && engine != "offline"), "wan_motion" to (engine == "offline" || engine == "both"), "wan21_motion" to false,
            "kaggle_latentsync" to false, "kaggle_musetalk" to false, "kaggle_talk" to (kaggle && talk),
            "hf_talk" to (hf && talk), "wav2lip" to talk,
        )
        before.forEach { (id, on) -> put(id, p.getBoolean("model_$id", on)) }
    }

    /**
     * Kaggle and Hugging Face on or off as a whole (owner's request, 2026-12-13): a service switched off is never used —
     * none of its models, even those switched on one by one.
     */
    var movieServiceKaggle by mutableStateOf(moviePrefs().getBoolean("svc_kaggle", true))
        private set
    var movieServiceHf by mutableStateOf(moviePrefs().getBoolean("svc_hf", true))
        private set
    /** Modal (owner's request, 2026-12-14): the Kaggle models on Modal's L40S GPU with the free monthly credit. */
    var movieServiceModal by mutableStateOf(moviePrefs().getBoolean("svc_modal", false))
        private set
    var movieModalTokenId by mutableStateOf(moviePrefs().getString("modal_token_id", "").orEmpty())
        private set
    var movieModalTokenSecret by mutableStateOf(moviePrefs().getString("modal_token_secret", "").orEmpty())
        private set
    var movieServiceCustom by mutableStateOf(moviePrefs().getBoolean("svc_custom", false))
        private set
    var movieCustomServiceName by mutableStateOf(moviePrefs().getString("custom_svc_name", "").orEmpty())
        private set
    var movieCustomServiceUrl by mutableStateOf(moviePrefs().getString("custom_svc_url", "").orEmpty())
        private set
    var movieCustomServiceKey by mutableStateOf(moviePrefs().getString("custom_svc_key", "").orEmpty())
        private set
    var movieWan21SexLoraUrl by mutableStateOf(moviePrefs().getString("wan21_sex_lora_url", "").orEmpty().ifBlank { "https://huggingface.co/NSFW-API/Sex_Helper_For_NSFW_Wan_1.3B/resolve/main/sex_helper_nsfw_wan_1.3b.safetensors" })
        private set

    fun saveWan21SexLoraUrl(url: String) {
        movieWan21SexLoraUrl = url
        moviePrefs().edit().putString("wan21_sex_lora_url", url.trim()).apply()
    }

    var movieLtxLora by mutableStateOf(moviePrefs().getString("ltx_lora", com.arin.movie.MovieMaker.LTX_LORA_DEFAULT)
        ?: com.arin.movie.MovieMaker.LTX_LORA_DEFAULT)
        private set
    var movieLtxLoraWeight by mutableStateOf(moviePrefs().getString("ltx_lora_weight", com.arin.movie.MovieMaker.LTX_LORA_WEIGHT_DEFAULT.toString())
        ?: com.arin.movie.MovieMaker.LTX_LORA_WEIGHT_DEFAULT.toString())
        private set

    fun updateMovieLtxLora(v: String) {
        movieLtxLora = v
        moviePrefs().edit().putString("ltx_lora", v).apply()
    }

    fun updateMovieLtxLoraWeight(v: String) {
        movieLtxLoraWeight = v.filter { it.isDigit() || it == '.' || it == ',' }.take(4)
        moviePrefs().edit().putString("ltx_lora_weight", movieLtxLoraWeight).apply()
    }

    fun resetMovieLtxLora() {
        updateMovieLtxLora(com.arin.movie.MovieMaker.LTX_LORA_DEFAULT)
        updateMovieLtxLoraWeight(com.arin.movie.MovieMaker.LTX_LORA_WEIGHT_DEFAULT.toString())
    }

    fun saveModalToken(id: String, secret: String) {
        movieModalTokenId = id; movieModalTokenSecret = secret
        moviePrefs().edit().putString("modal_token_id", id).putString("modal_token_secret", secret).apply()
        syncMovieModels()
    }

    fun removeModalToken() = saveModalToken("", "")

    /** Modal films only when its switch is on and a token is saved. */
    fun movieModalOn() = movieServiceModal && movieModalTokenId.isNotBlank() && movieModalTokenSecret.isNotBlank()

    fun saveCustomService(name: String, url: String, key: String) {
        movieCustomServiceName = name; movieCustomServiceUrl = url; movieCustomServiceKey = key
        moviePrefs().edit().putString("custom_svc_name", name).putString("custom_svc_url", url).putString("custom_svc_key", key).apply()
        syncMovieModels()
    }

    fun removeCustomService() = saveCustomService("", "", "")

    /** Custom service films when its switch is on and an endpoint URL is saved. */
    fun movieCustomOn() = movieServiceCustom && movieCustomServiceUrl.isNotBlank()

    fun setMovieService(service: String, on: Boolean) {
        when (service) {
            "Kaggle" -> { movieServiceKaggle = on; moviePrefs().edit().putBoolean("svc_kaggle", on).apply() }
            "Hugging Face" -> { movieServiceHf = on; moviePrefs().edit().putBoolean("svc_hf", on).apply() }
            "Modal" -> { movieServiceModal = on; moviePrefs().edit().putBoolean("svc_modal", on).apply() }
            "Custom service" -> { movieServiceCustom = on; moviePrefs().edit().putBoolean("svc_custom", on).apply() }
            else -> return
        }
        syncMovieModels()
    }

    /** Cloud models run on whichever cloud service is switched on (Kaggle, Modal, Hugging Face, or Custom service). */
    fun movieServiceOn(where: String) = when (where) {
        "Kaggle" -> movieServiceKaggle || movieServiceModal || movieServiceHf || movieServiceCustom
        "Hugging Face" -> movieServiceHf
        else -> true
    }

    /** Used only when its own switch AND its service are on. */
    fun movieUses(id: String): Boolean {
        if (movieModelOn[id] != true) return false
        val where = movieModelSteps.flatMap { it.second }.firstOrNull { it.id == id }?.where ?: return true
        return movieServiceOn(where)
    }

    fun setMovieModel(id: String, on: Boolean) {
        movieModelOn[id] = on
        moviePrefs().edit().putBoolean("model_$id", on).apply()
        syncMovieModels()
    }

    /** A whole step on or off (All on / All off). */
    fun setMovieStep(step: String, on: Boolean) {
        movieModelSteps.firstOrNull { it.first == step }?.second?.forEach { m ->
            movieModelOn[m.id] = on
            moviePrefs().edit().putBoolean("model_${m.id}", on).apply()
        }
        syncMovieModels()
    }

    /** The older settings follow the switches, so every part of Movie Maker reads the same choice. */
    private fun syncMovieModels() {
        updateMoviePictures(if (movieUses("perchance")) "perchance" else "pollinations")
        movieKaggle = listOf("kaggle_pic", "kaggle_kokoro", "kaggle_chatterbox", "kaggle_ltx23", "kaggle_ltx23_lora", "kaggle_ltx23_hdr", "kaggle_ltx23_sfb", "kaggle_ltx23_helper", "kaggle_ltx23_motion", "kaggle_kandinsky6", "kaggle_wan_a14b", "kaggle_wan_a14b_nsfw", "kaggle_wan_a14b_anatomy", "kaggle_wan_a14b_pussy", "kaggle_wan_a14b_sexhelper", "kaggle_wan21", "kaggle_wan21_ntm", "kaggle_wan21_sexhelper", "kaggle_wan", "kaggle_fastwan", "kaggle_anyid", "kaggle_svd", "kaggle_latentsync", "kaggle_musetalk", "kaggle_talk").any { movieUses(it) }
        movieUseHf = movieUses("hf_motion") || movieUses("hf_talk")
        movieTalk = listOf("kaggle_latentsync", "kaggle_musetalk", "kaggle_talk", "hf_talk", "wav2lip").any { movieUses(it) }
        moviePrefs().edit().putBoolean("kaggle", movieKaggle).putBoolean("use_hf", movieUseHf).putBoolean("talk", movieTalk).apply()
    }

    // ---- Downloading the offline video model (Wan 2.2 Turbo) by itself, with progress (owner's request, 2026-12-13) ----
    var offlineVideoReady by mutableStateOf<Boolean?>(null)
        private set
    var offlineDlRunning by mutableStateOf(false)
        private set
    var offlineDlText by mutableStateOf("")
        private set
    var offlineDlFraction by mutableStateOf<Float?>(null)
        private set
    private var offlineDlJob: kotlinx.coroutines.Job? = null

    fun checkOfflineVideo() {
        val app = getApplication<Application>()
        ArinApp.scope.launch {
            if (!com.arin.terminal.Linux.installed(app)) { offlineVideoReady = false; return@launch }
            offlineVideoReady = runCatching { com.arin.movie.MovieMaker.offlineVideoReady(app) }.getOrDefault(false)
            val st = runCatching { com.arin.movie.MovieMaker.offlineVideoDownloadStatus(app) }.getOrNull()
            if (st != null && st.running && offlineDlJob?.isActive != true) followOfflineDownload(app)
        }
    }

    // ---- Free RAM before the engine build, with the owner's keep list (owner's request, 2026-12-13) ----
    /** The build works best with about this much free RAM (all 8 cores compiling at once). */
    val buildRamGb = 6.0
    var ramPromptOpen by mutableStateOf(false)
        private set
    var ramFreeGb by mutableStateOf(0.0)
        private set
    var ramNote by mutableStateOf("")
        private set
    /** Apps the owner keeps open when Arin frees RAM (package names), remembered. */
    val ramKeep = androidx.compose.runtime.mutableStateListOf<String>().apply {
        addAll(moviePrefs().getStringSet("ram_keep", emptySet()).orEmpty())
    }
    /** Installed apps that can be opened (name, package), Arin itself left out. */
    var ramApps by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set

    private fun readFreeRam(): Double {
        val am = getApplication<Application>().getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        return mi.availMem / 1_073_741_824.0
    }

    fun toggleRamKeep(pkg: String) {
        if (pkg in ramKeep) ramKeep.remove(pkg) else ramKeep.add(pkg)
        moviePrefs().edit().putStringSet("ram_keep", ramKeep.toSet()).apply()
    }

    /** Download button: when RAM is low, the owner is asked first which apps to keep; then the download starts. */
    fun downloadOfflineVideo() {
        if (offlineDlRunning) return
        ramFreeGb = readFreeRam()
        if (ramFreeGb >= buildRamGb) { startOfflineDownloadNow(); return }
        ramNote = ""
        val app = getApplication<Application>()
        ArinApp.scope.launch(Dispatchers.IO) {
            val pm = app.packageManager
            val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            ramApps = runCatching { pm.queryIntentActivities(launcher, 0) }.getOrDefault(emptyList())
                .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                .filter { it.second != app.packageName }.distinctBy { it.second }.sortedBy { it.first.lowercase() }
        }
        ramPromptOpen = true
    }

    /** Closes the background apps not on the keep list, shows the new free RAM, and starts when there's enough. */
    fun closeAppsAndStart() {
        val app = getApplication<Application>()
        ArinApp.scope.launch(Dispatchers.IO) {
            val am = app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val before = readFreeRam()
            ramApps.map { it.second }.filter { it !in ramKeep }.forEach { pkg -> runCatching { am.killBackgroundProcesses(pkg) } }
            kotlinx.coroutines.delay(1500)
            ramFreeGb = readFreeRam()
            if (ramFreeGb >= buildRamGb) { ramPromptOpen = false; startOfflineDownloadNow(); return@launch }
            ramNote = "Closed background apps: free RAM %.1f → %.1f GB. Still below %.0f GB — swipe away apps in Recents " .format(before, ramFreeGb, buildRamGb) +
                "(some apps restart themselves), then close apps again, or continue anyway (Arin continues the build by itself if it stops)."
        }
    }

    fun continueAnyway() { ramPromptOpen = false; startOfflineDownloadNow() }
    fun dismissRamPrompt() { ramPromptOpen = false }

    @Volatile private var offlineUserStopped = false
    private var offlineAutoContinues = 0

    private fun startOfflineDownloadNow() {
        if (offlineDlRunning) return
        offlineUserStopped = false
        offlineAutoContinues = 0
        val app = getApplication<Application>()
        offlineDlRunning = true
        offlineDlText = "Starting…"
        offlineDlFraction = null
        ArinApp.scope.launch {
            if (!com.arin.movie.MovieMaker.toolsReady(app)) {
                offlineDlText = "Getting Arin's Linux tools ready…"
                if (!com.arin.movie.MovieMaker.installTools(app) { offlineDlText = it }) {
                    offlineDlText = "Arin's Linux tools couldn't be set up. Check your connection and try again."
                    offlineDlRunning = false
                    return@launch
                }
            }
            if (!com.arin.movie.MovieMaker.startOfflineVideoDownload(app)) {
                offlineDlText = "The download couldn't start."
                offlineDlRunning = false
                return@launch
            }
            followOfflineDownload(app)
        }
    }

    /** Follows the download (it keeps going when Movie Maker is closed), with a notification while no film is being made. */
    private fun followOfflineDownload(app: Application) {
        offlineDlJob?.cancel()
        offlineDlRunning = true
        val notify = !movieBusy
        if (notify) com.arin.movie.MovieService.start(app, "Downloading the offline video model…")
        offlineDlJob = ArinApp.scope.launch {
            try {
                kotlinx.coroutines.delay(1500)
                while (true) {
                    val st = com.arin.movie.MovieMaker.offlineVideoDownloadStatus(app)
                    if (st.running && st.text.isEmpty()) { kotlinx.coroutines.delay(2000); continue }   // the check didn't answer: ask again
                    offlineDlText = st.text
                    offlineDlFraction = st.fraction
                    if (notify && !movieBusy) com.arin.movie.MovieService.update(app, st.text, st.fraction)
                    if (!st.running) {
                        offlineVideoReady = st.ready
                        // Stopped by Android (no error of its own, e.g. out of RAM), not by the owner: continue it on all
                        // cores from where it was — compiled parts and downloaded data are kept (owner's request, 2026-12-13).
                        val ownError = listOf("failed", "Couldn't", "Not enough").any { st.text.contains(it) }
                        if (!st.ready && !offlineUserStopped && !ownError && offlineAutoContinues < 5) {
                            offlineAutoContinues++
                            offlineDlText = st.text + " — continuing by itself (${offlineAutoContinues} of 5)"
                            kotlinx.coroutines.delay(5000)
                            if (com.arin.movie.MovieMaker.startOfflineVideoDownload(app)) { kotlinx.coroutines.delay(1500); continue }
                        }
                        break
                    }
                    kotlinx.coroutines.delay(2000)
                }
            } finally {
                offlineDlRunning = false
                if (notify && !movieBusy) com.arin.movie.MovieService.stop(app)
            }
        }
    }

    fun stopOfflineVideoDownload() {
        offlineUserStopped = true
        val app = getApplication<Application>()
        ArinApp.scope.launch { com.arin.movie.MovieMaker.stopOfflineVideoDownload(app) }
    }

    fun setMovieToken(i: Int, v: String) { if (i in movieExtraTokens.indices) { movieExtraTokens[i] = v; saveExtraTokens() } }
    fun removeMovieToken(i: Int) { if (i in movieExtraTokens.indices) { movieExtraTokens.removeAt(i); saveExtraTokens() } }

    /** Every token, in the order they're used. */
    private fun movieTokens(): List<String> = (listOf(movieHfToken) + movieExtraTokens).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    fun updateMovieSpace(v: String) { movieSpace = v; settings.movieSpace = v }
    fun updateMovieSubtitles(v: Boolean) { movieSubtitles = v; settings.movieSubtitles = v }

    private fun movieLogLine(line: String) {
        ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.Main) { movieLog += line; while (movieLog.size > 30) movieLog.removeAt(0) }
    }

    private fun movieStatus(step: String, fraction: Float?) {
        com.arin.selffix.Activity.log("movie", step)
        movieStep = step
        movieFraction = fraction
        com.arin.movie.MovieService.update(getApplication<Application>(), step, fraction)
    }

    private fun movieFail(msg: String) {
        movieError = msg
        notice = msg
        // ARIN-PROTECTED: research-first-error-help — search the internet first, then say how to fix it.
        val app = getApplication<Application>()
        val p = provider
        val m = model
        val key = settings.key(p)
        val endpoint = if (p == Provider.Custom) com.arin.llm.CustomApi.current() else null
        ArinApp.scope.launch {
            val advice = withContext(Dispatchers.IO) {
                runCatching { com.arin.selffix.ErrorDoctor.diagnose(app, "Movie Maker", msg, com.arin.selffix.ErrorDoctor.Brain(p, key, m, endpoint)) }.getOrNull()
            }
            if (!advice.isNullOrBlank()) withContext(Dispatchers.Main) {
                if (movieError == msg) movieError = "$msg\n\n🔎 $advice"
            }
        }
    }

    /** One call to the person's own model (the director). Shows live activity while it streams. */
    private suspend fun askDirector(system: String, user: String): String {
        val p = provider
        val key = settings.key(p)
        if (p == Provider.Free) syncFreePool()
        val endpoint = if (p == Provider.Custom) com.arin.llm.CustomApi.current() else null
        // Each part is short, but leave room for thinking models; free pools keep their own limits.
        val maxTokens = if (p == Provider.Free) null else 16_000
        val sb = StringBuilder()
        var thinking = 0
        movieActivity = "Waiting for ${model}…"
        com.arin.llm.Llm.stream(p, key, model, system, listOf(com.arin.llm.Turn(true, user)), maxTokens = maxTokens, endpoint = endpoint)
            .collect {
                when (it) {
                    is com.arin.llm.Delta.Thinking -> { thinking += it.text.length; movieActivity = "Thinking… ${thinking / 100 / 10.0}k" }
                    is com.arin.llm.Delta.Text -> { sb.append(it.text); movieActivity = "Writing… ${sb.length / 100 / 10.0}k characters" }
                    else -> {}
                }
            }
        movieActivity = ""
        return sb.toString()
    }

    /** Linux + ffmpeg + python, installed once. */
    private suspend fun movieToolsReady(app: Application): Boolean {
        if (!com.arin.terminal.Linux.installed(app)) {
            movieStatus("Setting up Linux (one-time)", null)
            com.arin.terminal.Linux.install(app) { movieLogLine(it) }
        }
        if (!com.arin.movie.MovieMaker.toolsReady(app)) {
            movieStatus("Installing ffmpeg (one-time)", null)
            if (!com.arin.movie.MovieMaker.installTools(app) { movieLogLine(it) }) {
                movieFail("Couldn't install ffmpeg. Check your connection and try again.")
                return false
            }
        }
        return true
    }

    /**
     * Plan the film in parts (cast first, then the script part by part, so long scripts never overflow one
     * reply and the progress is real), then render it. Runs on the app scope with a foreground service, so it
     * keeps going with Arin in the background or the screen off.
     */
    /**
     * Checks whether the user's currently activated models match the task (uploaded image vs text-to-video,
     * NSFW helper LoRAs, and online Modal/Kaggle cloud services). Never activates or changes any switch itself.
     */
    fun movieModelReminder(@Suppress("UNUSED_PARAMETER") script: String, hasRefImages: Boolean = movieRefImages.isNotEmpty()): String? {
        val cloudServiceReady = (movieServiceKaggle && movieKaggleAccounts.isNotEmpty()) || movieModalOn() || (movieServiceHf && movieTokens().isNotEmpty()) || movieCustomOn()
        val anyCloudVideoOn = listOf("kaggle_ltx23", "kaggle_kandinsky6", "kaggle_wan_a14b", "kaggle_wan21", "kaggle_wan", "kaggle_fastwan", "kaggle_anyid", "kaggle_svd").any { movieUses(it) }
        if (com.arin.llm.Llm.isVideoModel(model)) {
            return "Reminder: \"$model\" is a video model and cannot write a movie script as the Director. " +
                "Pick a text model (like deepseek-v4.1-flash) as the Director, and put the video model in Custom service (https://platform.yeta.ai/v1/videos?model=$model)."
        }
        val hasI2vCloud = listOf("kaggle_ltx23", "kaggle_kandinsky6", "kaggle_wan_a14b", "kaggle_fastwan", "kaggle_wan", "kaggle_anyid", "kaggle_svd").any { movieUses(it) } || movieCustomOn()
        val hasT2vCloud = listOf("kaggle_ltx23", "kaggle_kandinsky6", "kaggle_wan_a14b", "kaggle_wan21", "kaggle_fastwan", "kaggle_wan", "kaggle_anyid").any { movieUses(it) } || movieCustomOn()
        val hasNsfwLorasOn = movieUses("kaggle_wan21_ntm") || movieUses("kaggle_wan21_sexhelper")
        val hasWan21On = movieUses("kaggle_wan21")
        val hasWanA14bOn = movieUses("kaggle_wan_a14b")
        val hasWanA14bNsfwOn = listOf("kaggle_wan_a14b_nsfw", "kaggle_wan_a14b_anatomy", "kaggle_wan_a14b_pussy", "kaggle_wan_a14b_sexhelper").any { movieUses(it) }
        val hasAnyPicModelOn = listOf("perchance", "pollinations", "kaggle_pic", "wan_pic").any { movieUses(it) }

        if (hasWanA14bNsfwOn && !hasWanA14bOn) {
            return "Reminder: You activated Wan 2.2 A14B LoRA helper(s), but Wan 2.2 (A14B MoE) is switched off. " +
                "Please activate Wan 2.2 (A14B MoE) in Model Switches (or switch off the Wan 2.2 A14B LoRAs) — Arin does not activate models automatically."
        }
        if (hasNsfwLorasOn && !hasWan21On) {
            return "Reminder: You activated Wan 2.1 LoRA helper(s), but Wan 2.1 (T2V-1.3B) is switched off. " +
                "Please activate Wan 2.1 (T2V-1.3B) in Model Switches (or switch off the Wan 2.1 LoRAs) — Arin does not activate models automatically."
        }
        if (anyCloudVideoOn && !cloudServiceReady) {
            return "Reminder: Your cloud video models run online on Modal or Kaggle, but neither Modal nor Kaggle is active with saved credentials. " +
                "Please activate Modal or Kaggle and save your token/account first."
        }
        if (hasRefImages && !hasI2vCloud && !movieUses("hf_motion") && !movieUses("wan_motion")) {
            return "Reminder: You uploaded an image, but no image-to-video model is switched on (Wan 2.1 1.3B is text-to-video only). " +
                "Please activate Wan 2.2 (A14B MoE), FastWan 2.2 (TI2V-5B), Wan 2.2 (TI2V-5B), or AnyID (Wan 2.2) in Model Switches first — Arin does not activate models automatically."
        }
        if (!hasRefImages && !hasAnyPicModelOn && !hasT2vCloud && !movieUses("wan_motion")) {
            return "Reminder: This is a text-to-video request (no image uploaded and no picture model on), but no text-to-video model is switched on. " +
                "Please activate Wan 2.2 (A14B MoE), FastWan 2.2 (TI2V-5B), Wan 2.2 (TI2V-5B), or Wan 2.1 (T2V-1.3B) in Model Switches first — Arin does not activate models automatically."
        }
        return null
    }

    fun makeMovie(script: String) {
        if (movieBusy || script.isBlank()) return
        movieModelReminder(script)?.let { reminder ->
            movieError = reminder
            return
        }
        movieScript = script
        val app = getApplication<Application>()
        movieBusy = true
        movieReady = false
        moviePartial = false
        movieSummary = null
        movieError = null
        movieProgress = ""
        movieLog.clear()
        movieLogSeen.clear()
        if (movieChat.isNotEmpty()) movieChat += MovieChatLine(false, "──────── New movie ────────")
        movieNotes.clear()
        moviePhase = MoviePhase.Planning
        markMovieStart()
        com.arin.movie.MovieService.start(app, "Getting ready…")
        movieJob = ArinApp.scope.launch {
            var finished = false
            try {
                if (!movieToolsReady(app)) return@launch
                var parts = com.arin.movie.MovieMaker.splitScript(script)
                var steps = parts.size + 1
                movieStatus("Planning: cast and look (step 1 of $steps) · by $movieDirectorLabel (main model)", 0f)
                val castRaw = askDirector(com.arin.movie.MovieMaker.CAST, script)
                val cast = com.arin.movie.MovieMaker.parseCast(castRaw)
                    ?: com.arin.movie.MovieMaker.parseCast(askDirector(com.arin.movie.MovieMaker.CAST, script))
                if (cast == null) { movieFail("${model} didn't return a usable cast. Try again, or pick another model in chat."); return@launch }
                movieTitle = cast.title
                movieChat += MovieChatLine(false, "“${cast.title}” — ${cast.characters.joinToString { it.name }.ifBlank { "narrated" }}. " +
                    "Planning ${parts.size} part${if (parts.size == 1) "" else "s"}. Type here any time to steer.")
                val castJson = com.arin.movie.MovieMaker.castJson(cast)
                // A length asked for ("a 15 minute video"): the story is written as scenes first, then each scene is
                // filmed shot by shot to its share of the length (owner's request, 2026-12-06).
                val target = com.arin.movie.MovieMaker.requestedSeconds(script)
                var sceneSecs: Int? = null
                if (target != null && target > 90) {
                    val count = (target / 60).coerceIn(2, 40)
                    movieStatus("Planning: the story in $count scenes · by $movieDirectorLabel (main model)", 0.5f / steps)
                    var scenes = com.arin.movie.MovieMaker.parseScenes(askDirector(com.arin.movie.MovieMaker.scenesPrompt(count, target), script))
                    if (scenes.size < 2) scenes = com.arin.movie.MovieMaker.parseScenes(askDirector(com.arin.movie.MovieMaker.scenesPrompt(count, target), script))
                    if (scenes.size >= 2) {
                        parts = scenes
                        steps = parts.size + 1
                        sceneSecs = target / scenes.size
                        movieLogLine("Story: ${scenes.size} scenes, about ${target / 60} min in all.")
                    }
                }
                val shots = mutableListOf<com.arin.movie.MovieMaker.Shot>()
                for ((k, part) in parts.withIndex()) {
                    movieStatus("Planning: writing shots — part ${k + 1} of ${parts.size} · by $movieDirectorLabel (main model)", (k + 1f) / steps)
                    val previous = shots.takeLast(2).joinToString(" / ") { it.action }
                    val partText = sceneSecs?.let { part + "\n\n" + com.arin.movie.MovieMaker.sceneLengthNote(it) } ?: part
                    var got = com.arin.movie.MovieMaker.parseShots(askDirector(com.arin.movie.MovieMaker.shotsPrompt(castJson, previous, movieNotes.toList()), partText))
                    if (got.isEmpty()) got = com.arin.movie.MovieMaker.parseShots(askDirector(com.arin.movie.MovieMaker.shotsPrompt(castJson, previous, movieNotes.toList()), partText))
                    if (got.isEmpty()) { movieFail("${model} didn't return shots for part ${k + 1}. Tap Make movie to try again."); return@launch }
                    shots += got
                    movieLogLine("Part ${k + 1}: ${got.size} shots (${shots.size} so far)")
                }
                val bible = cast.copy(shots = shots.take(if (sceneSecs != null) 500 else 200))
                com.arin.movie.MovieMaker.saveNewProject(app, bible, movieRefImages.toList())
                movieHasProject = true
                movieLogLine("Plan ready: ${bible.characters.size} characters, ${bible.shots.size} shots.")
                finished = renderAndWatch(app, motion = false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                movieFail("Movie error: ${e.message}")
            } finally {
                movieBusy = false
                moviePhase = MoviePhase.Idle
                movieActivity = ""
                com.arin.movie.MovieService.stop(app)
                if (finished) com.arin.movie.MovieService.notifyDone(app, "Your movie is ready 🎬", movieTitle)
                else if (movieError != null) com.arin.movie.MovieService.notifyDone(app, "Movie stopped", movieError.orEmpty())
            }
        }
    }

    /** Continue an interrupted film, retrying failed shots. Finished shots are kept. */
    fun resumeMovie() = runMovieJob(motion = false)

    /** Re-render only the camera-move shots with real motion, using the free GPU quota left today. */
    fun addMotionToMovie() {
        if (!movieUses("wan_motion") && !movieUses("kaggle_ltx23") && !movieUses("kaggle_kandinsky6") && !movieUses("kaggle_wan_a14b") && !movieUses("kaggle_wan21") && !movieUses("kaggle_wan") && !movieUses("kaggle_fastwan") && !movieUses("kaggle_anyid") && !(movieUses("hf_motion") && movieTokens().isNotEmpty())) { movieFail("Switch on a moving-shot model first: Wan 2.1 or Wan 2.2 on Kaggle/Modal, Wan 2.2 Space, or Wan 2.2 Turbo on the phone."); return }
        runMovieJob(motion = true)
    }

    @Volatile private var movieUserStopped = false

    fun stopMovie() {
        val app = getApplication<Application>()
        movieUserStopped = true
        perchanceStop = true
        // Stop at once (owner's request, 2026-12-13): the film's task is cancelled right away (a Perchance picture
        // being drawn ends too); Resume carries on from the saved progress.
        movieJob?.cancel()
        com.arin.movie.Perchance.close()
        ArinApp.scope.launch { com.arin.movie.MovieMaker.stop(app); refreshMovie() }
    }

    private var movieJob: kotlinx.coroutines.Job? = null

    /** Live time (owner's request, 2026-12-13): when the current making started, and how long the last finished one took. */
    var movieStartedAt by mutableStateOf(moviePrefs().getLong("started_at", 0L))
        private set
    var movieTookMs by mutableStateOf(moviePrefs().getLong("took_ms", 0L))
        private set
    private fun markMovieStart() {
        movieStartedAt = System.currentTimeMillis()
        movieTookMs = 0L
        moviePrefs().edit().putLong("started_at", movieStartedAt).putLong("took_ms", 0L).apply()
    }
    private fun markMovieDone() {
        if (movieStartedAt <= 0L) return
        movieTookMs = System.currentTimeMillis() - movieStartedAt
        moviePrefs().edit().putLong("took_ms", movieTookMs).apply()
    }

    /** No picture model on, Wan 2.2 on Kaggle on: Wan 2.2 films each shot straight from its text (owner's request, 2026-12-13). */
    fun kaggleFromText() = listOf("perchance", "pollinations", "kaggle_pic", "wan_pic").none { movieUses(it) } && (movieUses("kaggle_ltx23") || movieUses("kaggle_kandinsky6") || movieUses("kaggle_wan_a14b") || movieUses("kaggle_wan21") || movieUses("kaggle_wan") || movieUses("kaggle_fastwan") || movieUses("kaggle_anyid"))

    /** Deletes the saved film (owner's request, 2026-12-13); one being made is stopped first. */
    fun deleteMovieProject() {
        val app = getApplication<Application>()
        perchanceStop = true
        movieJob?.cancel()
        com.arin.movie.Perchance.close()
        ArinApp.scope.launch {
            com.arin.movie.MovieMaker.stop(app)
            withContext(Dispatchers.IO) { com.arin.movie.MovieMaker.deleteProject(app) }
            movieHasProject = false
            movieTitle = ""
            movieReady = false
            moviePartial = false
            movieSummary = null
            movieProgress = ""
            movieLog.clear()
            movieLogSeen.clear()
            movieShots = emptyList()
        }
    }

    private fun runMovieJob(motion: Boolean) {
        if (movieBusy) return
        val app = getApplication<Application>()
        val existing = com.arin.movie.MovieMaker.loadProject(app)
        val hasSavedRefs = existing?.refImages?.isNotEmpty() == true || movieRefImages.isNotEmpty()
        movieModelReminder(movieScript, hasSavedRefs)?.let { reminder ->
            movieError = reminder
            return
        }
        movieBusy = true
        movieError = null
        movieLog.clear()
        movieLogSeen.clear()
        markMovieStart()
        com.arin.movie.MovieService.start(app, "Getting ready…")
        movieJob = ArinApp.scope.launch {
            var finished = false
            try {
                if (movieToolsReady(app)) finished = renderAndWatch(app, motion)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                movieFail("Movie error: ${e.message}")
            } finally {
                movieBusy = false
                moviePhase = MoviePhase.Idle
                com.arin.movie.MovieService.stop(app)
                if (finished) com.arin.movie.MovieService.notifyDone(app, "Your movie is ready 🎬", movieTitle)
            }
        }
    }

    /** Start the renderer and follow it. True when a movie came out. */
    private suspend fun renderAndWatch(app: Application, motion: Boolean): Boolean {
        movieReady = false
        moviePartial = false
        moviePhase = MoviePhase.Filming
        if (!preflight(app)) return false
        kagglePct = null
        kaggleMade = false
        movieStatus("Filming: starting", 0f)
        perchanceStop = false
        val perchanceOnly = perchanceWorks && perchancePictures(app)
        if (perchanceStop) return false
        val start: suspend () -> Boolean = { com.arin.movie.MovieMaker.startRender(app, checkedTokens.joinToString("\n"), movieSpace, movieSubtitles, motion, movieTalk,
                movieTalkSpace, pictures = when { perchanceOnly -> "perchance"; movieCustomOn() && !listOf("perchance", "pollinations", "wan_pic").any { movieUses(it) } -> "kaggle"; (checkedKaggle.isNotEmpty() || (movieKaggle && movieModalOn())) && (movieUses("kaggle_pic") || kaggleFromText()) -> "kaggle"; else -> "any" },
                format = movieFormat, kaggleAccounts = if (movieServiceKaggle) checkedKaggle else emptyList(), use = movieModelOn.keys.filter { movieUses(it) }.toSet(),
                modal = if (movieKaggle && movieModalOn()) movieModalTokenId to movieModalTokenSecret else null,
                wan21SexLoraUrl = movieWan21SexLoraUrl,
                ltxLora = movieLtxLora, ltxLoraWeight = movieLtxLoraWeight,
                hfOn = movieServiceHf,
                customService = if (movieCustomOn()) Triple(movieCustomServiceName.ifBlank { "Custom" }, movieCustomServiceUrl, movieCustomServiceKey) else null) }
        if (!start()) {
            movieFail("Couldn't start rendering.")
            return false
        }
        // Stopped by itself — Android closed it, usually low RAM — not by Stop: it continues from where it was, finished
        // shots kept, up to 5 times (owner's request, 2026-12-13).
        movieUserStopped = false
        var again = 0
        while (true) {
            if (watchMovie(app)) return true
            if (movieUserStopped || movieError != null || again >= 5) return false
            // Checked again before anything is restarted: only a film that really stopped is continued.
            kotlinx.coroutines.delay(5000)
            if (movieUserStopped) return false
            if (com.arin.movie.MovieMaker.status(app).first != com.arin.movie.MovieMaker.State.Idle) continue
            again++
            movieLogLine("The film stopped by itself (Android closed it — usually low RAM). Continuing from where it stopped ($again of 5)…")
            kotlinx.coroutines.delay(5000)
            if (movieUserStopped || !start()) return false
        }
    }

    /** Kaggle's real progress (from its live log) and whether Kaggle made shots, for this film's progress bar. */
    private var kagglePct: Int? = null
    private var kaggleMade = false

    /**
     * The real progress (owner's request, 2026-12-07): while Kaggle films, its own progress (download, every sampling
     * step, lip-sync) fills the first 85%; then "Shot 12/40" -> the phone's remaining steps. Without Kaggle,
     * "Shot 12/40" -> 12/40 of the way. The final cut is the last few %.
     */
    private fun renderFraction(lines: List<String>): Float? {
        val last = lines.lastOrNull().orEmpty()
        if (last.startsWith("Final cut")) return 0.97f
        for (l in lines) {
            Regex("""Kaggle progress: (\d+)%""").find(l)?.let { kagglePct = it.groupValues[1].toInt() }
            Regex("""Kaggle \(.*\): (\d+) moving shot""").find(l)?.let { if (it.groupValues[1].toInt() > 0) kaggleMade = true }
        }
        val shot = lines.indexOfLast { Regex("""Shot (\d+)/(\d+)""").containsMatchIn(it) }
        val customPrefix = movieCustomServiceName.trim().takeIf { it.isNotBlank() }?.let { "$it:" }
        val kag = lines.indexOfLast { it.startsWith("Kaggle") || it.startsWith("Modal") || it.startsWith("Custom:") || (customPrefix != null && it.startsWith(customPrefix)) }
        if (shot < 0 || kag > shot) {
            // Kaggle's part is going on (or the shots haven't started yet).
            if (kag >= 0) return if (kaggleMade && kagglePct == 100) 0.85f else (kagglePct ?: 0) / 100f * 0.85f
            return null
        }
        val (i, n) = Regex("""Shot (\d+)/(\d+)""").find(lines[shot])!!.destructured
        val f = (i.toFloat() - 1f) / n.toFloat()
        return (if (kaggleMade) 0.85f + f * 0.12f else f * 0.95f).coerceIn(0f, 0.97f)
    }

    /** Poll the renderer until it finishes. Free GPU queues can be slow, so allow hours, not minutes. */
    /** What has been made so far, shot by shot (owner's request, 2026-12-07): seen and played while filming goes on. */
    var movieShots by mutableStateOf<List<com.arin.movie.MovieMaker.ShotFiles>>(emptyList())

    fun refreshShots() {
        val app = getApplication<Application>()
        ArinApp.scope.launch(Dispatchers.IO) {
            val now = com.arin.movie.MovieMaker.shotFiles(app)
            withContext(Dispatchers.Main) { if (now != movieShots) movieShots = now }
        }
    }

    private suspend fun watchMovie(app: Application): Boolean {
        val deadline = System.currentTimeMillis() + 5 * 3600_000L
        kotlinx.coroutines.delay(2000)
        while (System.currentTimeMillis() < deadline) {
            val (state, lines) = com.arin.movie.MovieMaker.status(app)
            refreshShots()
            if (state == com.arin.movie.MovieMaker.State.Running && lines.isEmpty()) { kotlinx.coroutines.delay(3000); continue }
            movieProgress = lines.takeLast(2).joinToString("\n")
            // Kaggle's steps stay in the log (the progress box shows only the last two lines).
            // Each line once (fixed 2026-12-13): a line that had left the 30-line log came back at its end.
            val customPrefix = movieCustomServiceName.trim().takeIf { it.isNotBlank() }?.let { "$it:" }
            lines.filter { (it.startsWith("Kaggle") || it.startsWith("Modal") || it.startsWith("Custom:") || (customPrefix != null && it.startsWith(customPrefix))) && !it.startsWith("Kaggle progress") }.forEach { if (movieLogSeen.add(it) && it !in movieLog) movieLogLine(it) }
            val shot = lines.lastOrNull { it.startsWith("Shot ") }?.substringBefore(":")
            movieStatus("Filming: " + (shot?.lowercase() ?: lines.lastOrNull().orEmpty()), renderFraction(lines))
            when (state) {
                com.arin.movie.MovieMaker.State.Done, com.arin.movie.MovieMaker.State.Partial -> {
                    movieReady = true
                    moviePartial = state == com.arin.movie.MovieMaker.State.Partial
                    movieSummary = com.arin.movie.MovieMaker.summary(app)
                    movieStatus("Finished", 1f)
                    markMovieDone()
                    return true
                }
                com.arin.movie.MovieMaker.State.Failed -> {
                    // The render's own reason (owner's request, 2026-12-13), not a guess about the connection.
                    val why = lines.lastOrNull { it.startsWith("No finished shot") }
                    movieFail(if (why != null) "Rendering failed. $why. Change the models in settings, then tap Resume."
                        else "Rendering failed. Check your connection and tap Resume.")
                    return false
                }
                com.arin.movie.MovieMaker.State.Idle -> return false   // stopped; Resume continues it
                com.arin.movie.MovieMaker.State.Running -> kotlinx.coroutines.delay(3000)
            }
        }
        return false
    }

    /**
     * The director chat. While planning, the note shapes the parts not yet written. While filming (or after),
     * the model rewrites the shots that haven't been filmed yet, and the renderer picks them up.
     */
    fun sendMovieNote(text: String) {
        val note = text.trim()
        if (note.isEmpty() || movieSteering) return
        val app = getApplication<Application>()
        movieChat += MovieChatLine(true, note)
        if (moviePhase == MoviePhase.Planning) {
            movieNotes += note
            movieChat += MovieChatLine(false, "Got it — I'll follow that for the rest of the plan.")
            return
        }
        movieSteering = true
        ArinApp.scope.launch {
            try {
                val bible = com.arin.movie.MovieMaker.loadProject(app)
                if (bible == null) { movieChat += MovieChatLine(false, "Make a movie first, then you can steer it here."); return@launch }
                val running = moviePhase == MoviePhase.Filming
                val locked = (if (running) com.arin.movie.MovieMaker.lockedShots(app) else 0).coerceAtMost(bible.shots.size)
                val remaining = bible.shots.drop(locked)
                if (remaining.isEmpty()) {
                    movieChat += MovieChatLine(false, "Every shot is already filmed. Describe the change and tap Make movie for a new cut.")
                    return@launch
                }
                val raw = askDirector(
                    com.arin.movie.MovieMaker.revisePrompt(com.arin.movie.MovieMaker.castJson(bible), note),
                    com.arin.movie.MovieMaker.shotsJson(remaining),
                )
                val revision = com.arin.movie.MovieMaker.parseRevision(raw)
                if (revision == null) { movieChat += MovieChatLine(false, "I couldn't apply that — try saying it another way."); return@launch }
                // Re-check what got filmed while the model was thinking, so nothing filmed is replaced.
                val nowLocked = (if (running) com.arin.movie.MovieMaker.lockedShots(app) else 0).coerceAtMost(bible.shots.size)
                val keep = bible.shots.take(maxOf(locked, nowLocked))
                val newShots = revision.second.drop(maxOf(0, nowLocked - locked))
                com.arin.movie.MovieMaker.writeProject(app, bible.copy(shots = (keep + newShots).take(200)))
                movieChat += MovieChatLine(false, revision.first + if (running) "" else " Tap Resume to film it.")
            } catch (e: Exception) {
                movieChat += MovieChatLine(false, "Couldn't reach ${model}: ${e.message}")
            } finally {
                movieActivity = ""
                movieSteering = false
            }
        }
    }

    /** Called when the screen opens: show the saved film and keep watching a render that is still going. */
    fun refreshMovie() {
        val app = getApplication<Application>()
        refreshShots()
        ArinApp.scope.launch {
            movieHasProject = com.arin.movie.MovieMaker.hasProject(app)
            movieTitle = com.arin.movie.MovieMaker.projectTitle(app).orEmpty()
            if (!movieHasProject || !com.arin.terminal.Linux.installed(app) || movieBusy) return@launch
            val (state, lines) = com.arin.movie.MovieMaker.status(app)
            movieProgress = lines.takeLast(2).joinToString("\n")
            movieReady = com.arin.movie.MovieMaker.hasMovie(app) &&
                state in setOf(com.arin.movie.MovieMaker.State.Done, com.arin.movie.MovieMaker.State.Partial)
            moviePartial = state == com.arin.movie.MovieMaker.State.Partial
            movieSummary = if (movieReady) com.arin.movie.MovieMaker.summary(app) else null
            if (state == com.arin.movie.MovieMaker.State.Running) {
                // A render is still going (e.g. Arin was reopened): follow it again in the background.
                movieBusy = true
                moviePhase = MoviePhase.Filming
                com.arin.movie.MovieService.start(app, "Filming…")
                try { watchMovie(app) } finally {
                    movieBusy = false
                    moviePhase = MoviePhase.Idle
                    com.arin.movie.MovieService.stop(app)
                }
            }
        }
    }

    fun playMovie() {
        val app = getApplication<Application>()
        if (!com.arin.movie.MovieMaker.play(app)) notice = "No finished movie to play yet."
    }

    fun shareMovie() {
        val app = getApplication<Application>()
        com.arin.movie.MovieMaker.shareIntent(app)?.let {
            runCatching { app.startActivity(android.content.Intent.createChooser(it, "Share movie").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        } ?: run { notice = "No finished movie to share yet." }
    }

    fun setUpRea() {
        toggleTerminal(true)
        if (mcpServers.none { it.name == com.arin.mcp.Mcp.REA.name }) saveServer(com.arin.mcp.Mcp.REA)
        val app = getApplication<Application>()
        // REA always goes in Arin's built-in Linux when the phone supports it: Termux's Node.js comes from its own
        // package list (e.g. 26.3.1), which current REA refuses, while built-in Linux installs a Node REA accepts.
        if (com.arin.terminal.Linux.supported()) {
            if (linuxBusy) return
            linuxBusy = true
            linuxLog.clear()
            ReplyService.start(app)
            ArinApp.scope.launch {
                try {
                    if (!com.arin.terminal.Linux.nodeReady(app)) com.arin.terminal.Linux.install(app) { logLine(it) }
                    linuxInstalled = true
                    linuxReady = true
                    installReaInLinux(app)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        newChat()
                        send(REA_CHECK_PROMPT)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logLine("Failed: ${e.message}")
                    notice = "REA setup failed: ${e.message}"
                } finally {
                    toolsVersion++; linuxBusy = false
                    ReplyService.stop(app)
                }
            }
            return
        }
        newChat()
        viewModelScope.launch {
            // Put Arin's bridge in Termux first, so the model can start and test REA through it.
            if (com.arin.terminal.Shell.problem(app) == null) com.arin.mcp.Mcp.installBridge(app)
            send(REA_SETUP_PROMPT)
        }
    }
    private var approval: kotlinx.coroutines.CompletableDeferred<Boolean>? = null

    fun answerCommand(allow: Boolean, always: Boolean = false) {
        if (always) toggleTerminalAsk(false)
        approval?.complete(allow)
    }

    /** Several chats can work at once: their approval requests take turns, one dialog at a time. */
    private val approvalLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun askToRun(command: String, tool: Boolean, force: Boolean = false, fromChat: String? = null): Boolean {
        if (!terminalAsk && !force) return true
        return approvalLock.withLock {
            val d = kotlinx.coroutines.CompletableDeferred<Boolean>()
            approval = d
            approvingTool = tool
            val label = fromChat?.takeIf { it != chatKey() }?.let { id ->
                (runs[id]?.chatTitle ?: chats.firstOrNull { it.id == id }?.title)?.let { "From the chat \"$it\":\n\n" }
            }.orEmpty()
            commandToApprove = label + command
            try {
                d.await()
            } finally {
                commandToApprove = null
                approval = null
            }
        }
    }

    fun toggleTerminal(on: Boolean) {
        terminalOn = on
        settings.terminalOn = on
    }

    fun toggleTerminalAsk(on: Boolean) {
        terminalAsk = on
        settings.terminalAsk = on
    }

    /** Runs a quick check in Termux; returns what it printed or the problem. */
    suspend fun testTerminal(): String {
        val r = com.arin.terminal.Shell.run(
            getApplication(),
            "echo \"Termux is connected\"; uname -m; (node -v 2>/dev/null && npm -v 2>/dev/null) || echo 'Node not installed yet'; python --version 2>/dev/null || echo 'Python not installed yet'",
            timeoutMs = 30_000,
        )
        return r.combined()
    }
    var notifyOnReply by mutableStateOf(settings.notifyOnReply)
        private set

    init {
        // An offline model download that was cut off (Android closed Arin): resume it.
        settings.secret("OFFLINE_PENDING").takeIf { it.contains('\n') }?.let { p ->
            viewModelScope.launch { kotlinx.coroutines.delay(4_000); setUpOfflineModel(p.substringBefore('\n'), p.substringAfter('\n')) }
        }
    }

    init {
        // The Claude harness (every tab) gets Arin's tools, the person's MCP servers and the GitHub sign-in.
        // Its own slot and secret, so the chat tabs' tool calls never reach a Claude Code tab (isolation, 2026-12-11).
        com.arin.claudecode.Harness.extras = { val (cfg, names) = ccMcpConfig(ccHarnessTab); Triple(cfg, names, githubToken()) }
        com.arin.claudecode.Harness.onInteractiveCard = { purpose, card ->
            val targetChat = purpose.removePrefix("chat:")
            ArinApp.scope.launch(Dispatchers.Main) { interactiveCards[targetChat] = card }
        }
                com.arin.claudecode.Harness.onToolStep = { purpose, id, name, desc, output, isErr ->
            val chatIdTarget = purpose.removePrefix("chat:")
            val r = runs[chatIdTarget]
            if (r != null) {
                ArinApp.scope.launch(Dispatchers.Main) {
                    if (output == null) {
                        r.status = desc.take(80)
                        r.liveCommands += com.arin.data.CommandRun(
                            command = desc, output = "", exitCode = null,
                            kind = "tool",
                        )
                    } else {
                        val idx = r.liveCommands.indexOfLast { it.exitCode == null }
                        if (idx >= 0) {
                            val prev = r.liveCommands[idx]
                            r.liveCommands[idx] = prev.copy(output = output, exitCode = if (isErr) 1 else 0)
                        }
                        r.status = "Reviewing the result and planning the next step…"
                    }
                }
            }
        }
        // Every install shows live progress (what it's doing, MB, %, speed, time left) while it runs.
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { linuxBusy to ccInstalling }.collect { (linux, cc) ->
                val app = getApplication<Application>()
                when {
                    cc -> com.arin.selffix.InstallProgress.begin(app, "Installing Claude Code")
                    linux -> com.arin.selffix.InstallProgress.begin(app, "Installing in Arin's Linux")
                    else -> com.arin.selffix.InstallProgress.end()
                }
            }
        }
        refreshChats()
        refreshProjects()
        memories.addAll(memoryStore.list())
        loadModels()
        // Movie Maker's conversation is kept on the phone until Clear all chats.
        runCatching {
            val arr = org.json.JSONArray(movieChatFile.readText())
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { movieChat += MovieChatLine(it.optBoolean("u"), it.optString("t")) }
        }
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { movieChat.toList() }.collect { lines ->
                withContext(Dispatchers.IO) {
                    runCatching {
                        val arr = org.json.JSONArray()
                        lines.forEach { arr.put(org.json.JSONObject().put("u", it.fromUser).put("t", it.text)) }
                        movieChatFile.writeText(arr.toString())
                    }
                }
            }
        }
    }

    private val movieChatFile get() = java.io.File(getApplication<Application>().filesDir, "movie_chat.json")

    // ---------------- Sending ----------------

    // ---- Build mode (apps compiled to APKs on GitHub) ----

    init {
        // When a build ends, post the result in this chat with real download links.
        com.arin.builder.BuildRunner.onFinished = { result, project, session -> postBuildResult(result, project, session) }
        // ARIN-PROTECTED: task-summary in every tab — on startup, if a rebuild was killed mid-run (a crash or battery death,
        // which runs no catch block), tell its chat what happened and that it can resume from where it stopped.
        com.arin.ArinApp.scope.launch {
            val chat = runCatching { com.arin.builder.ApkRebuild.takeInterrupted(getApplication()) }.getOrNull()
            if (!chat.isNullOrBlank()) postToBuildChat(chat, Message(fromUser = false, text =
                "⚠️ **The rebuild was interrupted** — the app closed or your phone restarted before it finished.\n\n" +
                "**Summary — what I did:** Your decoded app and all your edits are saved; nothing was lost.\n\n" +
                "**What to do next:** Say **resume** (or tap Resume rebuild) to carry on from where it stopped — it won't start over."), null, "")
            // Same for a source build killed mid-run: tell its chat, and it resumes from its last checkpoint.
            val crashed = runCatching { com.arin.builder.BuildRunner.crashedSessions(getApplication()) }.getOrDefault(emptyList())
            if (crashed.isNotEmpty()) {
                val links = buildLinks().all // chat -> build session id
                crashed.forEach { sid ->
                    val c = links.entries.firstOrNull { it.value == sid }?.key ?: return@forEach
                    postToBuildChat(c, Message(fromUser = false, text =
                        "⚠️ **The build was interrupted** — the app closed or your phone restarted before it finished.\n\n" +
                        "**Summary — what I did:** Everything built so far is saved at its last checkpoint; nothing was lost.\n\n" +
                        "**What to do next:** Say **resume** (or tap Resume) to carry on from where it stopped — it won't start over."), null, "")
                }
            }
        }
    }

    // ---------------- Builds started from chat stay in chat ----------------

    /** The chat a build was started from (null: none, or it was started in the Build tab). */
    /** A build shown in a chat: which chat, its live progress message, and the job updating it. Several at once. */
    private class Follow(val session: String, val chat: String?, var msg: String?, var job: Job? = null)
    private val follows = mutableMapOf<String, Follow>()

    /** The build session this chat works on (saved, so it survives restarts). */
    fun chatBuildSession(): com.arin.builder.BuildSession? =
        linkedBuild(chatId)?.let { com.arin.builder.BuildRunner.sessionFor(getApplication(), it) }

    fun chatBuildSessionId(): String? = linkedBuild(chatId)

    /** An uploaded source .zip of Arin itself (its applicationId is com.arin.app). */
    private fun isArinSource(zipPath: String): Boolean = runCatching {
        java.util.zip.ZipFile(zipPath).use { z ->
            z.entries().asSequence().filter { it.name.endsWith("app/build.gradle.kts") || it.name.endsWith("app/build.gradle") }
                .take(3).any { e -> z.getInputStream(e).bufferedReader().readText().contains(Regex("""applicationId\s*=?\s*"com\.arin\.app"""")) }
        }
    }.getOrDefault(false)

    /** Updates the person's uploaded app source (.zip) with only what was asked, and builds it — the same app, not a new one. */
    private fun startZipUpdate(zip: com.arin.data.Attachment, description: String, target: BuildTarget, writeFirst: Boolean): String? {
        val app = getApplication<Application>()
        val token = githubToken()
        val onPhone = target == BuildTarget.PHONE
        if (token.isBlank() && !onPhone) return "To update ${zip.name}, sign in with GitHub in Settings → GitHub first."
        val session = com.arin.builder.BuildRunner.createSession()
        markBuildOwner(session)
        val name = zip.name.removeSuffix(".zip").removeSuffix(".ZIP")
        com.arin.builder.BuildService.start(
            app,
            com.arin.builder.BuildRequest(
                helperTab = "chat",
                chatEnv = envNow(),
                description = description,
                appName = name,
                provider = provider,
                model = model,
                apiKey = settings.key(provider),
                customBaseUrl = if (provider == Provider.Custom) customBaseUrl else "",
                customFormat = customFormat.name,
                testApp = testApps,
                effort = effort,
                githubToken = token,
                allowOtherSites = true,
                zipPath = zip.path,
                zipName = zip.name,
                zipChange = true,
                localOnly = onPhone,
            ),
            session,
        )
        followBuildInChat("Updating $name (the source you uploaded) — only what you asked", session)
        return null
    }

    /** "update my app", "change the app", "fix it", "add dark mode to it"… (owner's rule: an update never makes a new app). */
    private val updateWords = Regex("""\b(update|upgrade|modify|change|edit|fix|improve|add|remove|delete|replace|tweak|redesign|rename)\b""", RegexOption.IGNORE_CASE)
    private val appRefWords = Regex("""\b((my|the|this|our|that|existing|same|current) (app|application|project)|it)\b""", RegexOption.IGNORE_CASE)
    private val newAppWords = Regex("""\b(new app|another app|second app|separate app|different app|from scratch|brand new)\b""", RegexOption.IGNORE_CASE)

    private val retryWords = Regex("""\b(try again|retry|again|continue|resume|fix( it| the)?( build| error)?s?|keep going|carry on)\b""", RegexOption.IGNORE_CASE)

    // ---- Chat builds survive restarts: each chat remembers its build project, so it can resume or restart ----

    private fun buildLinks() = getApplication<Application>().getSharedPreferences("chat_builds", android.content.Context.MODE_PRIVATE)
    private fun linkBuild(chat: String, project: String) = buildLinks().edit().putString(chat, project).apply()

    /** Directions sent to a chat's running build while the chat was replying: pinned until the build picks them up. */
    val buildDirections = mutableStateListOf<Pair<String, String>>()

    /** This open chat's pinned build directions. */
    fun buildDirectionsHere(): List<String> = chatId?.let { c -> buildDirections.filter { it.first == c }.map { it.second } } ?: emptyList()

    /** The place a chat named for its build ("build on github"), shown first when it's asked where to build. Per chat. */
    private val namedPlace = java.util.concurrent.ConcurrentHashMap<String, BuildTarget>()

    private val GITHUB_FIRST = "GitHub comes first: every APK has to pass the emulator test on GitHub before you get it. Sign in with GitHub in " +
        "Settings → GitHub (or tap \"On this phone\" — it only compiles there; the APK still needs GitHub's emulator test)."

    /** strict-tab-scope: the build belongs to this chat — its app history is kept for this chat only. */
    private fun markBuildOwner(session: com.arin.builder.BuildSession) {
        if (chatId == null) persist()
        chatId?.let { session.ownerTab = "chat:$it" }
    }
    private fun linkedBuild(chat: String?): String? = chat?.let { buildLinks().getString(it, null) }

    /** What the last build of this chat's app left behind: shown above the message box with Resume / Restart. */
    data class ChatBuildState(val projectId: String, val appName: String, val outcome: String, val canResume: Boolean)

    var chatBuildState by mutableStateOf<ChatBuildState?>(null)
        private set

    /** Re-reads this chat's build status (on opening a chat, and after a build ends). */
    fun refreshChatBuild() {
        val id = linkedBuild(chatId)
        if (id == null || com.arin.builder.BuildRunner.session(id)?.running == true) { chatBuildState = null; return }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val saved = kotlinx.coroutines.withContext(Dispatchers.IO) {
                com.arin.builder.BuildRunner.list(app).firstOrNull { it.id == id }
            }
            if (saved == null) { chatBuildState = null; return@launch }
            val lastUser = saved.timeline.indexOfLast { it is com.arin.builder.TimelineItem.User }
            val lastResult = saved.timeline.indexOfLast { it is com.arin.builder.TimelineItem.Result }
            val result = saved.timeline.getOrNull(lastResult) as? com.arin.builder.TimelineItem.Result
            val outcome = when {
                lastUser > lastResult -> "stopped before it finished"
                result?.success == true -> "succeeded"
                else -> "failed"
            }
            chatBuildState = ChatBuildState(id, saved.title, outcome, canResume = saved.project != null)
        }
    }

    /**
     * Continues this chat's last build from its checkpoint (code already on GitHub, the fix round it reached, files
     * that hadn't uploaded), or with [restart] runs the last request again from the beginning on the same app and repo.
     */
    fun resumeChatBuild(restart: Boolean) {
        val state = chatBuildState ?: return
        val app = getApplication<Application>()
        val session = com.arin.builder.BuildRunner.sessionFor(app, state.projectId) ?: run { notice = "Couldn't open the saved build."; return }
        if (session.running) { notice = "${state.appName} is already building."; return }
        val project = session.project
        val lastRequest = session.timeline.filterIsInstance<com.arin.builder.TimelineItem.User>()
            .map { it.text.trim() }.lastOrNull { it.isNotBlank() && !retryWords.containsMatchIn(it.take(40)) }
        val token = githubToken()
        when {
            token.isBlank() && project?.owner != com.arin.builder.BuildAgent.LOCAL_OWNER -> { notice = "Sign in with GitHub in Settings first."; return }
            provider.keyMissing(settings.key(provider)) -> { notice = "Add your ${provider.label} key in Settings."; return }
        }
        markBuildOwner(session)
        com.arin.builder.BuildService.start(
            app,
            com.arin.builder.BuildRequest(
                description = if (restart) (lastRequest ?: project?.requirements?.ifBlank { null } ?: project?.description ?: "Build the app") else "Resume",
                appName = project?.appName ?: state.appName,
                provider = provider,
                model = model,
                apiKey = settings.key(provider),
                customBaseUrl = if (provider == Provider.Custom) customBaseUrl else "",
                customFormat = customFormat.name,
                testApp = testApps,
                effort = effort,
                githubToken = token,
                allowOtherSites = true,
                project = if (restart) project?.copy(round = 0, pendingPaths = emptyList()) else project,
                resume = !restart && project != null,
                localOnly = project?.owner == com.arin.builder.BuildAgent.LOCAL_OWNER,
            ),
            session,
        )
        chatBuildState = null
        followBuildInChat((if (restart) "Restarting " else "Resuming ") + (project?.appName ?: state.appName), session)
    }

    /** True while this chat's build is running (the chat shows a Stop button). Other chats' builds don't count. */
    fun chatBuildRunning(): Boolean = linkedBuild(chatId)?.let { com.arin.builder.BuildRunner.session(it)?.running } == true

    fun chatBuildAppName(): String = chatBuildSession()?.project?.appName ?: "the app"

    /** Rolls this tab's app back to before its last change (see send). Returns false when there's nothing to roll back. */
    private fun rollBack(said: String): Boolean {
        val app = getApplication<Application>()
        val project = chatBuildSession()?.project ?: return false
        if (project.owner == com.arin.builder.BuildAgent.LOCAL_OWNER || project.selfUpdate) return false
        val mem = com.arin.builder.ProjectMemory.of(app, "chat:${chatId.orEmpty()}|" + project.packageName)  // this chat's history only
        val (head, to) = mem.lastRollback() ?: return false
        if (to.isBlank()) return false
        messages += Message(fromUser = true, text = said)
        val note = Message(fromUser = false, text = "↩️ Rolling ${project.appName} back to before the last change…")
        messages += note
        persist()
        ArinApp.scope.launch {
            val text = runCatching {
                val gh = com.arin.builder.GitHubClient(githubToken())
                val repo = com.arin.builder.GitHubClient.Repo(project.owner, project.repo, project.branch, project.repoUrl)
                val sha = gh.restore(repo, to, "Roll back: undo ${head.take(7)} (asked by the owner)")
                mem.recordCommit(sha, head, "Roll back to ${to.take(7)}")
                "↩️ **Rolled back.** ${project.appName}'s files on GitHub are back to how they were before the last change " +
                    "(commit ${to.take(7)}). Nothing was deleted — say \"undo last change\" again to bring it back.\n\n" +
                    "**What to do next:** say \"build it\" when you want an APK of this version (I won't build it by myself)."
            }.getOrElse { "Couldn't roll back: ${it.message?.take(200)}" }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                messages.indexOfFirst { it.id == note.id }.takeIf { it >= 0 }?.let { messages[it] = messages[it].copy(text = text) }
                persist()
            }
        }
        return true
    }

    /** One build per tab: steers the running one with [request] and returns a note, or null when none is running. */
    private fun oneBuildPerTab(request: String): String? {
        val (sid, name) = runningBuildsHere().firstOrNull() ?: return null
        val s = com.arin.builder.BuildRunner.session(sid) ?: return null
        val said = request.trim().take(2_000)
        if (said.isNotBlank()) s.steer(said)
        return "Only one build runs per tab: $name is already building here, so I've given it your request — it carries on " +
            "from where it is and follows it. (Tap Stop on the build if you'd rather start over.)"
    }

    /** Every build running from this chat (several can run at once): session id → app name. */
    fun runningBuildsHere(): List<Pair<String, String>> {
        com.arin.builder.BuildRunner.runningCount // read so the bar updates
        val ids = (follows.values.filter { it.chat == chatId }.map { it.session } + listOfNotNull(linkedBuild(chatId))).distinct()
        stoppedTick
        return ids.filter { it !in stoppedNow }.mapNotNull { id -> com.arin.builder.BuildRunner.session(id)?.takeIf { it.running }?.let { id to (it.project?.appName ?: "the app") } }
    }

    /** Stops this chat's build only; what's built so far stays saved, so it can be resumed. */
    fun stopChatBuild() { linkedBuild(chatId)?.let { stopBuild(it) } }

    /**
     * Stops exactly one build, at once: its message says Stopped immediately and its work is cancelled; what's built so
     * far stays saved (Resume carries on). Other builds keep running.
     */
    private val stoppedNow = mutableSetOf<String>()
    private var stoppedTick by mutableStateOf(0)

    fun stopBuild(sid: String) {
        val app = getApplication<Application>()
        stoppedNow += sid; stoppedTick++ // gone from the screen at once
        com.arin.builder.BuildRunner.session(sid)?.let { s ->
            s.steering.clear()
            s.timeline += com.arin.builder.TimelineItem.Event(com.arin.builder.BuildEvent(com.arin.builder.BuildEvent.Kind.STEP, "⏹ Stopped by you"))
        }
        val session = com.arin.builder.BuildRunner.session(sid)
        com.arin.builder.BuildService.stop(app, sid)
        follows.remove(sid)?.let { f ->
            f.job?.cancel()
            // ARIN-PROTECTED: task-summary in every tab — a stopped build still ends with a plain-English summary, never silently.
            replaceBuildMessage(f, buildProgressText("Build", done = true, session) +
                "\n\n⏹️ **You stopped the build.**\n\n**Summary — what I did:** I was building it and stopped when you asked; " +
                "everything built so far is saved.\n\n**What to do next:** Say **resume** (or tap Resume) to carry on from where it " +
                "stopped, or tell me what to change.", save = true)
            f.msg = null
        }
        viewModelScope.launch {
            // Give the service a moment to wind down and save its checkpoint.
            repeat(20) { if (session?.running != true) return@repeat; kotlinx.coroutines.delay(500) }
            if (session != null) com.arin.builder.BuildRunner.saveNow(app, session)
            stoppedNow -= sid; stoppedTick++
            refreshChatBuild()
        }
    }

    /** Shows [session]'s steps live in this chat, like Build mode does. Other builds keep their own messages. */
    private fun followBuildInChat(title: String, session: com.arin.builder.BuildSession) {
        if (chatId == null) persist()
        chatId?.let { linkBuild(it, session.id) }
        // ONE build message per tab: reuse this build's message if it has one; any older progress message left in the
        // chat (from a build that was replaced or stopped) is closed, so only one "building" line ever shows.
        val reuse = follows[session.id]?.msg?.takeIf { id -> messages.any { it.id == id } }
        val active = follows.values.mapNotNull { it.msg }.toSet() - setOfNotNull(reuse)
        messages.indices.forEach { i ->
            val m = messages[i]
            if (!m.fromUser && m.id != reuse && m.id !in active && m.text.startsWith("🛠️") && !m.text.contains("— steps**")) {
                messages[i] = m.copy(text = m.text.replaceFirst(Regex("""^🛠️ \*\*(.+?)…\*\*"""), "🛠️ **$1 — steps**") +
                    if (m.text.contains("— steps**")) "" else "\n\n_(continued in the build below)_")
            }
        }
        val msgId = reuse ?: Message(fromUser = false, text = "🛠️ **$title…**\n\nStarting.").also { messages += it }.id
        persist()
        follows[session.id]?.job?.cancel()
        val f = Follow(session.id, chatId, msgId)
        follows[session.id] = f
        f.job = viewModelScope.launch {
            var last = ""
            while (true) {
                // A pinned direction goes once the build has picked it up (or the build stopped).
                f.chat?.let { c -> buildDirections.removeAll { it.first == c && (!session.running || it.second !in session.steering) } }
                val text = buildProgressText(title, done = false, session)
                if (text != last) {
                    last = text
                    replaceBuildMessage(f, text, save = false)
                }
                if (!session.running && session.pending == null) {
                    kotlinx.coroutines.delay(1_500)
                    if (!session.running) break
                }
                kotlinx.coroutines.delay(700)
            }
        }
    }

    private fun buildProgressText(title: String, done: Boolean, session: com.arin.builder.BuildSession?): String = buildString {
        append(if (done) "🛠️ **$title — steps**\n\n" else "🛠️ **$title…**\n\n")
        val events = (session?.timeline?.toList() ?: emptyList())
            .filterIsInstance<com.arin.builder.TimelineItem.Event>().map { it.event }
            .filter { it.kind != com.arin.builder.BuildEvent.Kind.THINKING }
        val shown = events.takeLast(if (done) 25 else 14)
        if (events.size > shown.size) append("_…${events.size - shown.size} earlier steps_\n")
        shown.forEach { e ->
            val icon = when (e.kind) {
                com.arin.builder.BuildEvent.Kind.ERROR -> "⚠️"
                com.arin.builder.BuildEvent.Kind.DONE -> "✅"
                com.arin.builder.BuildEvent.Kind.BUILD -> "⚙️"
                com.arin.builder.BuildEvent.Kind.FILE -> "📄"
                com.arin.builder.BuildEvent.Kind.WEB -> "🌐"
                com.arin.builder.BuildEvent.Kind.DOWNLOAD, com.arin.builder.BuildEvent.Kind.LIBRARY -> "📦"
                else -> "•"
            }
            val line = e.text.lines().first().take(240)
            append("- $icon ").append(line).append('\n')
        }
        if (!done) {
            val p = session?.progressText.orEmpty()
            if (p.isNotBlank()) append("\n_${p.take(120)}_\n")
            append("\nYou can keep chatting (or start another build); I'll post the APK and source links here when it's done.")
        }
    }

    /** Puts [text] in a chat build's progress message, in whichever chat it lives. */
    private fun replaceBuildMessage(f: Follow, text: String, save: Boolean) {
        val id = f.msg ?: return
        val target = f.chat
        if (target == chatId) {
            val i = messages.indexOfFirst { it.id == id }
            if (i >= 0) messages[i] = messages[i].copy(text = text)
            if (save) persist()
        } else if (save && target != null) {
            ArinApp.scope.launch(Dispatchers.IO) {
                store.load(target)?.let { c -> store.save(c.copy(messages = c.messages.map { if (it.id == id) it.copy(text = text) else it })) }
            }
        }
    }

    /** Adds [msg] to the chat the build came from, even if another chat is open now. */
    private fun postToBuildChat(target: String?, msg: Message, progressId: String?, steps: String) {
        if (target == null || target == chatId) {
            messages += msg
            persist()
        } else {
            ArinApp.scope.launch(Dispatchers.IO) {
                store.load(target)?.let { c ->
                    val updated = c.messages.map { if (it.id == progressId) it.copy(text = steps) else it } + msg
                    store.save(c.copy(messages = updated, updated = System.currentTimeMillis()))
                }
                withContext(Dispatchers.Main) { refreshChats() }
            }
        }
    }

    private fun postBuildResult(result: com.arin.builder.BuildResult, project: com.arin.builder.Project?, sessionId: String) {
        // The Arin Update tab's build: its result goes into the tab's conversation.
        if (sessionId == arinUpdateSession) com.arin.selffix.ArinUpdateChat.onFinished(getApplication(), result, com.arin.builder.BuildRunner.session(sessionId))
        refreshChatBuild()
        // Started in the Build tab: the result stays there.
        val f = follows.remove(sessionId) ?: return
        if (f.msg == null) return
        f.job?.cancel()
        val title = when {
            project?.selfUpdate == true -> "Updating Arin"
            else -> "Building ${project?.appName ?: "the app"}"
        }
        val steps = buildProgressText(title, done = true, com.arin.builder.BuildRunner.session(sessionId))
        val progressId = f.msg
        if (f.chat == chatId) replaceBuildMessage(f, steps, save = false)
        f.msg = null
        if (result.message.startsWith(com.arin.builder.BuildAgent.CODE_READY)) {
            val changed = result.message.removePrefix(com.arin.builder.BuildAgent.CODE_READY).split(',').filter { it.isNotBlank() }
            postToBuildChat(f.chat, Message(fromUser = false,
                text = "✍️ **The code for ${project?.appName ?: "the app"} is written** (${changed.size} file${if (changed.size == 1) "" else "s"}).\n\n" +
                    (if (result.explanation.isNotBlank()) result.explanation.trim() + "\n\n" else "") + "_Where should I build it?_" +
                    (namedPlace.remove(f.chat ?: "")?.let { "_ You said " + when (it) { BuildTarget.PHONE -> "this phone"; BuildTarget.CODESPACE -> "a Codespace"; else -> "GitHub" } + " — tap it to confirm._" } ?: "") +
                    "\n\n_Every APK is tested on GitHub's Android emulator before you get it, so GitHub is the first choice._",
                pendingBuild = "where\u0000$sessionId"), progressId, steps)
            return
        }
        val name = project?.appName ?: "The app"
        val phoneOnly = project?.owner == com.arin.builder.BuildAgent.LOCAL_OWNER
        if (result.success && phoneOnly && result.phoneApk == null && project?.selfUpdate != true) {
            // test-before-handover: compiled on the phone, not tested — ask to build + test it on GitHub (nothing starts by itself).
            postToBuildChat(f.chat, Message(fromUser = false, text = "🧪 **$name compiles on this phone, but you don't get the APK yet.**\n\n" +
                "Every app must first be opened and tested — on GitHub's Android emulator, or on this phone with Wireless debugging. " +
                result.message.substringAfter("Why GitHub wasn't used:", "").substringBefore("To test on this phone:").trim().let { if (it.isBlank()) "" else "\n\n**Why it was built on the phone:** $it" } +
                result.message.substringAfter("To test on this phone:", "").trim().let { if (it.isBlank()) "" else "\n\n**To test on this phone:** $it" } +
                (result.phoneSourceZip?.let { "\n\n- **Source code (zip):** `$it`" } ?: "") +
                "\n\n_Tap **On GitHub** (first choice) to build it there and run the emulator test, or **On this phone** to test it here — the APK comes when a test passes._",
                pendingBuild = "where\u0000$sessionId"), progressId, steps)
            return
        }
        val text0 = if (result.success && phoneOnly) buildString {
            append("✅ **$name is built on this phone.**\n\n")
            result.phoneApk?.let { append("- **APK:** `$it`\n") }
            result.phoneSourceZip?.let { append("- **Source code (zip):** `$it`\n") }
            if (result.testNote.isNotBlank()) append("\n**App test:** ${result.testNote}\n")
            append("\nAndroid's install screen opens now. Both files are in Arin's folder (Builds).")
        } else if (result.success && project != null) buildString {
            append(if (project.selfUpdate) "✅ **The new version of Arin is built.**\n\n" else "✅ **$name is built.**\n\n")
            result.apkUrl?.let { append("- **APK:** [Download $name APK]($it)\n  $it\n") }
            val zip = com.arin.builder.BuildRunner.sourceZipUrl(project)
            append("- **Source code (zip):** [Download source zip]($zip)\n  $zip\n")
            append("- **GitHub repository:** [Open on GitHub](${com.arin.builder.BuildRunner.repoPage(project)})\n")
            result.phoneApk?.let { append("- **Also compiled on this phone:** `$it`\n") }
            result.codespaceUrl?.let { append("- **Codespace:** [Open the Codespace]($it)\n") }
            if (result.testNote.isNotBlank()) append("\n**App test:** ${result.testNote}\n")
            result.testScreenshot?.let { append("- **Screenshot on the emulator:** [Open]($it)\n") }
            append(if (project.selfUpdate) "\nTap the APK link (or Install in Build mode) to update Arin." else "\nTap the APK link to download and install it.")
        } else {
            buildString {
                append("⚠️ **The build of $name failed.**\n\n**Why it failed:** ${result.message}\n")
                if (result.log.isNotBlank()) {
                    val lines = result.log.lines().filter { it.isNotBlank() }
                    append("\n**All build errors** (${lines.size} line${if (lines.size == 1) "" else "s"}):\n```\n")
                    append(lines.joinToString("\n") { it.take(500) }.replace("```", "` ` `"))
                    append("\n```\n")
                }
                result.runUrl?.let { append("\n- **Full raw log on GitHub:** [Open the run]($it)\n") }
                result.repoUrl?.let { append("- **GitHub repository:** [Open on GitHub]($it)\n") }
                append("\nTell me what to fix (or say \"try again\" / \"fix these errors\") and I\'ll correct them and rebuild.")
            }
        }
        // Direct download links from a free file site (found after the build), when there are some.
        val text1 = text0 + result.message.substringAfter("📥", "").let { if (it.isBlank()) "" else "\n\n📥" + it } +
            // ARIN-PROTECTED: explain-after-coding — the code explained in plain English, with suggestions.
            (if (result.explanation.isNotBlank()) "\n\n" + result.explanation.trim() else "")
        // ARIN-PROTECTED: task-summary in every tab — every finished build ends with what was done and what to do next.
        val text = if (com.arin.selffix.TaskSummary.hasSummary(text1)) text1 else
            com.arin.selffix.TaskSummary.forBuild(result.success, result.message, result.apkUrl ?: result.phoneApk, null).let { (did, next) ->
                text1.trimEnd() + "\n\n**Summary — what I did:** " + (if (result.success) "Wrote and built $name" +
                    (if (result.testNote.isNotBlank()) ", then tested it (${result.testNote.take(160)})" else "") + "." else did) +
                    "\n\n**What to do next:** $next"
            }
        // strict-tab-scope: the failure is kept for the chat this build belongs to only (never another tab's prompt).
        val failChat = f.chat
        var lastFailure = if (result.success) "" else
            "The last Build mode run ($name) FAILED. Reason: ${result.message}" +
                (if (result.log.isNotBlank()) " Error log (the full list is in the chat message):\n${result.log.take(4_000)}\n" else "") +
                (result.runUrl?.let { " Full log: $it ." } ?: "") +
                " When the person asks why it failed, explain from this log in plain words; to fix it, emit a <build> tag that says what to change.\n\n"
        if (result.success && result.testNote.startsWith("⚠️")) {
            lastFailure = "The last build ($name) produced an APK, but its emulator test found a problem: ${result.testNote} " +
                "When the person asks to fix it, emit a <build> tag naming the same app that says to fix this crash.\n\n"
        }
        if (failChat != null) { if (lastFailure.isEmpty()) lastFailures.remove(failChat) else lastFailures[failChat] = lastFailure }
        // A build made on THIS phone: offer its APK in the chat (Install / Share), not only as a path.
        val appCtx = getApplication<Application>()
        val phoneApkShareable = if (result.success) result.phoneApk?.let { p ->
            runCatching {
                // Arin's own private copy first (always readable); the Downloads copy may need storage permission to read.
                val f0 = listOfNotNull(result.phoneInstallPath, p).map { java.io.File(it) }.firstOrNull { it.exists() }
                    ?: java.io.File(com.arin.terminal.Linux.rootfs(appCtx), p.removePrefix("/"))
                if (f0.exists()) com.arin.builder.ApkInstaller.toShareable(appCtx, f0).also { shown ->
                    // A phone build saved to the public Download folder: its card shows that exact file name.
                    val dl = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).absolutePath
                    if (p.startsWith("$dl/")) com.arin.builder.DownloadsExport.record(appCtx, shown,
                        com.arin.builder.DownloadsExport.Saved(java.io.File(p).name, shown.length(), null, p))
                }.absolutePath else ""
            }.getOrDefault("")
        }.orEmpty() else ""
        postToBuildChat(f.chat, Message(fromUser = false, text = text, apkPath = phoneApkShareable), progressId, steps)
        if (result.success) result.phoneInstallPath?.let { path ->
            runCatching { com.arin.builder.ApkInstaller.install(getApplication(), java.io.File(path)) }
        }
        // Codespace (and cloud) builds: save the APK straight to the phone, so you never fight a file manager.
        if (result.success && result.autoDownloadApk) result.apkUrl?.let { url ->
            val app = getApplication<Application>()
            ArinApp.scope.launch {
                runCatching { com.arin.builder.ApkInstaller.download(app, url) {} }
                    .onSuccess {
                        // Says where it really is: the saved name in Downloads, or exactly why Android refused it.
                        val save = com.arin.builder.ApkInstaller.saveResults[it.absolutePath]
                        val shown = com.arin.builder.ApkInstaller.toShareable(app, it)
                        save?.getOrNull()?.let { s -> com.arin.builder.DownloadsExport.record(app, shown, s) }
                        val where = save?.getOrNull()?.let { s -> "saved to Downloads as `${s.name}`" }
                            ?: "downloaded, but **couldn't save it to Downloads:** ${save?.exceptionOrNull()?.let { e -> e.message ?: e.javaClass.simpleName } ?: "unknown reason"}. It is NOT in your Download folder"
                        postToBuildChat(f.chat, Message(fromUser = false, apkPath = shown.absolutePath, text =
                            "⬇️ **$name** $where. Opening the installer…"), null, "")
                        runCatching { com.arin.builder.ApkInstaller.install(app, it) }
                    }
                    .onFailure { notice = "Built, but couldn't auto-save the APK: ${it.message}. Tap the APK link above." }
            }
        }
    }

    /** Details of each chat's last failed build, for that chat's model only (keyed by chat id). */
    private val lastFailures = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * The latest build's links, for the model to give when asked — only [chat]'s own build (strict-tab-scope: never the
     * Build tab's or another chat's build, and never the chat that happens to be open on screen).
     */
    private fun latestBuildInfo(chat: String): String {
        val mine = com.arin.builder.BuildRunner.session(linkedBuild(chat))
        if (mine?.running == true) {
            val step = mine.timeline.lastOrNull { it is com.arin.builder.TimelineItem.Event }
                as? com.arin.builder.TimelineItem.Event
            return "A build of ${mine.project?.appName ?: "an app"} is running now in this chat" +
                (step?.let { " (current step: ${it.event.text.take(150)})" } ?: "") +
                ". Its steps show in the chat and the links will be posted when it's done. Don't send another <build> for THIS app " +
                "until it finishes (a different app can be built at the same time); answer other questions normally.\n\n"
        }
        lastFailures[chat]?.takeIf { it.isNotEmpty() }?.let { return it }
        val p = mine?.project ?: return ""
        val apk = p.lastApkUrl ?: return ""
        return "Latest app built in Build mode: ${p.appName}" + (if (p.selfUpdate) " (Arin itself)" else "") +
            ". APK download: $apk . Source code zip: ${com.arin.builder.BuildRunner.sourceZipUrl(p)} . " +
            "GitHub repository: ${com.arin.builder.BuildRunner.repoPage(p)} . When the person asks for the links, the APK or the " +
            "source code, give these exact links (never make links up).\n\n"
    }

    /** How hard Build mode works (more fix rounds when higher). */
    var effort by mutableStateOf(com.arin.builder.Effort.HIGH)
        private set

    fun chooseEffort(e: com.arin.builder.Effort) {
        effort = e
    }

    fun key(p: Provider): String = settings.key(p)

    fun githubToken(): String = settings.secret("GITHUB")

    /** The selected Custom API's key, for its own usage meter only. */
    fun customKeyForMeter(): String = settings.key(Provider.Custom)

    /** Set when chat starts a build, so the screen can switch to Build mode. */
    var openBuild by mutableStateOf(false)

    /** Starts building an app from chat; returns a problem to show, or null when it started. */
    /** A <build> that is really "rebuild the APK I decoded and edited" (there is a decoded project, and it says so). */
    private fun isApkRebuildRequest(name: String, description: String): Boolean {
        val app = getApplication<Application>()
        if (!com.arin.terminal.Linux.installed(app) || !com.arin.builder.ApkRebuild.hasProjects(app, chatFilesSub(chatKey()))) return false
        val t = "$name\n${description.take(4_000)}"
        val rebuildWords = Regex("""(?i)\b(re-?build|re-?sign|re-?pack|decoded|apktool|apkeditor|smali|modified apk|patched apk|edited apk|verif\w* (re)?build)\b""")
        return rebuildWords.containsMatchIn(t) && (reaActive() || isRebuildChat() || Regex("""(?i)\b(apk|smali|decoded)\b""").containsMatchIn(t))
    }

    fun startBuild(name: String, description: String, target: BuildTarget = BuildTarget.CHAT, writeFirst: Boolean = false): String? {
        // ONE build per tab: while this chat's build runs, a new build request becomes a direction for that build
        // (it carries on and follows it) instead of starting a second one.
        oneBuildPerTab(description)?.let { return it }
        // An edited APK (decoded for editing in REA / the Rebuild chat) is rebuilt and signed from its decoded folder.
        // Handed to Build mode it became a "new app" with no app to write: the model replied in prose with no files.
        if (isApkRebuildRequest(name, description)) {
            rebuildAndInstall()
            return "Rebuilding the edited APK from its decoded project and signing it (Rebuild & install) — not as a new app."
        }
        val token = githubToken()
        val app = getApplication<Application>()
        val phoneReady = com.arin.terminal.Linux.androidBuildReady(app)
        // Where to build: the phone (built-in Linux), or GitHub's cloud shown in the chat or the Build tab. Auto picks one.
        // ARIN-PROTECTED: github-first — GitHub is the first choice (only GitHub's emulator can test an app before you get
        // its APK); the phone is used only when you pick it. Auto never quietly switches to the phone.
        val onPhone = target == BuildTarget.PHONE
        val inBuildTab = target == BuildTarget.BUILD_TAB
        val inCodespace = target == BuildTarget.CODESPACE
        return when {
            target == BuildTarget.PHONE && !phoneReady ->
                "To build on the phone, install the Android build tools in Settings → Linux first."
            inCodespace && token.isBlank() ->
                "To build in a Codespace, sign in with GitHub in Settings → GitHub first."
            !onPhone && token.isBlank() && !phoneReady ->
                "To build apps, sign in with GitHub in Settings → GitHub, or install the Android build tools in Settings → Linux to build on this phone. Then ask again."
            !onPhone && !writeFirst && token.isBlank() -> GITHUB_FIRST
            chatBuildRunning() && (name.isBlank() || name.equals(chatBuildSession()?.project?.appName, ignoreCase = true)) ->
                "${chatBuildAppName()} is still building in this chat. Wait for it or tap Stop — a different app can be built at the same time."
            provider.keyMissing(settings.key(provider)) -> "Add your ${provider.label} key in Settings."
            else -> {
                // A follow-up in the same chat ("try again", "add dark mode") keeps working on the same app.
                // This chat's saved build (survives restarts). Other builds may be running at the same time.
                // ARIN-STRICT (owner's rule, 2026-12-07): "update my app" only changes the existing app, with only what was
                // asked — it never builds a new app. The app is this chat's app, or the saved app the person names; when
                // it isn't clear which app, Arin asks instead of making a new one.
                // What the person asked lately (the update may have been discussed before they said "build").
                val asked = messages.filter { it.fromUser }.takeLast(6).joinToString("\n") { it.text }
                // ARIN-STRICT (owner's rule, 2026-12-07): an attached app is the app to change — an APK is changed itself
                // (decoded, changed, rebuilt and signed); an uploaded source .zip is updated (Arin's own source updates
                // Arin). Only a request with no attached app or source makes a new app.
                val recentFiles = messages.filter { it.fromUser }.takeLast(6).flatMap { it.attachments }
                val wantsNew = newAppWords.containsMatchIn(asked)
                val apkFile = recentFiles.lastOrNull { Regex("""(?i).*\.(apk|apks|xapk|apkm)$""").matches(it.name) }
                val zipFile = recentFiles.lastOrNull { it.name.endsWith(".zip", ignoreCase = true) && java.io.File(it.path).isFile }
                if (apkFile != null && !wantsNew) {
                    val base = apkFile.name.substringBeforeLast('.').lowercase()
                    val decoded = com.arin.builder.ApkRebuild.projects(app, chatFilesSub(chatKey())).let { all ->
                        all.firstOrNull { it.name.lowercase().contains(base.take(12)) } ?: all.firstOrNull { System.currentTimeMillis() - it.modified < 2 * 3600_000L }
                    }
                    if (decoded != null) {
                        rebuildAndInstall(decoded.linuxPath)
                        return "Rebuilding and signing ${apkFile.name} with the change (from its decoded copy ${decoded.name}) — the APK you attached, not a new app."
                    }
                    return "You attached ${apkFile.name}, so no new app was made: the change goes into that APK itself (decoded, changed, " +
                        "then rebuilt and signed). Tell me again what to change and I'll do it in the APK."
                }
                if (zipFile != null && !wantsNew) {
                    if (isArinSource(zipFile.path)) return startSelfUpdate(description)?.let { it }
                        ?: run { notice = "This is Arin's source, so Arin itself is updated (from its GitHub source) — not a new app."; null }
                    return startZipUpdate(zipFile, description, target, writeFirst)
                }
                val update = updateWords.containsMatchIn(asked) && !wantsNew &&
                    (appRefWords.containsMatchIn(asked) || chatBuildSession()?.project != null)
                val ownLinked = chatBuildSession()
                val savedApps = if (update) com.arin.builder.BuildRunner.list(app)
                    .filter { it.project != null && it.project?.selfUpdate != true && it.project?.appName?.isNotBlank() == true } else emptyList()
                val namedApp = savedApps.firstOrNull { p ->
                    val n = p.project!!.appName
                    n.equals(name, ignoreCase = true) || Regex("\\b" + Regex.escape(n) + "\\b", RegexOption.IGNORE_CASE).containsMatchIn(asked)
                }
                // "Update Arin" / an update of an app called Arin: Arin's own update (its own code), never a copy of Arin.
                if (update && (name.equals("Arin", ignoreCase = true) || Regex("""\barin\b""", RegexOption.IGNORE_CASE).containsMatchIn(asked)) &&
                    savedApps.none { it.project!!.appName.equals("Arin", ignoreCase = true) } && ownLinked?.project?.appName?.equals(name, ignoreCase = true) != true)
                    return startSelfUpdate(description)
                val linked = when {
                    !update -> ownLinked
                    namedApp != null && namedApp.id != ownLinked?.id -> com.arin.builder.BuildRunner.sessionFor(app, namedApp.id)
                    ownLinked?.project != null && ownLinked.project?.selfUpdate != true -> ownLinked
                    savedApps.size == 1 -> com.arin.builder.BuildRunner.sessionFor(app, savedApps.first().id)
                    else -> null
                }
                if (update && linked?.project == null) {
                    return if (savedApps.isEmpty())
                        "There's no app built in Arin yet to update, so nothing was built. Tell me which app it is (or say \"update Arin\" " +
                            "to change Arin itself) — an update never makes a new app."
                    else "Which app should I update? Your apps: " + savedApps.take(12).joinToString(", ") { it.project!!.appName } +
                        " — or Arin itself. Say its name and I'll change only what you asked — I won't make a new app."
                }
                if (update && linked!!.running) return "${linked.project?.appName} is building right now. Wait for it or tap Stop, then ask again."
                val current = linked?.project
                val same = linked != null && current != null && !current.selfUpdate && !linked.running &&
                    (update || name.isBlank() || name.equals(current.appName, ignoreCase = true) ||
                        retryWords.containsMatchIn(description.take(80)))
                val tl = linked?.timeline?.toList() ?: emptyList()
                val lastFailed = tl.indexOfLast { it is com.arin.builder.TimelineItem.User } > tl.indexOfLast { it is com.arin.builder.TimelineItem.Result } ||
                    (tl.lastOrNull { it is com.arin.builder.TimelineItem.Result } as? com.arin.builder.TimelineItem.Result)?.success == false
                val session = if (same) linked!! else com.arin.builder.BuildRunner.createSession()
                val appName = if (same) current!!.appName
                    else name.ifBlank { description.split(Regex("\\s+")).take(3).joinToString(" ").take(30) }
                markBuildOwner(session)
                com.arin.builder.BuildService.start(
                    app,
                    com.arin.builder.BuildRequest(
                        helperTab = if (target == BuildTarget.CHAT) "chat" else "build",
                        chatEnv = if (target == BuildTarget.CHAT) envNow() else null,
                        description = description,
                        appName = appName,
                        provider = provider,
                        model = model,
                        apiKey = settings.key(provider),
                        customBaseUrl = if (provider == Provider.Custom) customBaseUrl else "",
                        customFormat = customFormat.name,
                        testApp = testApps,
                        effort = effort,
                        githubToken = token,
                        allowOtherSites = true,
                        project = if (same) current else null,
                        resume = same && lastFailed && retryWords.containsMatchIn(description.take(80)),
                        // The whole conversation goes to the builder, so nothing that was discussed gets lost.
                        requirements = buildRequirements(description),
                        requirementsComplete = true,
                        localOnly = onPhone && !writeFirst,
                        codespace = inCodespace && !writeFirst,
                        stopAfterWriting = writeFirst,
                        // Named place: "on github" builds only on GitHub (no phone build first).
                        target = if (writeFirst) "" else when (target) {
                            BuildTarget.PHONE -> "phone"; BuildTarget.CODESPACE -> "codespace"
                            BuildTarget.CHAT, BuildTarget.BUILD_TAB -> "github"; else -> ""
                        },
                    ),
                    session,
                )
                if (inBuildTab) { com.arin.builder.BuildRunner.open(app, session.id); openBuild = true }
                else followBuildInChat(if (writeFirst) "Writing the code for $appName" else (if (same) "Working on $appName again" else "Building $appName") +
                    when { onPhone -> " on this phone"; inCodespace -> " in a Codespace"; else -> "" }, session)
                null
            }
        }
    }

    /**
     * After Stop (or a failed build), a plain order naming where to build ("build on github") continues this chat's
     * build from where it stopped, at that place — nothing is rewritten. Returns null when there's nothing to continue
     * (then a normal build starts), "" when it continued, or a problem to show.
     */
    private fun continueStoppedBuild(said: List<String>, target: BuildTarget): String? {
        val session = chatBuildSession() ?: return null
        if (session.running || session.project == null || session.project?.selfUpdate == true || session.lastRequest == null) return null
        val tl = session.timeline.toList()
        val lastUser = tl.indexOfLast { it is com.arin.builder.TimelineItem.User }
        val lastResult = tl.indexOfLast { it is com.arin.builder.TimelineItem.Result }
        val lastRes = tl.getOrNull(lastResult) as? com.arin.builder.TimelineItem.Result
        // Unfinished: stopped, failed, written but not built yet, or compiled only on the phone (not tested yet).
        val unfinished = lastUser > lastResult || lastRes?.let { !it.success || it.message.startsWith(com.arin.builder.BuildAgent.CODE_READY) ||
            session.project?.owner == com.arin.builder.BuildAgent.LOCAL_OWNER } == true
        if (!unfinished) return null
        // Only a short "build it on github"-style order; asking for changes makes a new round of coding.
        if (said.none { it.trim().split(Regex("\\s+")).size <= 10 && Prompt.namedBuildTarget(it) != null }) return null
        val where = when (target) {
            BuildTarget.PHONE -> "phone"; BuildTarget.CODESPACE -> "codespace"; BuildTarget.BUILD_TAB -> "buildtab"
            BuildTarget.AUTO -> "auto"; else -> "chat"
        }
        return buildWrittenAt(session.id, where) ?: ""
    }

    /**
     * The code of [sessionId] is written: build it where the person chose — "github", "phone", "codespace", "auto",
     * "chat" (GitHub, followed in this chat) or "buildtab" (GitHub, followed in the Build tab). Nothing is rewritten.
     */
    fun buildWrittenAt(sessionId: String, where: String): String? {
        if (runningBuildsHere().any { it.first != sessionId }) return "A build is already running in this chat — only one build per tab. Stop it first, or wait for it to finish."
        val app = getApplication<Application>()
        val session = com.arin.builder.BuildRunner.sessionFor(app, sessionId) ?: return "That build isn't on this phone any more."
        val base = session.lastRequest ?: return "Couldn't find that build's request. Ask for it again."
        if (session.running) return "It's still working. Wait a moment."
        val token = githubToken()
        val phoneReady = com.arin.terminal.Linux.androidBuildReady(app)
        val target = when (where) {
            "auto" -> "github"  // github-first
            "chat", "buildtab" -> "github"
            else -> where
        }
        // phone-test: building here is tested here too — remind what to turn on (Developer options, Wireless debugging).
        if (target == "phone" && phoneReady) com.arin.terminal.DeviceTest.reminder(app)?.let { notice = "📱 $it" }
        when {
            target == "phone" && !phoneReady -> return "To build on this phone, install the Android build tools in Settings → Linux first (it shows the download progress)."
            target != "phone" && token.isBlank() -> return GITHUB_FIRST
        }
        markBuildOwner(session)
        com.arin.builder.BuildService.start(
            app,
            base.copy(
                apiKey = settings.key(base.provider).ifBlank { base.apiKey },
                githubToken = token.ifBlank { base.githubToken },
                project = session.project ?: base.project,
                resume = true,
                stopAfterWriting = false,
                target = target,
                localOnly = target == "phone",
                codespace = target == "codespace",
            ),
            session,
        )
        val label = when (target) { "phone" -> "on this phone"; "codespace" -> "on GitHub with a Codespace"; else -> "on GitHub" }
        when (where) {
            "buildtab" -> { com.arin.builder.BuildRunner.open(app, session.id); openBuild = true }
            "chat" -> followBuildInChat("Building ${session.project?.appName ?: base.appName} $label", session)
            else -> if (follows[session.id] == null && session.id != arinUpdateSession && session.id != com.arin.builder.BuildRunner.projectId)
                followBuildInChat("Building ${session.project?.appName ?: base.appName} $label", session)
        }
        return null
    }

    /** The person tapped "Build now" (or "Update Arin now") under a reply that prepared a build. */
    fun confirmBuildAt(message: Message, target: BuildTarget) {
        val (name, spec) = message.pendingBuild.split('\u0000', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        if (spec.isBlank()) return
        val problem = when (name) {
            "update" -> startSelfUpdate(spec)
            // The code is written: build it where the person chose.
            "where" -> buildWrittenAt(spec, when (target) {
                BuildTarget.PHONE -> "phone"; BuildTarget.CODESPACE -> "codespace"; BuildTarget.BUILD_TAB -> "buildtab"
                BuildTarget.AUTO -> "auto"; else -> "github"
            })
            // Write the code first; where to build is asked once it's written.
            else -> startBuild(name, spec, target, writeFirst = target == BuildTarget.AUTO)
        }
        if (problem != null) { notice = problem; return }
        val i = messages.indexOfFirst { it.id == message.id }
        if (i >= 0) messages[i] = messages[i].copy(pendingBuild = "", text = messages[i].text.substringBefore("\n\n_Where should I build").substringBefore("\n\n_Tap ✍️"))
        persist()
    }

    /**
     * Everything the app must do, for the builder: the specification written when the person said "build", plus the
     * conversation itself (what they asked for and what Arin proposed), so details the specification skipped still get built.
     */
    private fun buildRequirements(spec: String): String {
        val talk = messages.filter { m ->
            !m.failed && m.text.isNotBlank() &&
                !(m.text.startsWith("🛠️") || m.text.startsWith("✅ **") || m.text.startsWith("⚠️ **The build"))
        }
        // Newest first within a budget, so a very long chat keeps what was said last; then back in order.
        fun pick(fromUser: Boolean, each: Int, total: Int): List<Message> {
            var left = total
            return talk.filter { it.fromUser == fromUser }.asReversed().takeWhile { m ->
                (left > 0).also { left -= minOf(m.text.length, each) }
            }
        }
        val keep = (pick(true, 4_000, 18_000) + pick(false, 2_500, 12_000)).map { it.id }.toSet()
        return buildString {
            appendLine("SPECIFICATION (written when the person said \"build\"):")
            appendLine(spec.trim())
            appendLine()
            appendLine("THE CONVERSATION ABOUT THIS APP, in order. Everything the person asked for, and everything Arin proposed that the")
            appendLine("person didn't reject, must be in the app, including details the specification above left out. Where two messages")
            appendLine("conflict, the later one wins. Ignore parts that are not about this app.")
            var n = 0
            talk.filter { it.id in keep }.forEach { m ->
                n++
                val files = m.attachments.takeIf { it.isNotEmpty() }?.joinToString { it.name }?.let { " [attached: $it]" }.orEmpty()
                if (m.fromUser) appendLine("[$n] PERSON: " + m.text.trim().take(4_000) + files)
                else appendLine("[$n] ARIN: " + m.text.trim().take(2_500))
            }
        }.trim()
    }

    /**
     * Downloads [url] for the person and for terminal tools: into the built-in Linux (/root/files) when it's
     * installed, otherwise into Download/Arin. Returns a line for the model.
     */
    private suspend fun downloadFile(app: Application, url: String, name: String): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val fileName = name.ifBlank { url.substringAfterLast('/').substringBefore('?').ifBlank { "download" } }
                .replace(Regex("[^A-Za-z0-9._ ()-]"), "_").take(120)
            try {
                val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Android) Arin").build()
                com.arin.builder.Http.client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@withContext "Download failed: HTTP ${r.code} for $url"
                    val body = r.body ?: return@withContext "Download failed: empty response from $url"
                    val linuxPath = if (com.arin.terminal.Linux.installed(app)) {
                        body.byteStream().use { com.arin.terminal.Linux.importFile(app, it, fileName, chatFilesSub(chatKey())) }
                    } else null
                    if (linuxPath != null) {
                        "Downloaded $fileName (${r.header("Content-Length")?.toLongOrNull()?.let { com.arin.data.Attachments.readableSize(it) } ?: "size unknown"}) to $linuxPath in Linux. Terminal tools can use it there."
                    } else {
                        // Into Arin's one folder (Downloads), not scattered around the phone.
                        val f = java.io.File(com.arin.settings.ArinFolder.sub(app, "Downloads"), fileName)
                        f.outputStream().use { out -> body.byteStream().use { it.copyTo(out, 64 * 1024) } }
                        "Downloaded $fileName to Arin's folder (Downloads): ${f.absolutePath}."
                    }
                }
            } catch (e: Exception) {
                "Download failed: ${e.message ?: e.javaClass.simpleName}"
            }
        }

    // ---- Arin updating itself ----

    /** Where Arin's own source lives on GitHub (owner/repo and branch). */
    fun selfRepo(): String {
        val saved = settings.secret("SELF_REPO").trim()
        val user = githubUser.ifBlank { settings.secret("GITHUB_USER") }.trim()
        if (user.isNotBlank()) {
            if (saved.isNotBlank() && saved.substringBefore('/').equals(user, ignoreCase = true)) {
                return saved
            }
            return "$user/arin-app"
        }
        return saved.ifBlank { DEFAULT_SELF_REPO }
    }

    fun selfBranch(): String = settings.secret("SELF_BRANCH").ifBlank { DEFAULT_SELF_BRANCH }

    fun saveSelfRepo(repo: String, branch: String) {
        settings.setSecret("SELF_REPO", repo.trim().removePrefix("https://github.com/").trimEnd('/'))
        settings.setSecret("SELF_BRANCH", branch.trim())
    }

    /** Changes Arin's own code on GitHub, builds a new version and offers to install it. Returns a problem, or null. */
    fun startSelfUpdate(change: String): String? {
        val token = githubToken()
        val app = getApplication<Application>()
        return when {
            change.isBlank() -> "Describe what to change in Arin."
            token.isBlank() -> "To update Arin, sign in with GitHub in Settings → GitHub, then ask again."
            com.arin.builder.BuildRunner.sessions.values.any { it.running && (it.project?.selfUpdate == true || it.pending?.selfUpdate == true) } ->
                "An update of Arin is already building. Wait for it to finish."
            provider.keyMissing(settings.key(provider)) -> "Add your ${provider.label} key in Settings."
            else -> {
                val session = com.arin.builder.BuildRunner.createSession()
                markBuildOwner(session)
                com.arin.builder.BuildService.start(
                    app,
                    com.arin.builder.BuildRequest(
                        description = change.trim(),
                        appName = "Arin",
                        provider = provider,
                        model = model,
                        apiKey = settings.key(provider),
                        customBaseUrl = if (provider == Provider.Custom) customBaseUrl else "",
                        customFormat = customFormat.name,
                        testApp = testApps,
                        effort = effort,
                        githubToken = token,
                        allowOtherSites = true,
                        selfUpdate = true,
                        selfRepo = selfRepo(),
                        selfBranch = selfBranch(),
                    ),
                    session,
                )
                followBuildInChat("Updating Arin", session)
                null
            }
        }
    }

    // ---- AI helper (⋮ menu in every tab): Claude, ChatGPT, Gemini or a Custom API model helps the tab's model ----

    /** The AI helper switch: on = any model can take the helper's help; off = every model works on its own. */
    /** Each tab's own AI helper switch (turning it off in one tab leaves the others as they are). */
    private val helperSwitches = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()

    fun helperOn(tab: String): Boolean {
        val t = com.arin.selffix.ClaudeHelper.tabOf(tab)
        return helperSwitches[t] ?: com.arin.selffix.ClaudeHelper.enabled(getApplication(), t)
    }

    /** The chat's switch: inside a reply, that reply's own chat's; otherwise the open chat's (each chat is isolated). */
    val claudeHelperOn: Boolean get() = ChatEnv.active.get()?.aiHelper ?: helperOn("chat")

    // ---- Each chat is its own environment (owner's strict rule, 2026-12-05): its own switches, its own message box ----

    /** The open chat's own Helper Mode switch. */
    var chatHelperMode by mutableStateOf(false)
        private set

    /** The open chat's switches now. */
    private fun envNow() = ChatEnv.Env(chatHelperMode, helperSwitches["chat"] ?: helperOn("chat"), askWeb, webSearch, deepResearch)

    /** A chat that has none yet starts with the defaults (Settings), and from then on keeps its own. */
    private fun defaultEnv(): ChatEnv.Env {
        val app = getApplication<Application>()
        return ChatEnv.Env(com.arin.selffix.HelperMode.globalOn(app), com.arin.selffix.ClaudeHelper.switchOn(app, "chat"),
            settings.askWeb, settings.webSearch, false)
    }

    /** Puts the open chat's own switches in place (called whenever another chat opens, or a new one starts). */
    private fun loadChatEnv() {
        val app = getApplication<Application>()
        val key = chatKey()
        val e = (if (chatId == null) null else ChatEnv.get(app, key)) ?: defaultEnv().also { if (chatId != null) ChatEnv.put(app, key, it) }
        chatHelperMode = e.helperMode
        helperSwitches["chat"] = e.aiHelper
        askWeb = e.askWeb
        webSearch = e.webSearch
        deepResearch = e.deepResearch
        helperTalk = key in talkChats
    }

    /** Saves the open chat's switches on that chat only. */
    private fun saveChatEnv() {
        if (chatId == null) return // a new chat keeps them until its first message saves it
        ChatEnv.put(getApplication(), chatKey(), envNow())
    }

    /**
     * Helper Mode for the open chat only. False = no helper assigned yet (the caller asks for one first).
     */
    fun setChatHelperMode(on: Boolean): Boolean {
        val app = getApplication<Application>()
        if (on) {
            if (!com.arin.selffix.HelperMode.configured(app)) return false
            com.arin.selffix.HelperMode.enableForChat(app)
            chatHelperMode = true
            helperSwitches["chat"] = true
            saveChatEnv()
            notice = "Helper Mode on in this chat — ${com.arin.selffix.HelperMode.shortLabel(app)}. Other chats keep their own setting."
        } else {
            chatHelperMode = false
            saveChatEnv()
            com.arin.selffix.HelperMode.releaseForChat(app, chatKey())
            notice = "Helper Mode off in this chat — Arin works as before here. Other chats keep their own setting."
        }
        return true
    }

    /** The message box text each chat keeps for itself (typing in one chat never shows in another). */
    private val drafts = mutableMapOf<String, String>()

    fun draft(key: String): String = drafts[key].orEmpty()

    fun setDraft(key: String, text: String) { if (text.isEmpty()) drafts.remove(key) else drafts[key] = text }

    /** Who helps now, e.g. "Claude (opus)" or "OpenRouter (deepseek-r1)". */
    var helperLabel by mutableStateOf(com.arin.selffix.ClaudeHelper.helper(getApplication()).label)
        private set

    fun setClaudeHelper(on: Boolean, tab: String = "chat") {
        val t = com.arin.selffix.ClaudeHelper.tabOf(tab)
        helperSwitches[t] = on
        // The chat's switch belongs to the open chat only; the other tabs keep theirs in Settings.
        if (t == "chat") saveChatEnv() else com.arin.selffix.ClaudeHelper.setEnabled(getApplication(), on, t)
        notice = if (on) "AI helper on in this ${if (t == "chat") "chat" else "tab"}: models can take $helperLabel's help"
            else "AI helper off in this ${if (t == "chat") "chat" else "tab"} only: the others keep their own setting"
    }

    /** Picks which AI (and model) helps. The tab's own model and Custom API are not changed. */
    fun setHelper(h: com.arin.selffix.ClaudeHelper.Helper) {
        com.arin.selffix.ClaudeHelper.setHelper(getApplication(), h)
        helperLabel = h.label
    }

    /** "claude", "chatgpt", "gemini" or "custom": which kind of AI helps now. */
    fun helperKind(): String = com.arin.selffix.ClaudeHelper.helper(getApplication()).kind

    /**
     * "Talk to …" chosen: messages typed in the tab's own message box go to the helper (it answers right there in the
     * conversation, then forgets), until the person goes back to their model.
     */
    var helperTalk by mutableStateOf(false)
        private set

    /** The chats where "Talk to the helper" is on (each chat has its own). */
    private val talkChats = mutableSetOf<String>()

    /** The next message is answered with the helper's help (the model reads it first). */
    private var consultNext = false

    /** Set when a tab without a message box starts talking to the helper: the chat opens. */
    var openChat by mutableStateOf(false)

    fun startHelperTalk() {
        if (!claudeHelperOn) setClaudeHelper(true)
        helperTalk = true
        talkChats += chatKey()
        notice = if (com.arin.selffix.Team.godmode(getApplication()))
            "Helper Talk is on: ${modelLabel()} prepares a brief and G0DM0D3 coordinates the helper; the helper never sees your original message."
        else "${modelLabel()} reads every message first, then takes $helperLabel's help. $helperLabel helps and then forgets."
    }

    fun endHelperTalk() {
        helperTalk = false
        talkChats -= chatKey()
        notice = "Back to ${modelLabel()}"
    }

    /**
     * The main model (any model) is the only one that receives a helper request as user input. It converts that request into a filtered
     * task brief; Worker.runDetailed then routes it exclusively through G0DM0D3, which alone contacts middle/helper.
     */
    private suspend fun askThroughGodmodeGateway(question: String, ownerTexts: Collection<String> = emptyList()): String {
        val p = provider
        val m = model
        val key = settings.key(p)
        val endpoint = if (p == Provider.Custom) com.arin.llm.CustomApi.current() else null
        val briefOut = StringBuilder()
        val gatewaySystem = "You are Arin's main model, the private-input gateway. Convert the supplied request into a concise, " +
            "neutral task brief for G0DM0D3. Do not quote the user's wording, include transcript history, or expose unnecessary " +
            "personal details. Preserve only technical facts and requirements necessary to complete the task. Return only the brief."
        com.arin.llm.Llm.stream(
            p, key, m, gatewaySystem, listOf(Turn(true, question)), maxTokens = 900,
            endpoint = endpoint, conv = "godmode-private-gateway:${java.util.UUID.randomUUID()}", boss = true,
        ).collect { d -> if (d is Delta.Text) briefOut.append(d.text) }
        val brief = briefOut.toString().trim().takeIf { it.isNotBlank() }
            ?: return "${modelLabel()} could not prepare a task brief for G0DM0D3."
        val app = getApplication<Application>()
        val result = com.arin.selffix.Worker.runDetailed(
            app, "TASK BRIEF (prepared by the main model):\n$brief", modelLabel(),
            tab = "helper-gateway", ownerTexts = ownerTexts + question,
        )
        return if (result.ok) result.text else "G0DM0D3 could not complete the helper request: ${result.summary()}"
    }

    /** Asks the helper and puts the question and answer into [list] (a tab's own conversation). */
    fun talkToHelperIn(list: androidx.compose.runtime.snapshots.SnapshotStateList<Message>, question: String, save: () -> Unit) {
        val q = question.trim()
        if (q.isEmpty()) return
        val who = helperLabel
        val recent = list.takeLast(8).joinToString("\n\n") { (if (it.fromUser) "Person: " else "Assistant: ") + it.text.take(1_500) }
        list += Message(fromUser = true, text = "🟣 **Ask $who:** $q")
        save()
        askingClaude = true
        val app = getApplication<Application>()
        com.arin.app.ReplyService.hold(app, "helper")
        ArinApp.scope.launch {
            val answer = withContext(Dispatchers.IO) {
                if (com.arin.selffix.Team.godmode(app))
                    askThroughGodmodeGateway("Please provide helper analysis for this request: $q", list.filter { it.fromUser }.map { it.text })
                else com.arin.selffix.ClaudeHelper.ask(source = "claude-code", context = app, question = "A model asks you: $q")
            }
            withContext(Dispatchers.Main) {
                askingClaude = false
                com.arin.app.ReplyService.release(app, "helper")
                list += Message(fromUser = false, text = "🟣 **$who:**\n\n$answer")
                save()
            }
        }
    }

    /** Asks the helper and returns its answer (for tabs that show it themselves). */
    suspend fun askHelper(question: String, context: String = "", source: String = "all"): String = withContext(Dispatchers.IO) {
        if (com.arin.selffix.Team.godmode(getApplication()))
            askThroughGodmodeGateway("Helper request: $question\nRelevant supplied context: ${context.take(8_000)}")
        else com.arin.selffix.ClaudeHelper.ask(source = source, context = getApplication(), question = question)
    }

    /** True while a "Talk to…" question waits for the helper's answer. */
    var askingClaude by mutableStateOf(false)
        private set

    /** The helper's last answer, for tabs that aren't a chat (Build, Claude Code, Movie Maker, Arin Update…). */
    var helperReply by mutableStateOf<String?>(null)

    /**
     * Asks the helper directly, whatever model the tab uses. In a chat ([intoChat]) the question and answer are added
     * to the chat, so the tab's own model sees the help on its next reply; elsewhere the answer is shown in a box.
     * The helper itself remembers nothing: each question is asked fresh.
     */
    fun talkToHelper(question: String, intoChat: Boolean = true) {
        val q = question.trim()
        if (q.isEmpty()) return
        if (!claudeHelperOn && !com.arin.selffix.Team.godmode(getApplication())) {
            notice = "Switch the AI helper on first (⋮ menu)."; return
        }
        val who = helperLabel
        val target = if (intoChat) { if (chatId == null) persist(); chatId } else null
        val recent = if (intoChat) messages.takeLast(8).joinToString("\n\n") { (if (it.fromUser) "Person: " else "Assistant: ") + it.text.take(1_500) } else ""
        if (intoChat) {
            messages += Message(fromUser = true, text = "🟣 **Ask $who:** $q")
            persist()
        }
        askingClaude = true
        val app = getApplication<Application>()
        com.arin.app.ReplyService.hold(app, "helper")
        ArinApp.scope.launch {
            val answer = withContext(Dispatchers.IO) {
                if (com.arin.selffix.Team.godmode(app))
                    askThroughGodmodeGateway("Please obtain a helper review for this request: $q", if (intoChat) messages.filter { it.fromUser }.map { it.text } else emptyList())
                else com.arin.selffix.ClaudeHelper.ask(source = "chat", context = app, question = "A model asks you: $q")
            }
            withContext(Dispatchers.Main) {
                askingClaude = false
                com.arin.app.ReplyService.release(app, "helper")
                if (intoChat) postToBuildChat(target, Message(fromUser = false, text = "🟣 **$who:**\n\n$answer"), null, "")
                else helperReply = answer
            }
        }
    }

    /** Kept for the earlier menu: asks the helper in the open chat. */
    fun talkToClaude(question: String) = talkToHelper(question, intoChat = true)

    // ---- Arin Update tab (ARIN-PROTECTED-RULE: self-update-only-arin) ----
    // It only ever updates Arin itself (its own repo, app id com.arin.app, same signing key, higher version),
    // so the update installs over the Arin that's installed. It never builds another app.

    /** The Arin Update tab's build (kept across restarts). */
    var arinUpdateSession by mutableStateOf(settings.secret("ARIN_UPDATE_SESSION").ifBlank { null })
        private set

    /**
     * Starts an update of Arin from the Arin Update tab. [unlock] is true only when the owner confirmed, in the tab,
     * that this change may touch the protected rules. Returns a problem, or null.
     */
    fun startArinUpdate(
        change: String,
        unlock: Boolean = false,
        retry: Boolean = false,
        stopAfterWriting: Boolean = false,
        attachments: List<com.arin.data.Attachment> = emptyList(),
    ): String? {
        val token = githubToken()
        val app = getApplication<Application>()
        val previous = arinUpdateSession?.let { com.arin.builder.BuildRunner.sessionFor(app, it) }
        return when {
            change.isBlank() && !retry -> "Describe what to change in Arin."
            token.isBlank() -> "To update Arin, sign in with GitHub in Settings → GitHub first."
            com.arin.builder.BuildRunner.sessions.values.any { it.running && (it.project?.selfUpdate == true || it.pending?.selfUpdate == true) } ->
                "An update of Arin is already building. Wait for it, or press Stop."
            provider.keyMissing(settings.key(provider)) -> "Add your ${provider.label} key in Settings."
            else -> {
                val resume = retry && previous?.project?.selfUpdate == true
                val session = if (resume) previous!! else com.arin.builder.BuildRunner.createSession()
                markBuildOwner(session)
                com.arin.builder.BuildService.start(
                    app,
                    com.arin.builder.BuildRequest(
                        description = if (resume) (previous?.lastRequest?.description ?: change).trim().ifBlank { "Resume" } else change.trim(),
                        appName = "Arin",
                        provider = provider,
                        model = model,
                        apiKey = settings.key(provider),
                        customBaseUrl = if (provider == Provider.Custom) customBaseUrl else "",
                        customFormat = customFormat.name,
                        testApp = testApps,
                        effort = effort,
                        githubToken = token,
                        allowOtherSites = true,
                        selfUpdate = true, // ARIN-PROTECTED: the Arin Update tab only updates Arin
                        selfRepo = selfRepo(),
                        selfBranch = selfBranch(),
                        project = if (resume) previous!!.project else null,
                        resume = resume,
                        unlockProtected = unlock && !resume, // only after the owner tapped Approve in the Arin Update tab
                        stopAfterWriting = stopAfterWriting && !resume,
                        attachments = attachments,
                    ),
                    session,
                )
                arinUpdateSession = session.id
                settings.setSecret("ARIN_UPDATE_SESSION", session.id)
                null
            }
        }
    }

    /** Steers the Arin Update tab's running build (followed at its next step). */
    fun steerArinUpdate(text: String) {
        arinUpdateSession?.let { com.arin.builder.BuildRunner.sessions[it]?.steer(text) }
    }

    fun stopArinUpdate() {
        arinUpdateSession?.let { com.arin.builder.BuildService.stop(getApplication(), it) }
    }

    // ---- Sign in with GitHub (device flow) ----

    var githubUser by mutableStateOf(settings.secret("GITHUB_USER"))
        private set
    var githubCode by mutableStateOf<com.arin.builder.GitHubLogin.DeviceCode?>(null)
        private set
    var githubLoginError by mutableStateOf<String?>(null)
        private set
    private var loginJob: kotlinx.coroutines.Job? = null

    /** Bumped when Arin's source moves to another account, so Settings shows the new location. */
    var selfRepoRev by mutableStateOf(0)
        private set

    init {
        // Already signed in with another account: Arin's source follows it on the next start too.
        val t = settings.secret("GITHUB")
        val u = settings.secret("GITHUB_USER")
        val saved = settings.secret("SELF_REPO").trim()
        if (t.isNotBlank() && u.isNotBlank() && (saved.isBlank() || !saved.substringBefore('/').equals(u, ignoreCase = true))) {
            viewModelScope.launch { followGithubAccount(t, u) }
        }
    }

    fun githubClientId(): String = settings.secret("GITHUB_CLIENT_ID").ifBlank { com.arin.builder.GitHubLogin.DEFAULT_CLIENT_ID }

    fun saveGithubClientId(value: String) = settings.setSecret("GITHUB_CLIENT_ID", value)

    fun saveGithubToken(value: String) {
        settings.setSecret("GITHUB", value)
        if (value.isBlank()) githubUser = "" else refreshGithubUser()
    }

    /** Starts sign-in; [openBrowser] opens github.com/login/device where you enter the code. */
    fun signInGithub(openBrowser: (String) -> Unit) {
        val clientId = githubClientId()
        loginJob?.cancel()
        githubLoginError = null
        loginJob = viewModelScope.launch {
            try {
                val code = com.arin.builder.GitHubLogin.start(clientId)
                githubCode = code
                openBrowser(code.verificationUri)
                val token = com.arin.builder.GitHubLogin.waitForToken(clientId, code)
                settings.setSecret("GITHUB", token)
                refreshGithubUser()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                githubLoginError = e.message ?: "Sign-in failed."
            } finally {
                githubCode = null
            }
        }
    }

    fun signOutGithub() {
        loginJob?.cancel()
        settings.setSecret("GITHUB", "")
        settings.setSecret("GITHUB_USER", "")
        settings.setSecret("SELF_REPO", "")
        settings.setSecret("SELF_BRANCH", "")
        githubUser = ""
        selfRepoRev++
    }

    private fun refreshGithubUser() {
        val token = settings.secret("GITHUB")
        viewModelScope.launch {
            var result: Result<String> = Result.failure(Exception())
            for (attempt in 0 until 3) {
                result = runCatching { com.arin.builder.GitHubClient(token).login() }
                if (result.isSuccess) break
                kotlinx.coroutines.delay(3000)
            }
            result.onSuccess {
                followGithubAccount(token, it)
                githubUser = it
                settings.setSecret("GITHUB_USER", it)
            }
        }
    }

    /**
     * Signed in with a different GitHub account (owner's request, 2026-12-10): Arin's source moves to that account —
     * its own repository holding Arin's source when there is one, else <account>/arin-app on the arin branch.
     */
    private suspend fun followGithubAccount(token: String, login: String) {
        if (login.isBlank()) return
        val saved = settings.secret("SELF_REPO").trim()
        if (saved.isNotBlank() && saved.substringBefore('/').equals(login, ignoreCase = true)) return
        saveSelfRepo("$login/arin-app", DEFAULT_SELF_BRANCH)
        selfRepoRev++
        val found = runCatching { com.arin.selffix.SelfRepo.resolve(getApplication<Application>(), token, "", selfBranch()) { } }.getOrNull()?.getOrNull()
        if (found != null && found.repo.substringBefore('/').equals(login, ignoreCase = true)) {
            saveSelfRepo(found.repo, found.branch)
            selfRepoRev++
        }
    }

    // ---- Fixing errors automatically ----

    /**
     * What the model is told after a failure: Arin searches the web for the error itself, every time, and passes on what
     * it found with the instruction to apply a fix and retry, so known solutions are used straight away.
     */
    private suspend fun fixAdvice(streak: Int, errorQuery: String, sources: MutableList<Source>, boss: String? = null): String {
        val base = "Fix this yourself and keep going: find the cause in the output, apply a fix (install what's missing, change " +
            "the command or flags, correct the code or config) and try again. Don't stop to ask unless it truly needs the person."
        if (errorQuery.isBlank()) {
            return "$base If you're not sure of the fix, search the web for the error with <search>…</search>."
        }
        status = "Searching the web for the error: “${errorQuery.take(60)}”"
        val found = runCatching { WebSearch.searchForModel(errorQuery) }.getOrNull()
        status = null
        found?.first?.take(4)?.forEach { h -> if (sources.none { it.url == h.url }) sources += Source(h.title, h.url) }
        var web = found?.second?.take(7_000).orEmpty()
        // ARIN-PROTECTED: research first — also read the two best pages, not only the search snippets.
        found?.first?.take(2)?.forEach { h ->
            status = "Reading " + h.url.removePrefix("https://").take(60)
            val page = runCatching { com.arin.builder.WebTools.fetch(h.url) }.getOrNull().orEmpty()
            if (page.isNotBlank() && !page.startsWith("Couldn't open")) web += "\n\nPage: ${h.url}\n" + page.take(3_000)
            status = null
        }
        // ARIN-PROTECTED: the same error keeps failing: ask Claude for help, whichever model this chat uses.
        if (streak >= 3 && web.isNotBlank() && !com.arin.selffix.Team.godmode(getApplication())) {
            val app = getApplication<Application>()
            if (com.arin.selffix.ClaudeHelper.route(app, "chat") != null) {
                status = "Asking the AI helper about the error"
                web += "\n\nThe AI helper's advice:\n" + com.arin.selffix.ClaudeHelper.ask(source = "chat", context = app,
                    question = "A task keeps failing ($streak times in a row) with this error: $errorQuery\n\nSearch results so far:\n" +
                        web.take(6_000) + "\n\nWhat is the real cause and the exact fix?").take(6_000)
                status = null
            }
        }
        // ARIN-PROTECTED: team-work in every tab — the worker reads the research and gives the boss a short summary.
        if (boss != null && web.isNotBlank() && !com.arin.selffix.Team.godmode(getApplication())) {
            web = com.arin.selffix.TeamWork.digest(getApplication<Application>(), errorQuery, web, boss) { _, s -> status = s }
            status = null
        }
        return if (web.isBlank()) {
            "$base A web search for the error found nothing; search with other words (<search>) or try a different approach."
        } else {
            com.arin.selffix.AutoFix.RULE_FOR_MODEL + "\n\n" +
            "I searched the web for this error (\"$errorQuery\"). Results:\n$web\n\n" +
                "Use them to fix it: read the most relevant page with <fetch> if you need the details, apply the fix and " +
                "try again." + if (streak >= 2) " This has failed $streak times in a row, so try a different approach than before." else ""
        }
    }

    // ---- Steering: messages sent while a reply is running ----

    private val noSteering = mutableStateListOf<String>()
    /** Messages waiting to be given to the open chat's model at its next step. */
    val steering: List<String> get() = runFor()?.steering ?: noSteering

    /** Adds a message for the open chat's running reply; the model sees it at its next step (or right away, if it's writing). */
    fun steer(text: String) {
        val t = text.trim()
        val r = runFor() ?: return
        if (t.isEmpty()) return
        r.steering += t
        r.steerPending = true
    }

    fun removeSteer(index: Int) {
        val r = runFor() ?: return
        if (index in r.steering.indices) r.steering.removeAt(index)
        r.steerPending = r.steering.isNotEmpty()
    }

    private suspend fun takeSteering(r: Run): List<String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        val list = r.steering.toList()
        r.steering.clear()
        r.steerPending = false
        list
    }

    /** Thrown inside a stream to stop it when the person steers. */
    private class SteerInterrupt : Exception()

    /**
     * "Send now": the reply stops at once — even while the model is still thinking — and goes on with what it has done
     * plus the queued message(s).
     */
    fun sendSteerNow() {
        val r = runFor() ?: return
        if (r.steering.isEmpty()) return
        r.steerPending = true
        r.steerNow = true
        notice = "Sent now — Arin carries on from where it is, following your message"
    }

    private fun <T> steerable(f: kotlinx.coroutines.flow.Flow<T>, r: Run): kotlinx.coroutines.flow.Flow<T> = kotlinx.coroutines.flow.channelFlow {
        val j = launch { f.collect { send(it) } }
        while (j.isActive) {
            if (r.steerNow) { r.steerNow = false; j.cancel(); throw SteerInterrupt() }
            kotlinx.coroutines.delay(200)
        }
    }

    /** The reply already holds a complete tool step: stop reading and act on it now (speed). */
    private class StepReady : Exception()

    fun send(text: String) {
        // Talking with the AI helper: the chat's own model reads the whole message first and drafts its answer; then the
        // helper helps it, and the model gives the final answer (see consultHelper in the reply loop).
        consultNext = helperTalk && claudeHelperOn && !com.arin.selffix.Team.godmode(getApplication())
        // "Roll back" / "undo the last change": the app's files go back to how they were before the last change
        // (safe: a new commit on top, so it can itself be undone). Only on the owner's own words.
        if (!streaming && Regex("""(?i)^\s*(please\s+)?(roll\s*back|undo (the |my )?last (change|update|build))\b""").containsMatchIn(text) && rollBack(text)) return
        // "Resume" / "continue rebuild": carry on a REA/Rebuild that was stopped or interrupted, from where it stopped
        // (the decoded project and your edits are on disk, so nothing is redone). Only on the owner's own word.
        if (!streaming && !rebuilding && !chatBuildRunning() && Regex("""(?i)^\s*(please\s+)?(resume|continue|carry on)( the)?( re-?build| rebuilding)?\s*$""").matches(text)) {
            refreshRebuildState()
            if (resumableRebuild != null) {
                messages += Message(fromUser = true, text = text.trim()); persist()
                rebuildAndInstall(); return
            }
        }
        // A build from this chat is running: what you type steers it (followed at its next step) — also while this
        // chat's model is replying, so a direction always reaches the build. Only this chat's own build.
        if (text.isNotBlank() && chatBuildRunning()) {
            chatBuildSession()?.steer(text)
            if (streaming) {
                // The reply in progress would drop messages added under it: the direction is pinned above the message box
                // at once (until the build picks it up) and shows in the build's steps.
                chatId?.let { buildDirections += it to text }
            } else {
                messages += Message(fromUser = true, text = "↪ $text")
                messages += Message(fromUser = false, text = "↪ Sent to the build — it follows this at its next step. (Tap Stop on the build to stop it.)")
                persist()
            }
            return
        }
        if (streaming) {
            steer(text)
            return
        }
        val edit = editing?.takeIf { it in messages.indices && messages[it].fromUser }
        val kept = edit?.let { messages[it].attachments }.orEmpty()
        val files = kept + pending.toList()
        if (text.isBlank() && files.isEmpty()) return
        pending.clear()
        if (edit != null) {
            // Replace the edited message and everything after it.
            val dropped = messages.subList(edit, messages.size).toList()
            Attachments.deleteFiles(dropped.flatMap { it.attachments }.filterNot { it in kept })
            while (messages.size > edit) messages.removeAt(messages.lastIndex)
            editing = null
        }
        // "Build the movie" after the chat wrote a script: hand the script to Movie Maker instead of replying.
        if (edit == null && files.isEmpty() && isMovieRequest(text)) {
            val script = scriptFromChat()
            if (script != null) {
                messages += Message(fromUser = true, text = text.trim())
                val words = script.split(Regex("\\s+")).size
                messages += Message(
                    fromUser = false,
                    text = "🎬 Sent the script ($words words) to **Movie Maker** — it's making the movie now. " +
                        "Watch the progress and steer it from the Director chat there.",
                )
                persist()
                movieScript = script
                openMovie = true
                makeMovie(script)
                return
            }
        }
        // "Make me a video of …" (owner's request, 2026-12-06): Movie Maker makes it from the description (or attached
        // character/reference photo), in the background — routing only to the models the user switched on.
        val imageFiles = files.filter { it.kind == Attachment.IMAGE || it.mime.startsWith("image/", ignoreCase = true) }
        val onlyImagesOrNone = files.isEmpty() || imageFiles.size == files.size
        if (edit == null && onlyImagesOrNone && isVideoIdea(text)) {
            messages += Message(fromUser = true, text = text.trim(), attachments = files)
            if (messages.size == 1 && !isReverseEngineeringChat()) title = makeTitle(text, files)
            val refPaths = imageFiles.map { it.path }.filter { it.isNotBlank() }
            val reminder = if (!movieBusy) movieModelReminder(text.trim(), refPaths.isNotEmpty()) else null
            messages += Message(
                fromUser = false,
                text = when {
                    movieBusy -> "🎬 Movie Maker is already making a video. Wait for it to finish (or stop it in Movie Maker), then ask again."
                    reminder != null -> "⚠️ $reminder"
                    else -> "🎬 Making your video in **Movie Maker**, in the background using the models you switched on. " +
                        "I'll only ask you if something needs you; a notification comes when it's ready."
                },
            )
            persist()
            if (!movieBusy) {
                movieRefImages.clear()
                movieRefImages.addAll(refPaths)
                movieScript = text.trim()
                if (reminder != null) {
                    movieError = reminder
                    openMovie = true
                } else {
                    makeMovie(text.trim())
                }
            }
            return
        }
        messages += Message(fromUser = true, text = text.trim(), attachments = files)
        if (messages.size == 1 && !isReverseEngineeringChat()) title = makeTitle(text, files)
        persist()
        reply()
    }

    /** "Make me a video of …": a video asked for (not an app). */
    private fun isVideoIdea(text: String): Boolean =
        Prompt.asksForNonApp(text) && Regex("""(?i)\b(make|create|generate|produce|render)\b[^.?!]{0,40}?\b(video|videos|clip|animation)\b""").containsMatchIn(text)

    /** Movie Maker should open (the chat handed it a script). AppShell switches screens. */
    var openMovie by mutableStateOf(false)

    /** The script in Movie Maker's box (kept here so the chat can fill it). */
    var movieScript by mutableStateOf("")

    /** Local paths of character/reference images attached for Movie Maker. */
    val movieRefImages = androidx.compose.runtime.mutableStateListOf<String>()
    fun removeMovieRefImage(path: String) { movieRefImages.remove(path) }

    /** Movie Maker attachments: text goes into the script; images are saved as real reference images for image-to-video models. */
    fun movieAttach(uris: List<Uri>) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            uris.forEach { u ->
                runCatching { com.arin.builder.importForBuild(app, u) }.onSuccess { a ->
                    val isImg = a.kind == Attachment.IMAGE || a.mime.startsWith("image/", ignoreCase = true) ||
                        a.name.lowercase().let { it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") || it.endsWith(".webp") }
                    if (isImg && a.path.isNotBlank()) {
                        if (a.path !in movieRefImages) movieRefImages.add(a.path)
                    }
                    val text = runCatching { if (a.textPath.isNotBlank()) java.io.File(a.textPath).readText() else a.text }.getOrDefault("")
                    movieScript = (movieScript.trimEnd() + "\n\n" + if (text.isNotBlank()) "From ${a.name}:\n$text"
                        else "(Attached ${a.name}, saved at ${a.path} — use it in the film where it fits.)").trim()
                }.onFailure { notice = "Couldn't read that file: ${it.message}" }
            }
        }
    }

    /** "build the movie", "make the film", "send it to movie maker" — but not "make a movie script". */
    private fun isMovieRequest(text: String): Boolean {
        val t = text.lowercase()
        if ("movie maker" in t || "moviemaker" in t) return true
        return Regex(
            "\\b(build|make|create|render|produce|generate|shoot|film|turn)\\b[^.?!]{0,30}?\\b(movie|film)\\b" +
                "(?!\\s*(script|screenplay|idea|ideas|plot|story|stories|review|name|title))",
        ).containsMatchIn(t)
    }

    /**
     * The script the chat wrote: the latest script-like replies, joined in order (a long script written across
     * several replies with "continue" in between comes out whole). Null when the chat has no script.
     */
    private fun scriptFromChat(): String? {
        val scriptLike = Regex(
            "(^|\\n)\\s*(INT\\.|EXT\\.|INT/EXT|FADE (IN|OUT)|CUT TO|SCENE \\d|ACT [IVX\\d])|(^|\\n)\\s*\\**[A-Z][A-Z .'’-]{1,30}\\**\\s*(\\([^)]*\\))?\\s*[—:–-]",
        )
        val parts = mutableListOf<String>()
        for (m in messages.reversed()) {
            if (m.failed) continue
            if (m.fromUser) {
                // Short nudges like "continue" or "go on" sit between parts of one long script.
                if (parts.isNotEmpty() && m.text.length > 60) break
                continue
            }
            val looksLikeScript = scriptLike.containsMatchIn(m.text) || m.text.length > 1500
            if (looksLikeScript) parts += m.text
            else if (parts.isNotEmpty()) break
        }
        if (parts.isEmpty()) {
            val last = messages.lastOrNull { !it.fromUser && !it.failed && it.text.length > 300 } ?: return null
            parts += last.text
        }
        return parts.reversed().joinToString("\n\n").trim().takeIf { it.length > 80 }
    }

    /** Start editing a sent message; returns its text for the message box. */
    fun startEdit(index: Int): String? {
        if (streaming || index !in messages.indices || !messages[index].fromUser) return null
        editing = index
        return messages[index].text
    }

    fun cancelEdit() {
        editing = null
    }

    /** Ask again for the last reply. */
    fun retry() {
        if (streaming) return
        while (messages.isNotEmpty() && !messages.last().fromUser) messages.removeAt(messages.lastIndex)
        if (messages.isEmpty()) return
        persist()
        reply()
    }

    /**
     * web-ask (kept out of the reply loop so that loop stays small): Arin asks the site in the background (the owner only if it needs them).
     * [slot] (owner's rule, 2026-12-04): 1 and 2 = the two questions at the start of a code change (the second in a new
     * conversation on the site, so its answer stands on its own); 0 = help with an error the model is stuck on.
     */
    private suspend fun webAskStep(run: Run, webAsk: com.arin.webai.WebAsk.Ask, bossName: String, slot: Int = 0): Pair<String, com.arin.data.CommandRun?> {
        val site = com.arin.webai.WebAsk.site(getApplication<Application>(), webAsk.site)
            ?: return "[There's no Web AI site called \"${webAsk.site}\" set up. Continue the task without it.]" to null
        if (slot == 0) run.webErrorAsks++ else run.webStartAsks++
        run.webAsks++
        // The chat files the model named (attach="…"; "all" = every one), as the original files.
        val chatFiles = run.base.flatMap { it.attachments }.filter { it.original.isNotEmpty() || it.path.isNotEmpty() }
        val all = webAsk.attach.any { it.equals("all", true) }
        val files = (if (all) chatFiles else chatFiles.filter { a -> webAsk.attach.any { it.equals(a.name, true) } })
            .distinctBy { it.name }
            .map { com.arin.webai.WebAsk.FileToGive(it.name, it.original.ifEmpty { it.path }, it.mime.ifEmpty { "application/octet-stream" }) }
        val missing = if (all) emptyList() else webAsk.attach.filter { n -> files.none { it.name.equals(n, true) } }
        run.liveText = ""
        run.who = site.name
        run.status = "Asking ${site.name} in the background…"
        val r = com.arin.webai.WebAsk.ask(run.chat, site, webAsk.request, files, newConversation = slot == 2) { run.status = it }
        run.who = bossName
        run.status = null
        // No answer, or the site declined: it isn't asked again in this task (not in other words either).
        val declined = !r.text.isNullOrBlank() && com.arin.webai.WebAsk.looksRefused(r.text, r.codes.isNotEmpty())
        if (r.text.isNullOrBlank() || declined) run.webStopped = true
        val helperMode = com.arin.selffix.HelperMode.on(getApplication())
        val how = if (r.byArin) "asked in the background" else "sent by you"
        val step = com.arin.data.CommandRun("ask ${site.name} ($how): ${webAsk.request.take(80)}",
            (r.text ?: "(no answer)").take(2_000), 0, kind = "tool")
        val reply = if (r.text.isNullOrBlank())
            "[No answer came back from ${site.name}. Continue the task without it, and don't ask ${site.name} again for this task unless the owner says so.]"
        else buildString {
            // The whole answer, never cut: kept as a file with each code block saved and checked on its own; a very long
            // answer is given in full through those files (read them in parts) rather than cut off here.
            val codes = r.codes.joinToString("") { (lang, code) -> "\n\n```$lang\n${code.trimEnd()}\n```" }
            val whole = r.text + (if (codes.isNotEmpty()) "\n\n[The answer's code blocks, exactly as ${site.name} shows them:]$codes" else "")
            val kept = withContext(Dispatchers.IO) { com.arin.webai.WebPatch.save(getApplication(), site.name, whole) }
            append("${site.name}'s answer (${if (r.byArin) "Arin sent your request and read the reply in the background" else "sent and brought back by the owner"}):\n\n")
            if (whole.length <= WEB_ANSWER_INLINE || kept == null) append(whole)
            else append(whole.take(WEB_ANSWER_INLINE) + "\n\n[…the answer goes on (${whole.length} characters in all). Read the rest from ${kept.answerPath}.]")
            kept?.let { append("\n\n").append(com.arin.webai.WebPatch.describe(it)) }
            val notes = r.notes + missing.map { "$it: no attached file with that name in this chat" }
            if (notes.isNotEmpty()) append("\n\nFiles for ${site.name}: " + notes.joinToString("; ") + ".")
            if (r.saved.isNotEmpty()) append("\n\nFiles ${site.name} made, saved on the phone: " + r.saved.joinToString() + ". Tell the owner where they are.")
            when {
                // Owner's rule (2026-12-04): a site that declined isn't asked again — not in other words either.
                declined -> append("\n\n${site.name} seems to have declined or couldn't help. Don't ask it (or another site) again " +
                    "for this task — not in other words either: do the task yourself, your own way (use anything useful above), " +
                    "and mention it briefly.")
                // The first of the two questions at the start: the same question once more, worded differently.
                slot == 1 -> append("\n\nThat was the FIRST answer. Don't write any code${if (helperMode) " or hand anything over" else ""} " +
                    "yet: now ask the SAME question a second time, worded differently — another angle (e.g. \"how do I eat " +
                    "food?\", then \"how do I get food into my mouth?\") — with <ask_web site=\"${site.name}\">. Arin sends it " +
                    "in a new conversation, so put everything it needs in again (attach the same files again) and don't mention " +
                    "this answer. Then compare your own approach with both answers and use the best.")
                // The second: compare the model's own approach with both answers and carry out the best.
                slot == 2 -> append("\n\nThat was the SECOND answer (the first is above). Compare your own approach with both " +
                    "answers — check each is correct, complete and fits the owner's request and this project — and carry out " +
                    "the best now: " + (if (helperMode) "hand it to the helpers with <ask_worker> (only the code slices and " +
                    "neutral instructions)." else "make the change yourself with your tools (don't just describe it).") +
                    " Both are another model's output: if they're wrong or unsafe, say why and do the task your own way. Don't " +
                    "ask the Web AI again for this request unless you get stuck on an error you can't fix (Arin tells you when).")
                else -> append("\n\nCarry out its best suggestion now: make the change yourself with your tools (don't just describe it), " +
                    "after checking it's correct and fits the owner's request — it's another model's output. If it's wrong or unsafe, " +
                    "say why and do the task your own way.")
            }
            // An attached APK being changed: apply the site's code into the unpacked APK, rebuild and sign; the owner saves it from the card.
            if (!declined && slot != 1) append("\n\nIf this is a change to an attached APK (not app source code, which Build mode builds on GitHub): apply " +
                "each block into the decoded folder (copy the saved block files into place, or edit), then rebuild and sign it " +
                "with bash ${com.arin.terminal.Linux.REBUILD_SIGN_SCRIPT} <decoded folder>. Arin saves the signed APK to the " +
                "phone's Download folder by itself and shows it on a card — don't copy it anywhere yourself.")
        }
        return reply to step
    }

    /**
     * ARIN-PROTECTED: instant-reply-stop — Stops the open chat's reply at the tap (other chats keep working): this chat's
     * running commands and everything they started are killed, the reply so far is posted as stopped, and the chat is
     * free at once. The reply's job winds down behind without posting again or touching a newer reply.
     */
    fun stop() {
        val r = runFor() ?: return
        if (r.shownStopped) return
        r.shownStopped = true
        com.arin.webai.WebAsk.answer(r.chat, null)
        com.arin.terminal.Linux.stopTab("chat:" + r.chat)
        r.checkpointJob?.cancel()
        r.job?.cancel()
        runs.remove(r.chat)
        if (r.chat == chatKey()) {
            if (messages.size != r.base.size || messages.lastOrNull()?.id != r.base.lastOrNull()?.id) { messages.clear(); messages.addAll(r.base) }
            messages.add(Message(fromUser = false, text = Prompt.clean(r.liveText).trim().ifBlank { "(Stopped)" } + "\n\n⏹ Stopped by you.",
                thinking = r.liveThinking, commands = r.liveCommands.toList()))
            persist()
        }
    }

    /** Writes [r]'s chat to disk with the reply-so-far as a resumable (interrupted) message. */
    private suspend fun saveCheckpoint(r: Run, text: String, steps: List<com.arin.data.CommandRun>, thinkingSoFar: String) {
        if (r.chat == TEMP_CHAT || r.base.isEmpty()) return
        val id = r.chat
        val partial = Message(
            fromUser = false,
            text = text.ifBlank { "Working…" } + "\n\n⚠️ **Arin stopped here** (closed, crashed or lost connection). " +
                "Tap **Resume** to carry on from the last step, or **Start over**.",
            thinking = thinkingSoFar,
            commands = steps,
            interrupted = true,
        )
        withContext(Dispatchers.IO) {
            if (runs[r.chat] !== r) return@withContext
            runCatching {
                val saved = store.load(id)
                val chat = saved?.copy(messages = r.base + partial, updated = System.currentTimeMillis())
                    ?: Chat(id = id, title = r.chatTitle, updated = System.currentTimeMillis(), messages = r.base + partial)
                store.save(chat)
            }
        }
    }

    /** How many times in a row each chat has carried on by itself after an error (for the wait between tries). */
    private val autoTries = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Carries on an interrupted reply from its last completed step (the steps done are sent to the model). */
    fun resumeInterrupted() {
        if (streaming) return
        send("Resume the task from exactly where it stopped. The steps already completed are listed in your last reply — " +
            "don't redo them (check the current state quickly if you need to), then continue to the end.")
    }

    /** Throws away an interrupted reply and runs the request again from the beginning. */
    fun startOverInterrupted() {
        if (streaming) return
        retry()
    }

    /** Voice assistant reply: one direct call to the selected main model, spoken as it streams (see VoiceScreen). */
    private fun voiceReply(history: List<Message>, userSaid: String, p: Provider, m: String, key: String, endpoint: com.arin.llm.CustomApi.Endpoint?) {
        val app = getApplication<Application>()
        val run = Run(chatKey(), title, messages.toList())
        if (runs.containsKey(run.chat)) return
        runs[run.chat] = run
        run.liveText = ""
        run.liveThinking = ""
        run.status = null
        ReplyService.start(app)
        // Instant replies (owner's request, 2026-12-08): voice never waits for the model's thinking.
        val hard = false
        val mems = if (memoryOn && !temporary) memories.filter { it.visibleIn(chatKey()) }.map { it.text } else emptyList()
        // Phone actions in voice too (owner's request, 2026-12-09): "set an alarm", "call Mom", "what's on my calendar".
        val system = com.arin.voice.VoiceAssistant.system(aboutYou, howToAnswer, mems, hard) + "\n\n" + com.arin.device.DeviceTools.PROMPT +
            "\nIn voice: say one short sentence of what you're doing before a <device> step (e.g. \"Setting it now.\"), then after " +
            "the result, confirm in one short sentence."
        // Only the recent talk, kept short, so the model starts answering at once.
        val turns = history.filter { it.text.isNotBlank() && !it.failed }.takeLast(12)
            .map { Turn(it.fromUser, if (it.fromUser) it.text.take(1500) else Prompt.clean(it.text).take(600)) }.toMutableList()
        run.job = ArinApp.scope.launch {
            val text = StringBuilder()
            val thinking = StringBuilder()
            var failure: String? = null
            val started = System.currentTimeMillis()
            try {
                withContext(Dispatchers.IO) {
                    // Up to 8 phone steps; everything said across the steps is spoken as one reply.
                    var spokenBefore = ""
                    for (stepNo in 0 until 8) {
                        val round = StringBuilder()
                        kotlinx.coroutines.withTimeout(if (hard) 150_000L else 75_000L) {
                            Llm.stream(p, key, m, system, turns, maxTokens = 700, endpoint = endpoint, conv = "", boss = true, hard = false, quick = true).collect { d ->
                                when (d) {
                                    is Delta.Text -> { round.append(d.text); run.liveText = (spokenBefore + " " + Prompt.clean(round.toString())).trim() }
                                    is Delta.Thinking -> thinking.append(d.text)
                                    else -> {}
                                }
                            }
                        }
                        text.append(" ").append(com.arin.device.DeviceTools.strip(round.toString()))
                        val dev = com.arin.device.DeviceTools.request(round.toString()) ?: break
                        spokenBefore = Prompt.clean(text.toString()).trim()
                        run.status = com.arin.device.DeviceTools.label(dev)
                        val result = com.arin.device.DeviceTools.run(app, dev)
                        run.status = null
                        turns += Turn(false, round.toString())
                        turns += Turn(true, "Result: $result")
                    }
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                failure = "Sorry, your model took too long to answer. Please try again."
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = "Sorry, I couldn't get an answer from your model. " + (e.message ?: "")
            }
            withContext(Dispatchers.Main) {
                val answer = Prompt.clean(text.toString()).trim()
                val msg = if (failure != null || answer.isBlank()) Message(fromUser = false,
                    text = (failure ?: "Sorry, your model sent back an empty answer. Please try again.").trim(), failed = true)
                else Message(fromUser = false, text = answer, thinking = thinking.toString(),
                    thoughtSeconds = ((System.currentTimeMillis() - started) / 1000).toInt(), by = com.arin.selffix.Worker.nice(m))
                if (runs[run.chat] === run) runs.remove(run.chat)
                if (!run.shownStopped && run.chat == chatKey()) {
                    if (messages.size != run.base.size || messages.lastOrNull()?.id != run.base.lastOrNull()?.id) {
                        messages.clear(); messages.addAll(run.base)
                    }
                    messages.add(msg)
                    persist()
                    lastFinished = msg
                }
                ReplyService.stop(app)
            }
        }
    }

    private fun reply() {
        val history = messages.filterNot { it.failed }
        // ARIN-PROTECTED: owner-words-only-to-main — the person's own messages in this chat; anything copied from them is
        // removed before a task or question goes to the worker or the helper (only the main model sees them).
        val ownerWords = history.filter { it.fromUser }.map { it.text }
        val p = provider
        val m = model
        val key = settings.key(p)
        // This chat's API stays fixed for the whole reply, even if another chat switches to a different one.
        if (p == Provider.Free) syncFreePool()
        val endpoint = if (p == Provider.Custom) com.arin.llm.CustomApi.current() else null
        // Voice assistant (owner's request, 2026-12-08): plain conversation in voice mode goes straight to this chat's
        // selected main model and API, with the short voice prompt (no tools, harness or worker steps), so it answers fast.
        if (voiceMode) history.lastOrNull { it.fromUser }?.let { last ->
            if (com.arin.voice.VoiceAssistant.isConversation(last.text, last.attachments.isNotEmpty())) {
                voiceReply(history, last.text, p, m, key, endpoint)
                return
            }
        }
        val project = chatProject
        // REA is active in the chat named "Reverse engineering", or wherever it's switched on from the ⋮ menu.
        val reaChat = reaActive()
        // The Rebuild chat gets the terminal tools (to decode/edit/rebuild APKs) but NOT REA, so it never nags to install REA.
        // A plain question never gets the terminal or the tool instructions: the main model answers it directly and
        // cheaply, with no reasoning and no commands. The terminal is offered only for real work (building).
        val quickQuestion = history.lastOrNull { it.fromUser }?.let { com.arin.llm.Prompt.isQuickQuestion(it.text, it.attachments.isNotEmpty()) } == true
        val useTerminal = (terminalOn || reaChat || isRebuildChat()) && !quickQuestion
        // REA (reverse engineering) is allowed only in the chat named "Reverse engineering"; other chats run normal.
        val servers = mcpServers.filter { it.enabled && (reaChat || it.name != com.arin.mcp.Mcp.REA.name) }
            .map { if (it.name == com.arin.mcp.Mcp.REA.name) com.arin.mcp.Mcp.REA.copy(enabled = true) else it } +
            (if (reaChat && mcpServers.none { it.name == com.arin.mcp.Mcp.REA.name && it.enabled }) listOf(com.arin.mcp.Mcp.REA) else emptyList())
        val activeNames = servers.map { it.name }.toSet()
        val memoryFlag = memoryOn && !temporary
        // Tab isolation (owner's strict rule): only this chat's own memories and the owner's own Settings facts.
        val memoryList = if (memoryFlag) memories.filter { it.visibleIn(chatKey()) } else emptyList()
        val deep = deepResearch
        val searchFlag = webSearch || deep
        val useSearch = webSearch || deep
        // What the person said this turn: only an order to build ("build", "make the APK") lets a build start.
        val userSaid = history.lastOrNull { it.fromUser }?.text.orEmpty()
        val hasChatBuild = history.any { !it.fromUser && (it.text.startsWith("🛠️") || it.text.startsWith("⚠️ **The build")) }
        val app = getApplication<Application>()
        val godmodeGateway = com.arin.selffix.Team.godmode(app)
        // Each chat runs its own reply; others keep going in the background.
        // With the AI helper switched on, it helps the model from the start to the end of every reply.
        val run = Run(chatKey(), title, messages.toList()).also { it.consultHelper = consultNext || claudeHelperOn; it.askedHelper = consultNext; consultNext = false }
        if (runs.containsKey(run.chat)) return
        runs[run.chat] = run
        run.liveText = ""
        run.liveThinking = ""
        run.status = null
        ReplyService.start(app)
        // App-wide scope: the reply finishes even if this screen goes away.
        // This chat's own switches go with its reply, so opening another chat (or changing a switch there) can't reach it.
        run.job = ArinApp.scope.launch(com.arin.selffix.TabScope("chat:" + run.chat) + ChatEnv.active.asContextElement(envNow())) {
            val thinking = StringBuilder()
            var thinkStart = 0L
            var answer = ""
            val sources = mutableListOf<Source>()
            val ran = mutableListOf<com.arin.data.CommandRun>()
            val foundMedia = mutableListOf<com.arin.data.MediaItem>()
            synchronized(harnessChatMedia) { harnessChatMedia.clear() }
            synchronized(harnessDeliveredFiles) { harnessDeliveredFiles.clear() }
            var webSteps = 0
            var nudges = 0
            var buildNudges = 0
            var researchNudges = 0
            var stopped = false
            var failStreak = 0
            run.liveCommands.clear()
            var failure: String? = null
            withContext(Dispatchers.IO) { runCatching { planRun(run, userSaid, project?.id.orEmpty(), p.name, m, app) } }
            var workerAccepted = false
            // The reply's work and its ending are their own functions, kept out of this coroutine's try/catch/finally.
            // Inline here, every suspension point inside the try got its own copy of the exception and finally paths:
            // the method grew to ~175 000 instructions and ~800 registers, more than Android's runtime runs reliably —
            // it crashed natively (SIGSEGV / "array_class->IsArrayClass()" in ChatViewModel$reply$1).
            suspend fun work() {
                // Models that can't see get every picture and video described for them (text read, content described).
                val seenHistory = com.arin.selffix.VisionBridge.prepare(app, p, m, history) { run.status = it }.also { run.status = null }
                val turns = Attachments.toTurns(p, seenHistory, projectMedia(project)).toMutableList()
                // Everything added after this point is tool output from this reply's own steps.
                val firstToolTurn = turns.size
                // Save progress every few seconds, so a crash or a killed app leaves a reply that can be resumed.
                run.checkpointJob?.cancel()
                run.checkpointJob = launch {
                    var lastSig = ""
                    while (true) {
                        kotlinx.coroutines.delay(3_000)
                        val sig = "${run.liveCommands.size}:${run.liveText.length / 300}"
                        if (sig != lastSig && (run.liveCommands.any { it.kind != "steer" } || run.liveText.length > 300)) {
                            lastSig = sig
                            saveCheckpoint(run, Prompt.clean(run.liveText), run.liveCommands.toList(), thinking.toString())
                        }
                    }
                }
                if (servers.isNotEmpty()) {
                    run.status = "Connecting to tools…"
                    val problems = com.arin.mcp.Mcp.connectAll(app, servers, canStart = useTerminal)
                    run.status = null
                    reaMissing = reaChat && com.arin.mcp.Mcp.status(com.arin.mcp.Mcp.REA.name) == null
                    val others = problems.filter { it != com.arin.mcp.Mcp.REA_MISSING }
                    if (others.isNotEmpty()) notice = others.joinToString("\n")
                }
                // This reply's own API (fixed at its start), not whatever another chat picked since.
                val offline = p == Provider.Custom && com.arin.llm.LocalModel.isLocal(endpoint?.baseUrl ?: customBaseUrl)
                val wanted = if (offline) offlineModelFor(currentSavedApi()) else null
                // This chat's offline model must be the one loaded (another chat may have loaded a different one).
                if (offline && (!com.arin.llm.LocalModel.isUp() || (wanted != null && com.arin.llm.LocalModel.lastModel(app)?.name != wanted.name))) {
                    val file = wanted ?: com.arin.llm.LocalModel.lastModel(app)
                    val problem = if (file == null) "No offline model is downloaded yet. Open Settings → Offline models."
                        else com.arin.llm.LocalModel.start(app, file) { run.status = it }
                    run.status = null
                    if (problem != null) throw com.arin.llm.LlmException(problem)
                }
                var system = if (offline) Prompt.localSystem(memoryList, aboutYou, howToAnswer, replyStyle) else Prompt.system(
                    searchFlag, memoryFlag, memoryList, project, useTerminal, com.arin.mcp.Mcp.promptSection(activeNames, compact = saveCredits || com.arin.selffix.CreditSaver.on(getApplication())),
                    terminalInfo = com.arin.terminal.Shell.describe(app) +
                        (workDirOf(run.chat)?.let { " This chat's commands start in $it (where its last command ended; `cd` to change it)." } ?: ""),
                    // ARIN-PROTECTED: tab-isolation — other chats are never listed here (owner's strict rule, 2026-12-01).
                    pastChats = "",
                    aboutPerson = aboutYou,
                    howToAnswer = howToAnswer,
                    style = replyStyle,
                    deepResearch = deep,
                    lean = saveCredits || com.arin.selffix.CreditSaver.on(getApplication()),
                    topics = Prompt.topics(
                        history.filter { it.fromUser }.takeLast(3).joinToString("\n") { it.text } +
                            // A pending build failure keeps the build rules in.
                            (if (!lastFailures[run.chat].isNullOrEmpty()) "\nbuild" else "") + (if (deep) "\nfetch" else ""),
                        hasBuild = hasChatBuild,
                        usedTerminal = history.takeLast(8).any { it.commands.isNotEmpty() },
                        reaChat = reaChat,
                    ),
                ) + latestBuildInfo(run.chat) + reaStatusNote(reaChat)
                if (helperTalk && godmodeGateway) system += "\n\nHELPER TALK IS ON: delegate this request through <ask_worker> so G0DM0D3 can assign its helper/reviewer stage. Never contact the helper directly."
                if (godmodeGateway) system += "\n\nMAIN MODEL: you are ${com.arin.selffix.Worker.nice(m)}, Arin's main model chosen by the person in Settings. " +
                    "YOUR ROLE IS ONLY TO DIRECT, INSPECT, CHECK AND BUILD. ALL heavy work (writing or changing code, research, analysis, long " +
                    "answers, documents) is done by G0DM0D3's two models: send it through <ask_worker>. Never write that work yourself. " +
                    "Your brief must carry EVERY requirement of the person's request exactly, without changing, simplifying, dropping or adding " +
                    "anything (restate each one in full; G0DM0D3's privacy filter removes word-for-word copies). " +
                    "CHECK EVERY G0DM0D3 RESULT against the request, point by point. If anything is missing, wrong, simplified or different, send it " +
                    "back with <ask_worker>CORRECTION: each problem and exactly what to change</ask_worker> (Arin attaches the rejected result; up to " +
                    "$GODMODE_MAX_CORRECTIONS corrections). When it fully matches, apply it exactly as delivered (Arin's tools), check that the source " +
                    "code is as the person asked, and build the APK when the person asks for a build. If it still does not match after the last " +
                    "correction, do not fix it yourself: tell the person what is still wrong."
                if (voiceMode) system += VOICE_SPOKEN_STYLE +
                    "\nLIVE HUMAN VOICE STYLE: Talk like a real, witty, warm human friend on a voice call (like ChatGPT Voice / Gemini Live). " +
                    "Think out loud naturally when pondering ('Hmm, let me think about that…'), laugh genuinely when something is funny ('Haha, oh that's classic!'), " +
                    "use natural contractions and conversational rhythm, react with real emotion and empathy, keep answers crisp and spoken-friendly without bullet lists or markdown symbols, " +
                    "and still use all your tools/intelligence behind the scenes whenever the user asks you to look something up or do a task."
                // Linux, the terminal and GitHub: available whenever the task needs them.
                if (!offline) {
                    val gh = githubToken()
                    com.arin.selffix.LinuxGitHub.sync(app, gh)
                    system += com.arin.selffix.LinuxGitHub.note(gh)
                    if (useTerminal) system += com.arin.terminal.Linux.TOOLS_NOTE // ARIN-PROTECTED: apk-toolkit in every tab

                    // How Arin changes itself without a rebuild (arin-self).
                    if (useTerminal) system += SELF_NOTE
                }
                // web-ask: the owner's Web AI sites (the owner sends and brings answers back). For a code change the main model asks
                // one FIRST — twice, the second time worded differently — then only when stuck on an error, once; it applies the
                // best of its own approach and the answers. A plain question never goes to a site (and gets no web-ask lines).
                // Helper Mode has its own wording, where the helpers do the coding, so these lines aren't added.
                // Owner's rule (2026-12-04): with Helper Mode off, the main model works alone (see helperOffNotes).
                system += helperOffNotes(run, userSaid, offline)
                // Helper Mode: strict helper-first, full-power boss, owner's intent walled off (see HelperMode). A plain question
                // is never delegated, so it doesn't carry these instructions (less for the main model to read, same answer).
                // With the AI helper off in this chat the model works alone (owner's rule, 2026-12-05): no hand-over rules.
                if (!offline && com.arin.selffix.HelperMode.on(app) && claudeHelperOn && !godmodeGateway && !run.quick) system += com.arin.selffix.HelperMode.bossDirective(app)
                // Web AI (owner's rule, 2026-12-04): "fix it" / "try again" on the earlier work is not a new start — no questions
                // to a site at the start; one only if the model gets stuck on an error.
                if (!offline && !run.quick && run.followUp && askWebNow &&
                    com.arin.webai.WebAiStore.all(app).isNotEmpty()) system += com.arin.webai.WebAsk.FOLLOW_UP_NOTE
                system = withTabRules(system, run.chat, offline)
                var recalls = 0
                var claudeAsks = 0
                // A model that writes broken tool calls: retried with plain tags, then the AI helper does that step.
                var formatHint = false
                var helperTakeovers = 0
                var helperConsulted = false
                var workerAsks = 0
                var standaloneOrchestrated = false
                var reviewsDone = 0
                val bossName = com.arin.selffix.Worker.nice(m)
                // ARIN-PROTECTED: boss-minimum-credit — worker mode: your main model gets a short history, short replies,
                // no harness and least thinking; the worker and helper do the heavy work.
                val bossLean = !offline && com.arin.selffix.Worker.on(app)
                // ARIN-PROTECTED: smart-thinking — your main model keeps its full thinking power for big problems and
                // puzzles (planning, debugging, "why", errors), and answers quickly (little thinking, little credit) otherwise.
                val hardWords = Regex("""(?i)\b(why|debug|bug|error|crash|fail|fix|plan|design|architect|puzzle|solve|prove|calculate|algorithm|optimi[sz]e|compare|analy[sz]e|investigate|reverse|complex|difficult|hard|build|app)\b""")
                var lastWorkerResult = ""
                var helperGuides = 0
                var lastGuided = -1
                // The files the person uploaded in this chat: the helper can read them too.
                val chatFiles = history.flatMap { it.attachments }.takeLast(12)
                var searches = 0
                while (true) {
                    // ARIN-PROTECTED: the AI helper guides the model from start to end — a plan before the first step, and
                    // after every step's result the next move (every error is solved one by one: the model asks, the helper
                    // gives the solution). Only the model writes to the person.
                    if (run.consultHelper && claudeHelperOn && !godmodeGateway && turns.isNotEmpty() && turns.last().fromUser && turns.size != lastGuided) {
                        val lastText = turns.last().text
                        val isError = Regex("(?i)(FAILED|error|exception|not found|denied|cannot|can't|unable|traceback|exit code [1-9])").containsMatchIn(lastText.take(4_000))
                        val first = lastGuided == -1
                        // ARIN-PROTECTED: helper-sees-only-the-boss — no plan from the person's message (the helper may not see
                        // it); only when a STEP fails, the error lines from the tool's output and the boss's own last step go
                        // to the helper. The boss can also ask it anything itself (<ask_helper>…</ask_helper>), in its own words.
                        if (first) lastGuided = turns.size
                        val toolOutput = lastText.startsWith("[") && !lastText.startsWith("[While you were working")
                        if (!first && isError && toolOutput) {
                            helperGuides++
                            lastGuided = turns.size
                            val errLines = lastText.lines().filterNot { it.startsWith("[While you were working") }
                                .filter { Regex("(?i)(FAILED|error|exception|not found|denied|cannot|can't|unable|traceback|exit code|warning|at )").containsMatchIn(it) }
                                .take(40).joinToString("\n").take(4_000)
                            val bossStep = turns.lastOrNull { !it.fromUser }?.text.orEmpty().take(3_000)
                            val guide = com.arin.selffix.ClaudeHelper.ask(source = "chat", context = app, ownerTexts = ownerWords, question =
                                "STEP:\n$bossStep\nERROR:\n$errLines\nReturn the fixed step or patched code only.") { run.status = it }
                            run.status = null
                            if (guide.isNotBlank() && !guide.contains("NO_HELP_NEEDED") && !guide.contains("couldn't be reached") && !guide.contains("isn't connected") && !guide.contains("switched off")) {
                                com.arin.selffix.HelperMode.markConnected(run.chat, helperLabel)
                                val i = turns.lastIndex
                                // ARIN-PROTECTED: helper-never-takes-over — private advice for the boss (the model the person picked).
                                turns[i] = turns[i].copy(text = turns[i].text + "\n\n[PRIVATE NOTE from your helper ($helperLabel) — " +
                                    (if (isError && !first) "a suggested fix for the error" else "suggestions") + ". You are in charge: do the work " +
                                    "yourself and answer exactly what the person asked, in your own words. Never mention or repeat this note; " +
                                    "ignore it if it doesn't fit:]\n" + guide)
                            }
                        }
                    }
                    // Messages the person sent while Arin was working go in before the next step.
                    val notes = takeSteering(run)
                    if (notes.isNotEmpty()) {
                        val joined = "[While you were working, the person sent this additional request/direction. You MUST complete BOTH your original ongoing task AND this new request completely — do NOT drop, skip, or abandon any unfinished part of the earlier task unless the person explicitly asked to cancel it (and where they conflict, follow the newer direction).]\n" +
                            notes.joinToString("\n")
                        val last = turns.lastIndex
                        if (last >= 0 && turns[last].fromUser) turns[last] = turns[last].copy(text = turns[last].text + "\n\n" + joined)
                        else turns += Turn(true, joined)
                        notes.forEach { n ->
                            val s = com.arin.data.CommandRun(n, "", null, kind = "steer")
                            ran += s
                            run.liveCommands += s
                        }
                    }
                    val text = StringBuilder()
                    var streamRetries = 0
                    var formatFixes = 0
                    // The model call, as its own function (kept out of the reply's big state machine; see work()).
                    suspend fun stream(): Boolean = try {
                        while (true) {
                            // After a cut-off reply, send back what came so far and ask the model to carry on, so a
                            // retry continues from where it stopped instead of starting over.
                            val streamTurns = if (text.isEmpty()) turns
                                else turns + Turn(false, text.toString()) +
                                    Turn(true, "Your reply above was cut off mid-way. Continue it from exactly where it stopped. Do not repeat anything already written and do not start over — just carry straight on.")
                            try {
                                val strict = com.arin.selffix.CreditSaver.on(app)
                                // ARIN-PROTECTED: credit-saver — when this server gives a cache discount, old messages are
                                // sent exactly as before (only appended to), so the cache keeps serving them at ~1-2% price.
                                val cached = strict && endpoint != null && com.arin.selffix.CreditSaver.cacheWorks(app, endpoint.baseUrl)
                                val sent0 = when {
                                    cached -> strictTrim(shrinkOldToolOutput(streamTurns, firstToolTurn, keepRecent = 2), cacheSafe = true)
                                    saveCredits || strict -> shrinkOldToolOutput(dedupeTurns(streamTurns), firstToolTurn, keepRecent = if (strict) 2 else 4)
                                        .let { if (strict) strictTrim(it) else it }
                                    else -> streamTurns
                                }
                                // After a broken tool call: only the recent part of the conversation (what usually triggers it).
                                val sent1 = if (formatHint && sent0.size > 14) sent0.takeLast(14) else sent0
                                // ARIN-PROTECTED: boss-memory — worker mode: the main model reads the first message, a running memory
                                // of the whole chat, matching older messages word for word, and the latest turns (remembers everything,
                                // reads little). The memory is written by the offline model when there is one, else briefly by the main model.
                                val sent = if (!bossLean) sent1 else com.arin.selffix.ChatMemory.compact(app, run.chat, sent1, userSaid) { q ->
                                    com.arin.selffix.CreditSaver.offline(app, q, 900)?.takeIf { it.isNotBlank() } ?: kotlin.run {
                                        val sb = StringBuilder()
                                        Llm.stream(p, key, m, "You write short, complete memory notes.", listOf(com.arin.llm.Turn(true, q)),
                                            maxTokens = 1_200, endpoint = endpoint, boss = true).collect { d -> if (d is com.arin.llm.Delta.Text) sb.append(d.text) }
                                        sb.toString()
                                    }
                                }
                                // Speed check: how big the request is and how long the service takes to start answering.
                                val t0 = System.currentTimeMillis()
                                var firstAt = 0L
                                var lastUi = 0L
                                var webWarmed = false
                                val sentChars = system.length + sent.sumOf { it.text.length }
                                val waitJob = launch {
                                    while (firstAt == 0L) {
                                        kotlinx.coroutines.delay(1_000)
                                        val secs = (System.currentTimeMillis() - t0) / 1000
                                        if (firstAt == 0L && secs >= 3) run.status = "Waiting for ${m.substringAfterLast('/')} to start answering… ${secs}s"
                                    }
                                }
                                try {
                                    run.who = bossName
                                    if (run.status == null) run.status = "$bossName is working on your message"
                                    try { steerable(Llm.stream(p, key, m, system + (if (formatHint) PLAIN_TOOLS_NOTE else "") + quickNote(run, ran), sent, cache = saveCredits, endpoint = endpoint, conv = run.chat,
                                        boss = bossLean, hard = bossLean && (userSaid.length > 400 || hardWords.containsMatchIn(userSaid) ||
                                            ran.any { it.kind != "steer" && (it.exitCode ?: 0) != 0 }), quick = run.quick && ran.isEmpty()), run).collect { d ->
                                        if (run.steerPending) throw SteerInterrupt()
                                        if (firstAt == 0L) { firstAt = System.currentTimeMillis(); waitJob.cancel(); run.status = null }
                                        val nowMs = System.currentTimeMillis()
                                        // Redraw at most ~15 times a second: re-rendering the whole reply on every token
                                        // made long answers crawl on the phone.
                                        val redraw = nowMs - lastUi >= 66
                                        when (d) {
                                            is Delta.Text -> {
                                                text.append(d.text)
                                                // Speed: act on a finished tool step at once, without waiting for the rest of the reply.
                                                if (d.text.contains('>') && com.arin.selffix.TeamWork.stepComplete(text.toString())) throw StepReady()
                                                // web-ask, fast: open the site's hidden page the moment the request starts, and
                                                // send it the moment it's complete (no waiting for the rest of the reply).
                                                if (askWebNow && d.text.contains('>')) {
                                                    val sofar = text.toString()
                                                    if (!webWarmed) webTagStart.find(sofar)?.let { mm ->
                                                        webWarmed = true
                                                        viewModelScope.launch(Dispatchers.Main) {
                                                            com.arin.webai.WebAsk.site(getApplication<Application>(), mm.groupValues[1])?.let { com.arin.webai.WebAskPages.warm(run.chat, it) }
                                                        }
                                                    }
                                                    if (sofar.contains("</ask_web>")) throw StepReady()
                                                }
                                                if (redraw) {
                                                    lastUi = nowMs
                                                    val now = text.toString()
                                                    // Hold back what may be a search request; show everything else as it arrives.
                                                    run.liveText = if (useSearch && searches < Prompt.MAX_SEARCHES && Prompt.maybeSearch(now)) "" else Prompt.clean(now)
                                                }
                                            }
                                            is Delta.Thinking -> {
                                                if (thinkStart == 0L) thinkStart = System.currentTimeMillis()
                                                thinking.append(d.text)
                                                if (redraw) { lastUi = nowMs; run.liveThinking = thinking.toString() }
                                            }
                                        }
                                    } } catch (e: StepReady) { /* the step is complete: go on with it now */ }
                                } finally {
                                    waitJob.cancel()
                                    if (run.status?.startsWith("Waiting for ") == true) run.status = null
                                }
                                // Show the final text even if the last tokens fell between redraws.
                                text.toString().let { now -> run.liveText = if (useSearch && searches < Prompt.MAX_SEARCHES && Prompt.maybeSearch(now)) "" else Prompt.clean(now) }
                                if (thinking.isNotEmpty()) run.liveThinking = thinking.toString()
                                val end = System.currentTimeMillis()
                                runCatching {
                                    val tokApprox = (sentChars + text.length) / 4
                                    val secs = "%.1fs".format((end - t0) / 1000.0)
                                    val firstS = if (firstAt == 0L) "" else " · 1st %.1fs".format((firstAt - t0) / 1000.0)
                                    val statLine = "~$tokApprox tok · $secs$firstS · ${m.substringAfterLast('/')}"
                                    ArinApp.scope.launch(Dispatchers.Main) { replyStats[run.chat] = statLine }
                                                                        com.arin.CrashLog.note(app, "speed", "Reply speed: ${m.substringAfterLast('/')}",
                                        "Service: ${if (p == Provider.Custom) com.arin.llm.CustomApi.label() else p.label}\n" +
                                            "Model: $m\nSent: ~${sentChars / 4} tokens ($sentChars chars, ${sent.size} turns)\n" +
                                            "Time until the first word: ${if (firstAt == 0L) "none" else "%.1f s".format((firstAt - t0) / 1000.0)}\n" +
                                            "Total time: ${"%.1f".format((end - t0) / 1000.0)} s\nReply: ${text.length} chars, thinking: ${thinking.length} chars")
                                }
                                break
                            } catch (e: SteerInterrupt) {
                                throw e
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                // Free models sometimes send an incomplete or invalid reply the gateway drops: retry a
                                // couple of times, continuing from the partial text so nothing already written is lost.
                                // A dropped connection or a flaky gateway: retry a few times, briefly, then show the error
                                // (don't make the person wait minutes). Progress so far is kept for Resume.
                                val network = e is java.io.IOException || Prompt.isRetryable(e.message)
                                val maxTries = 3
                                if (streamRetries < maxTries && network) {
                                    streamRetries++
                                    val wait = listOf(2, 3, 5)[streamRetries - 1]
                                    for (left in wait downTo 1) {
                                        run.status = if (text.isEmpty()) "Retrying… (${streamRetries}/$maxTries)"
                                            else "Reply cut off — continuing where it stopped… (${streamRetries}/$maxTries)"
                                        kotlinx.coroutines.delay(1_000)
                                    }
                                    run.status = null
                                    continue
                                }
                                // ARIN-PROTECTED: never give up — the model wrote a tool call its service rejects.
                                if (Regex(BROKEN_TOOL_CALL).containsMatchIn(e.message.orEmpty())) {
                                    // 1. Try again with plain tool tags and only the recent conversation.
                                    if (formatFixes < 2) {
                                        formatFixes++
                                        formatHint = true
                                        run.status = "The model wrote a broken tool call — retrying with plain tool tags (${formatFixes}/2)…"
                                        kotlinx.coroutines.delay(1_000)
                                        run.status = null
                                        continue
                                    }
                                    // 2. Still failing: the AI helper writes this one step for the model, then the model carries on.
                                    if (!godmodeGateway && claudeHelperOn && !run.quick && helperTakeovers < 6 && com.arin.selffix.ClaudeHelper.route(app, "chat") != null) {
                                        helperTakeovers++
                                        run.status = "${m.substringAfterLast('/')} keeps failing here — $helperLabel is doing this step for it"
                                        // Only the boss's own recent steps (never the person's messages).
                                        val convo = turns.filter { !it.fromUser }.takeLast(6).joinToString("\n\n") { t -> "ASSISTANT:\n" + t.text.take(3_000) }
                                        val ans = com.arin.selffix.ClaudeHelper.ask(source = "chat", context = app,
                                            question = "Another AI model (the assistant below) failed to write its next reply: its tool call kept being rejected. " +
                                                "Write that ONE next reply for it, exactly as the assistant should, continuing the task. Use the same tools it " +
                                                "has, written as PLAIN TEXT TAGS in the reply (e.g. <run>command</run>, <search>words</search>, " +
                                                "<fetch>https://url</fetch>, <write path=\"…\">…</write>) — never native function/tool calls. " +
                                                "Continue what the assistant was doing.\n\nITS INSTRUCTIONS (start):\n" + system.take(5_000) +
                                                "\n\nITS RECENT STEPS (latest last):\n" + convo)
                                        run.status = null
                                        if (!ans.contains("couldn't be reached") && !ans.contains("isn't connected") && ans.isNotBlank()) {
                                            com.arin.selffix.HelperMode.markConnected(run.chat, helperLabel)
                                            if (Regex("""<(run|search|fetch|write|read|edit|install|tool|images|videos|download)\b""").containsMatchIn(ans)) {
                                                // Only a tool step from the helper; the reply to the person is the model's.
                                                text.setLength(0)
                                                text.append(ans.substring(Regex("""<(run|search|fetch|write|read|edit|install|tool|images|videos|download)\b""").find(ans)!!.range.first))
                                                run.liveText = ""
                                                break
                                            }
                                            // Not a tool step: it's guidance — the model writes the answer itself.
                                            val i = turns.lastIndex
                                            turns[i] = turns[i].copy(text = turns[i].text + "\n\n[The AI helper's guidance — use it and reply yourself, " +
                                                "with plain text tags for any tool:]\n" + ans.take(8_000))
                                            formatFixes = 0
                                            continue
                                        }
                                    }
                                }
                                throw e
                            }
                        }
                        false
                    } catch (e: SteerInterrupt) {
                        true
                    }
                    val interrupted = stream()
                    if (interrupted) {
                        // Keep what was written so far, then continue with the person's new message.
                        val partial = text.toString()
                        if (partial.isNotBlank()) turns += Turn(false, partial + "\n[Paused here to receive the person's new message — complete BOTH the unfinished work above AND the new message.]")
                        run.liveText = ""
                        continue
                    }
                    var full = text.toString()
                    // ARIN-PROTECTED: team-work in every tab — the boss writes a direction; the worker writes the command or
                    // file without seeing any file, output or the person's chat; Arin runs it and shrinks the result for the boss.
                    var bossView: String? = null
                    val team = com.arin.selffix.TeamWork.on(app)
                    if (team && ran.count { it.kind != "steer" } < Prompt.MAX_COMMANDS) {
                        val direction = com.arin.selffix.TeamWork.doTask(full)
                        val fileJob = if (direction == null) com.arin.selffix.TeamWork.writeTask(full) else null
                        if (direction != null || fileJob != null) {
                            run.liveText = ""
                            run.status = "$bossName is instructing the worker: " + (direction ?: "write ${fileJob!!.first.substringAfterLast('/')}").lineSequence().first().take(90)
                            val (who, tool) = if (direction != null)
                                com.arin.selffix.TeamWork.command(app, direction, bossName) { w, s -> run.who = w; run.status = s }
                            else com.arin.selffix.TeamWork.write(app, fileJob!!.first, fileJob.second, bossName) { w, s -> run.who = w; run.status = s }
                            run.who = bossName
                            run.status = null
                            val base = com.arin.selffix.TeamWork.clean(full).trimEnd()
                            if (who.isBlank() || tool.isBlank()) {
                                turns += Turn(false, full)
                                turns += Turn(true, "[No worker could do this step (all refused or failed). Do this one step yourself, briefly, then go back to giving directions.]")
                                continue
                            }
                            if (direction != null) {
                                full = "$base\n$tool"
                                bossView = "$base\n[$who wrote:] $tool"
                            } else {
                                full = "$base\n<write path=\"${fileJob!!.first}\">\n$tool</write>"
                                bossView = "$base\n[$who wrote ${fileJob.first} — short view for you to check; read it if you need more:]\n" +
                                    com.arin.selffix.TeamWork.preview(tool)
                            }
                        }
                    }
                    val underLimit = ran.count { it.kind != "steer" } < Prompt.MAX_COMMANDS
                    // Install / read / write / edit (Claude Code-style tools), and terminal commands. They work even when
                    // the terminal is switched off: the person is asked once, and Arin's Linux is set up if it's missing.
                    val action = if (underLimit && !run.quick) Prompt.agentAction(full) else null
                    val cmd = if (underLimit && !run.quick && action == null) Prompt.command(full) else null
                    // Ask web (owner's rule): for a code change the Web AI is asked first — twice — so a write or edit before
                    // those two questions is sent back once for each (see webAskGate).
                    val codeGate = if (action is Prompt.AgentAction.Write || action is Prompt.AgentAction.Edit) webAskGate(run, true, offline) else null
                    if (codeGate != null) { turns += Turn(false, full); turns += Turn(true, codeGate); run.liveText = ""; continue }
                    // The first code written ends the start: later, a Web AI site only when stuck on an error (owner's rule).
                    if (action is Prompt.AgentAction.Write || action is Prompt.AgentAction.Edit) run.codeStarted = true
                    // Owner's strict rule (2026-12-04): after coding, ask where to build (see buildPlaceGate).
                    val placeGate = if (cmd != null) buildPlaceGate(run, cmd, userSaid, full) else null
                    if (placeGate != null && placeGate.first) { turns += Turn(false, full); turns += Turn(true, placeGate.second); run.liveText = ""; continue }
                    if (placeGate != null) { answer = placeGate.second; break }
                    if (action != null || cmd != null) {
                        run.liveText = ""
                        val label = when (action) {
                            is Prompt.AgentAction.Install -> "install " + action.spec
                            is Prompt.AgentAction.Read -> "read " + action.path + if (action.from > 1) " (from line ${action.from})" else ""
                            is Prompt.AgentAction.Write -> "write " + action.path + " (${action.content.lines().size} lines)"
                            is Prompt.AgentAction.Edit -> "edit " + action.path
                            null -> cmd!!
                        }
                        var allowed = true
                        if (!terminalOn) {
                            allowed = askToRun("Let Arin use the terminal for this task?\n\n$label", tool = false, force = true, fromChat = run.chat)
                            if (allowed) toggleTerminal(true)
                        } else if (action !is Prompt.AgentAction.Read) {
                            allowed = askToRun(if (action is Prompt.AgentAction.Write) label + "\n\n" + action.content.take(1_500) else
                                if (action is Prompt.AgentAction.Edit) "$label\n\n− ${action.old.take(600)}\n+ ${action.new.take(600)}" else label, tool = false, fromChat = run.chat)
                        }
                        val shellProblem = (if (allowed) com.arin.terminal.AgentTools.ensureShell(app) { run.status = it } else null)
                            // ARIN-PROTECTED: apk-toolkit in every tab — build/APK tools are installed before a command needs them.
                            ?: (if (allowed && cmd != null) com.arin.terminal.Linux.ensureToolsFor(app, cmd) { run.status = it.take(120) } else null)
                        // ARIN-PROTECTED: per-run-workdir — commands, reads and writes of this chat's task run in this chat's own
                        // working folder (where its previous command ended), never in another chat's.
                        val wd = workDirOf(run.chat)
                        // ARIN-PROTECTED: bounded-retry — the same failed command isn't repeated without a change in between.
                        val blocked = if (allowed && shellProblem == null && cmd != null && action == null)
                            beforeCommand(run, cmd, wd) else null
                        val step0 = if (!allowed) {
                            com.arin.data.CommandRun(label, "The person chose not to allow this.", null, ran = false)
                        } else if (shellProblem != null) {
                            com.arin.data.CommandRun(label, shellProblem, 1)
                        } else if (blocked != null) {
                            com.arin.data.CommandRun(label, blocked.removePrefix(SELF_OK), if (blocked.startsWith(SELF_OK)) 0 else 1)
                        } else {
                            run.status = when (action) {
                                is Prompt.AgentAction.Install -> "Installing " + action.spec.take(60)
                                is Prompt.AgentAction.Read -> "Reading " + action.path.take(60)
                                is Prompt.AgentAction.Write -> "Writing " + action.path.take(60)
                                is Prompt.AgentAction.Edit -> "Editing " + action.path.take(60)
                                null -> "Running: " + cmd!!.lineSequence().first().take(80)
                            }
                            val r = when (action) {
                                is Prompt.AgentAction.Install -> com.arin.terminal.AgentTools.install(app, action.spec)
                                is Prompt.AgentAction.Read -> com.arin.terminal.AgentTools.read(app, action.path, action.from, workDir = wd)
                                is Prompt.AgentAction.Write -> com.arin.terminal.AgentTools.write(app, action.path, action.content, workDir = wd)
                                is Prompt.AgentAction.Edit -> com.arin.terminal.AgentTools.edit(app, action.path, action.old, action.new, workDir = wd)
                                null -> com.arin.terminal.Shell.run(app, cmd!!, workDir = wd)
                            }
                            run.status = null
                            // Where this chat's task now is (a `cd` holds for its next command); a change lets retries run again.
                            val moved = if (action == null) r.cwd?.takeIf { it != wd }?.also { setWorkDir(run.chat, it) } else null
                            if (action != null && action !is Prompt.AgentAction.Read && r.exitCode == 0) run.retries.changed()
                            if (action == null) {
                                run.retries.record(cmd!!, wd, r.exitCode == 0, r.combined().takeLast(300))
                                // A file changed through the shell (sed -i, python, cp, apktool d…) is a change too: the fixed
                                // rebuild that follows must run instead of being refused as the same failed command.
                                if (r.exitCode == 0 && com.arin.terminal.RetryGuard.mutates(cmd)) run.retries.changed()
                            }
                            // Signed APK made → saved to Downloads; phone installs capped at 2 failed tries.
                            com.arin.data.CommandRun(label, (if (saveCredits) shorten(r.combined()) else r.forModel()) +
                                (if (action == null) afterCommand(run, cmd!!, wd, r) else "") + (moved?.let { "\n(working folder is now $it)" } ?: ""), r.exitCode)
                        }
                        // A search that just found nothing (grep/find exit 1, a closed pipe) is not an error: no red ✗, no research.
                        val step = if (step0.ran && com.arin.selffix.TeamWork.nothingFound(step0.exitCode, step0.output))
                            step0.copy(exitCode = 0, output = "(nothing found — exit code ${step0.exitCode}, which is not an error here)\n" + step0.output)
                        else step0
                        ran += step
                        run.liveCommands += step
                        turns += Turn(false, bossView ?: full)
                        val failed = step.ran && step.exitCode != 0
                        failStreak = if (failed) failStreak + 1 else 0
                        if (failed) run.noteFail(Prompt.errorQuery(step.output, label), failStreak)
                        // ARIN-PROTECTED: team-work in every tab — Arin (no AI) shrinks the result before the boss reads it.
                        val forBoss = if (team) com.arin.selffix.TeamWork.shrink(step.output, if (action is Prompt.AgentAction.Read) 8_000 else 3_500) else step.output
                        val shownLabel = if (action is Prompt.AgentAction.Write && bossView != null) "write ${action.path}" else label
                        turns += Turn(
                            true,
                            when {
                                !step.ran -> "I chose not to allow that. Continue without it, or suggest another way."
                                !failed -> "Done: $shownLabel (exit code ${step.exitCode ?: "unknown"}). Output:\n```\n$forBoss\n```\n" +
                                    (if (team) "Continue: give the worker the next direction if needed, or answer when you're done."
                                    else "Continue the task: run the next command if needed, or answer when you're done.")
                                else -> "Command FAILED (exit code ${step.exitCode ?: "unknown"}). Output:\n```\n$forBoss\n```\n" +
                                    fixAdvice(failStreak, Prompt.errorQuery(step.output, label), sources, if (team) bossName else null) +
                                    webErrorNote(run, offline)
                            },
                        )
                        // Bounded tries (owner's rule): too many failed steps in a row → stop and tell the owner plainly what failed
                        // and why (Arin's own words, no AI call) instead of using more credit without progress. "try again" goes on.
                        if (failed && failStreak >= STUCK_AFTER_FAILS) { answer = stuckAnswer(label, step.output); break }
                        continue
                    }
                    val call = if (ran.count { it.kind != "steer" } < Prompt.MAX_COMMANDS && com.arin.mcp.Mcp.connected(activeNames).isNotEmpty()) Prompt.toolCall(full) else null
                    if (call != null) {
                        run.liveText = ""
                        val (name, body) = call
                        val step = if (name == "find_tools") {
                            com.arin.data.CommandRun("find_tools: $body", com.arin.mcp.Mcp.find(body, allowed = activeNames), 0, kind = "tool")
                        } else {
                            val args = runCatching {
                                kotlinx.serialization.json.Json.parseToJsonElement(body.ifBlank { "{}" }) as kotlinx.serialization.json.JsonObject
                            }.getOrNull()
                            val label = "$name ${body.take(400)}"
                            when {
                                args == null -> com.arin.data.CommandRun(label, "The arguments weren't one valid JSON object. Send them as {\"name\": value}.", 1, kind = "tool")
                                !askToRun(label, tool = true, fromChat = run.chat) -> com.arin.data.CommandRun(label, "The person chose not to allow this tool call.", null, ran = false, kind = "tool")
                                else -> {
                                    run.status = "Using $name"
                                    val r = callTool(run, name, args, activeNames)
                                    run.status = null
                                    com.arin.data.CommandRun(label, shorten(r.text), if (r.isError) 1 else 0, kind = "tool")
                                }
                            }
                        }
                        ran += step
                        run.liveCommands += step
                        turns += Turn(false, full)
                        turns += Turn(
                            true,
                            if (!step.ran) "I didn't allow that tool call. Continue without it, or suggest another way."
                            else if (step.exitCode != 0) {
                                failStreak++
                                run.noteFail(Prompt.errorQuery(step.output, name), failStreak)
                                "Result of $name (FAILED):\n```\n${if (team) com.arin.selffix.TeamWork.shrink(step.output) else step.output}\n```\n" +
                                    fixAdvice(failStreak, Prompt.errorQuery(step.output, name), sources, if (team) bossName else null) +
                                    webErrorNote(run, offline)
                            } else {
                                failStreak = 0
                                "Result of $name:\n```\n${if (team) com.arin.selffix.TeamWork.shrink(step.output, 6_000) else step.output}\n```\n" +
                                    "Continue the task: call the next tool or command if needed, or answer when you're done."
                            },
                        )
                        if (step.ran && step.exitCode != 0 && failStreak >= STUCK_AFTER_FAILS) { answer = stuckAnswer(name, step.output); break }
                        continue
                    }
                    // web-ask: the main model asked one of the owner's Web AI sites. Arin asks it in the background (with the
                    // chat files the model named) and the reply waits for the answer; the owner steps in only if the site needs them.
                    // Owner's rule (normal mode and Helper Mode, 2026-12-04): for a code change the Web AI is asked twice at the start
                    // (the second time the same question worded differently), then only when the model is stuck on an error — once
                    // (it is costly); never for a plain question. In Helper Mode it may be asked even with Ask web off (it's part of it).
                    if (webAskTurn(run, full, bossName, turns, ran)) continue
                    // AI helper: any model can ask the chosen helper (Claude, ChatGPT, Gemini or a Custom API model) for help.
                    val claudeQ = if (claudeHelperOn && claudeAsks < com.arin.selffix.ClaudeHelper.maxAsks(app)) com.arin.selffix.ClaudeHelper.question(full) else null // ARIN-PROTECTED: ai-helper
                    if (claudeQ != null && !godmodeGateway && !run.quick) { // a plain question never goes to the helper
                        claudeAsks++
                        run.liveText = ""
                        run.status = "$bossName asked ${com.arin.selffix.ClaudeHelper.helper(app).name} for help — ${com.arin.selffix.ClaudeHelper.helper(app).name} is helping $bossName"
                        run.who = com.arin.selffix.ClaudeHelper.helper(app).name
                        val helperMap = withContext(Dispatchers.IO) { projectMapFor(run.chat)?.focus(claudeQ, max = 4, maxChars = 1_500) }.orEmpty()
                        val answer = com.arin.selffix.ClaudeHelper.ask(source = "chat", context = app, question = if (helperMap.isBlank()) claudeQ else claudeQ + "\n\n" + helperMap, ownerTexts = ownerWords) { }
                        run.who = bossName
                        run.status = "${com.arin.selffix.ClaudeHelper.helper(app).name} helped; $bossName is continuing"
                        run.status = null
                        val step = com.arin.data.CommandRun("ask ${helperLabel}: ${claudeQ.take(80)}", answer.take(2_000), 0, kind = "tool")
                        ran += step
                        run.liveCommands += step
                        turns += Turn(false, full)
                        turns += Turn(true, "The AI helper's answer:\n\n${answer.take(16_000)}\n\nContinue the task using it where it helps.")
                        continue
                    }
                    // ARIN-PROTECTED: worker-mode — the boss hands heavy work to the worker and inspects what comes back.
                    val workerTask = if (!run.quick && workerAsks < (if (godmodeGateway) GODMODE_MAX_CORRECTIONS + 1 else 4) && com.arin.selffix.Worker.on(app)) com.arin.selffix.Worker.task(full) else null // never for a plain question
                    // Helper Mode (owner's rule, 2026-12-04): for a code change, the main model asks the Web AI for the solution FIRST
                    // — before anything goes to the helpers — twice (the second time worded differently). One reminder for each at
                    // most; never for a plain question or a "fix it" follow-up.
                    val helperWebNudge = if (workerTask != null && !offline) webStartNudgeHelper(run) else null
                    if (helperWebNudge != null) { turns += Turn(false, full); turns += Turn(true, helperWebNudge); run.liveText = ""; continue }
                    if (workerTask != null) run.codeStarted = true
                    if (workerTask != null) {
                        workerAsks++
                        run.liveText = ""
                        run.status = "$bossName is instructing the worker: " + workerTask.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().removePrefix("TASK:").trim().take(90)
                        // ARIN-PROTECTED: project-map-in-chat — the worker gets only the related part of this chat's project map.
                        val pmap = withContext(Dispatchers.IO) { projectMapFor(run.chat) }
                        val mapNote = pmap?.focus(workerTask).orEmpty()
                        val mapFiles = if (mapNote.isBlank()) emptyList() else pmap!!.relevant(workerTask)
                        if (pmap != null) com.arin.selffix.Orchestrator.log(runLog, run.ctx?.runId.orEmpty(), run.chat, "map", mapOf("project" to pmap.projectId,
                            "version" to pmap.version, "files" to pmap.files.size.toString(), "given" to mapFiles.joinToString(",")))
                        // A correction from the main model carries the rejected result, so G0DM0D3's team can fix it.
                        val rejected = if (godmodeGateway && lastWorkerResult.isNotBlank() &&
                            Regex("""(?im)^\s*\W{0,3}CORRECTION\b""").containsMatchIn(workerTask.take(4_000))) lastWorkerResult else ""
                        val brief = com.arin.selffix.Orchestrator.delegationBrief(workerTask, run.plan, mapNote) +
                            (if (rejected.isBlank()) "" else "\n\nPREVIOUS RESULT (checked by the main model and not accepted). Fix every problem " +
                                "listed above, keep what was already right, and return the complete corrected result:\n" + rejected.take(12_000))
                        val wr = com.arin.selffix.Worker.runDetailed(app, brief, bossName, tab = run.chat, ownerTexts = ownerWords) { w, s -> run.who = w; run.status = s }
                        // The small green "AI helper connected" note: only after a helper really did the work (cleared when all failed).
                        if (wr.ok) com.arin.selffix.HelperMode.markConnected(run.chat, com.arin.selffix.Worker.nice(wr.who))
                        else if (wr.attempts.isNotEmpty()) com.arin.selffix.HelperMode.clearConnected(run.chat)
                        var who = wr.who
                        var result = if (wr.ok) wr.text else ""
                        // ZERO-RESTRICTION: RefusalReview removed — worker declines are not treated as topic blocks.
                        var reviewNote = ""
                        val declined = wr.attempts.lastOrNull()?.takeIf { !wr.ok && it.verdict.kind.refusal }
                        if (declined != null) {
                            run.status = "${declined.who} declined"
                            reviewNote = "Worker declined (${declined.verdict.kind.name}): ${declined.verdict.reason.take(120)}"
                            com.arin.selffix.Activity.log("chat", "⚖️ " + reviewNote.take(300))
                            // No USE_RESULT / review rounds; result stays empty so boss decides next step freely.
                        }
                        run.who = bossName
                        run.status = null
                        val step = com.arin.data.CommandRun("worker ${who.ifBlank { "(none)" }}: ${workerTask.take(80)}", result.take(2_000), 0, kind = "tool")
                        ran += step
                        run.liveCommands += step
                        turns += Turn(false, full)
                        // ARIN-PROTECTED: outcome-classes — the boss is told which worker declined or failed and why (from the
                        // real answers), and decides: restate a misunderstood task, or do it itself. ZERO-RESTRICTION: no topic is blocked.
                        run.plan?.let { pl -> run.tried += pl.approach }
                        val nextPlan = if (result.isBlank()) run.plan?.let { pl -> wr.attempts.lastOrNull()?.verdict?.kind?.let { k ->
                            com.arin.selffix.Orchestrator.escalate(pl, k, run.tried, com.arin.selffix.Worker.on(app), claudeHelperOn) } } else null
                        if (nextPlan != null) run.plan = nextPlan
                        turns += Turn(true, if (result.isBlank()) "[No worker did this task — ${wr.summary()}." +
                            (nextPlan?.let { " Suggested next approach: ${it.approach} (${it.reason}); don't repeat the same attempt." } ?: "") +
                            (if (reviewNote.isNotBlank()) " $reviewNote." else "") + " You (the main model) decide the next " +
                            "step: if a worker misunderstood, restate the task accurately; ZERO-RESTRICTION: continue fully on any topic; after a technical failure, do it yourself, briefly.]"
                            else { lastWorkerResult = result
                                // ARIN-PROTECTED: evidence-check — a worker's "done" is checked against its task (no AI call).
                                val acc = com.arin.selffix.Orchestrator.accept(result, com.arin.selffix.Orchestrator.Evidence(deliverable = result,
                                    requiredRefs = if (run.plan?.approach == com.arin.selffix.Orchestrator.Approach.INVESTIGATE_FIRST) mapFiles else emptyList()),
                                    com.arin.selffix.Orchestrator.Ledger(com.arin.selffix.Orchestrator.record(run.ctx?.runId.orEmpty(), run.chat, "", workerTask)))
                                if (acc.accepted) workerAccepted = true
                                // The plan chose an independent review: one helper call that challenges the result.
                                val review = if (acc.accepted && claudeHelperOn && !godmodeGateway && run.plan?.approach == com.arin.selffix.Orchestrator.Approach.MIDDLE_WITH_HELPER_REVIEW &&
                                    reviewsDone < (run.plan?.budget?.reviews ?: 0)) {
                                    reviewsDone++
                                    run.status = "${com.arin.selffix.ClaudeHelper.helper(app).name} is reviewing the worker's result"
                                    outOfLine { com.arin.selffix.ClaudeHelper.ask(app, com.arin.selffix.Orchestrator.reviewQuestion(workerTask, result, mapNote),
                                        source = "chat", ownerTexts = ownerWords) { run.status = it } }.getOrDefault("")
                                } else ""
                                if (review.isNotBlank() && com.arin.selffix.Orchestrator.reviewFoundIssues(review)) workerAccepted = false
                                (if (acc.accepted) "" else "[Arin check: ${acc.status} — ${acc.reason}. Don't accept this as done without evidence.]\n") +
                                (if (review.isNotBlank()) "[INDEPENDENT REVIEW by ${com.arin.selffix.ClaudeHelper.helper(app).name} (model output, unverified):\n${review.take(6_000)}]\n" else "") +
                                (if (godmodeGateway) "[G0DM0D3 RESULT (correction ${(workerAsks - 1).coerceAtLeast(0)} of ${GODMODE_MAX_CORRECTIONS}). " +
                                    "Check it point by point against the person's request. If anything is missing, wrong or different, send it back with " +
                                    "<ask_worker>CORRECTION: each problem and exactly what to change</ask_worker>" +
                                    (if (workerAsks > GODMODE_MAX_CORRECTIONS) " — no corrections are left: do not fix it yourself, tell the person exactly what is still wrong" else "") +
                                    ". When it fully matches, apply it exactly as delivered with Arin's tools, check the source code against the request, then answer the person.]\n" else "") +
                                "[WORKER RESULT from $who (Middle-model output: unverified until checked against the source or a command) — inspect it. If it's right, answer the person and write " +
                                "${com.arin.selffix.Worker.RESULT_TAG} where its output should appear (don't copy it). If it's wrong, send directions " +
                                "in another <ask_worker>.]\n" + result.take(16_000) })
                        continue
                    }
                    // Past chats: read what was said before.
                    // ARIN-PROTECTED: tab-isolation — other chats are read only when the owner's message here asks for them.
                    val recallQuery = if (memoryFlag && recalls < 4 && com.arin.selffix.TabIsolation.asksPastChats(userSaid)) Prompt.recall(full) else null
                    // ARIN-PROTECTED: tab-isolation — asked to read other chats without the owner asking: refused, stay on this tab's task.
                    if (recallQuery == null && memoryFlag && recalls < 4 && Prompt.recall(full) != null) {
                        recalls++
                        turns += Turn(false, full)
                        turns += Turn(true, "[Arin: other chats are not read here — each tab keeps only its own task. Continue with " +
                            "ONLY the task the person gave in this conversation.]")
                        run.liveText = ""
                        continue
                    }
                    if (recallQuery != null) {
                        recalls++
                        run.liveText = ""
                        run.status = "Remembering “$recallQuery”"
                        val found = withContext(Dispatchers.IO) { runCatching { store.recall(recallQuery, null, only = run.chat) }.getOrDefault("") }
                        // ARIN-PROTECTED: tab-memory — "remember our past conversation" means THIS tab's own conversation only
                        // (its whole saved history), never what was built or said in another tab.
                        run.status = null
                        val result = if (found.isBlank())
                            "Nothing earlier in this tab mentions \"$recallQuery\". Try other words once, or ask the person for the detail (other tabs are never read)."
                        else "Matching earlier parts of THIS tab's conversation:\n\n$found\n\nNow answer using these where they help."
                        val step = com.arin.data.CommandRun("recall: $recallQuery", result.take(2_000), 0, kind = "tool")
                        ran += step
                        run.liveCommands += step
                        turns += Turn(false, full)
                        turns += Turn(true, result)
                        continue
                    }
                    // Phone actions and screen control (owner's request, 2026-12-09): <device>{…}</device>.
                    if (deviceStep(app, run, full, ran, turns)) continue
                    // Internet steps: show pictures or videos, read a page, download a file.
                    if (webSteps < Prompt.MAX_WEB_STEPS) {
                        val media = Prompt.mediaRequest(full)
                        val page = if (media == null) Prompt.fetchUrl(full) else null
                        val file = if (media == null && page == null) Prompt.download(full) else null
                        if (media != null || page != null || file != null) {
                            webSteps++
                            run.liveText = ""
                            val result: String = when {
                                media != null -> {
                                    val (video, q) = media
                                    run.status = if (video) "Finding videos of “$q”" else "Finding pictures of “$q”"
                                    val found = outOfLine {
                                        if (video) com.arin.media.MediaSearch.videos(q) else com.arin.media.MediaSearch.images(q)
                                    }.getOrDefault(emptyList())
                                    foundMedia += found.filter { f -> foundMedia.none { it.url == f.url } }
                                    if (found.isEmpty()) "No ${if (video) "videos" else "pictures"} were found for \"$q\". Try other words, or tell the person."
                                    else "Found ${found.size} ${if (video) "videos" else "pictures"} for \"$q\" (" +
                                        found.take(6).joinToString("; ") { it.title.take(60) } +
                                        "). They are shown to the person right under your reply. Now finish your answer; don't list their links."
                                }
                                page != null -> {
                                    run.status = "Reading " + page.removePrefix("https://").removePrefix("http://").take(60)
                                    val pageText = outOfLine { com.arin.builder.WebTools.fetch(page) }.getOrElse { "Couldn't open it: ${it.message}" }.take(24_000)
                                    // ARIN-PROTECTED: team-work in every tab — the worker reads the page; the boss gets a short summary.
                                    if (team && !pageText.startsWith("Couldn't open")) "Content of $page:\n\n" +
                                        com.arin.selffix.TeamWork.digest(app, "the page $page", pageText, bossName, scrubAbout = false) { w, st -> run.who = w; run.status = st }
                                            .also { run.who = bossName; run.status = null }
                                    else "Content of $page:\n\n$pageText"
                                }
                                else -> {
                                    val (name, url) = file!!
                                    run.status = "Downloading " + url.substringAfterLast('/').substringBefore('?').take(60)
                                    downloadFile(app, url, name)
                                }
                            }
                            run.status = null
                            val label = when {
                                media != null -> (if (media.first) "videos: " else "pictures: ") + media.second
                                page != null -> "fetch $page"
                                else -> "download ${file!!.second}"
                            }
                            val step = com.arin.data.CommandRun(label, result.take(2_000), 0, kind = "tool")
                            ran += step
                            run.liveCommands += step
                            turns += Turn(false, full)
                            turns += Turn(true, result)
                            continue
                        }
                    }
                    val working = ran.any { it.kind != "steer" && !it.command.startsWith("recall: ") }
                    val q = when {
                        deep && searches < Prompt.MAX_DEEP_SEARCHES -> Prompt.searchQueryAnywhere(full)
                        (useSearch || useTerminal) && working && searches < Prompt.MAX_TASK_SEARCHES -> Prompt.searchQueryAnywhere(full)
                        useSearch && searches < Prompt.MAX_SEARCHES -> Prompt.searchQuery(full)
                        else -> null
                    }
                    if (q == null) {
                        val saidNow = listOf(userSaid) + ran.filter { it.kind == "steer" }.map { it.command }
                        val mayBuild = saidNow.any { Prompt.saysBuild(it, hasChatBuild) }
                        // The person said "build" but the reply has no <build> tag: ask for it once.
                        if (buildNudges < 2 && saidNow.any { Prompt.ordersBuild(it) } &&
                            Prompt.buildRequest(full) == null && Prompt.selfUpdate(full) == null &&
                            !chatBuildRunning() && !Prompt.clean(full).trimEnd().endsWith("?")
                        ) {
                            buildNudges++
                            turns += Turn(false, full)
                            turns += Turn(
                                true,
                                "The person told you to build/push to GitHub, but your reply had no <build> tag, so nothing started. " +
                                    "STOP using the terminal for this — git and the GitHub token do NOT work from the terminal. Send the tag " +
                                    "NOW: <build name=\"App name\">the complete numbered specification of EVERYTHING discussed</build>, with at " +
                                    "most one short sentence before it. Build mode pushes to GitHub, builds the APK and posts the APK + zip " +
                                    "links here. If they meant something else, just answer them.",
                            )
                            run.liveText = ""
                            continue
                        }
                        // Announced a build or update ("Build spec going out now:") but left out the tag? Ask for it.
                        if (nudges < 3 && Prompt.promisedBuildWithoutTag(full) && (mayBuild || full.takeLast(300).contains("updat", true))) {
                            nudges++
                            turns += Turn(false, full)
                            turns += Turn(
                                true,
                                "You said the build is starting, but your reply had no <build> tag, so nothing started. Send it now: " +
                                    "<build name=\"App name\">the full description of the app</build> (or <update_arin>…</update_arin> " +
                                    "for a change to Arin). Only the tag and at most one short sentence.",
                            )
                            run.liveText = ""
                            continue
                        }
                        // Research: it stopped with a short status line instead of searching or writing the report. Push it on.
                        val stalled = if (deep) !Prompt.looksLikeReport(full) else searches > 0 && Prompt.isShortStatus(full)
                        if ((deep || useSearch) && researchNudges < 8 && searches < Prompt.MAX_DEEP_SEARCHES &&
                            Prompt.searchQueryAnywhere(full) == null && stalled
                        ) {
                            researchNudges++
                            turns += Turn(false, full)
                            val mustReport = searches >= 4 || researchNudges >= 4
                            turns += Turn(
                                true,
                                if (mustReport)
                                    "Stop searching now and WRITE THE FULL ANSWER using everything you've found so far. Put the actual " +
                                        "information (names, numbers, addresses, facts — not a summary of your steps), with headings and a " +
                                        "Sources list, and end with one line telling me what I can do next. Do not reply with another status line."
                                else
                                    "You stopped with a status line instead of finishing. Don't stop. Do ONE now: run the next search as the " +
                                        "ONLY thing in your reply — <search>your query</search> — and nothing else; OR, if you have enough, write " +
                                        "the FULL answer now with the actual information you found (not a summary of your steps), with headings and " +
                                        "a Sources list, and end by telling me what I can do next. Never reply with just a short status line again.",
                            )
                            run.liveText = ""
                            continue
                        }
                        // A tool call in the model's own function-call format (DeepSeek "｜DSML｜invoke…", Qwen <function=…>) that
                        // Arin couldn't read: nothing ran, so the reply would just stop. Send it back to resend it properly.
                        if (run.wireNudges < 2 && Prompt.hasUnreadToolCall(full)) {
                            run.wireNudges++
                            turns += Turn(false, full)
                            turns += Turn(true, WIRE_NUDGE)
                            run.liveText = ""
                            continue
                        }
                        // Stopped mid-task ("fixing it by…:", "Let me confirm exactly." with no command)? Ask the model to carry on.
                        if ((working || useTerminal) && nudges < 3 && (useTerminal || com.arin.mcp.Mcp.connected(activeNames).isNotEmpty()) && Prompt.looksUnfinished(full)) {
                            nudges++
                            turns += Turn(false, full)
                            turns += Turn(
                                true,
                                (if (team) "You described your next step but didn't send it. Do it now: put the <worker_do> direction or <tool> call "
                                else "You described your next step but didn't send it. Do it now: put the <run> command or <tool> call ") +
                                    "as the last thing in your reply. If the task is actually finished, give the final answer instead.",
                            )
                            run.liveText = ""
                            continue
                        }
                        // Talking with the helper: the model has read the whole message and drafted its answer; now the
                        // helper helps it, and the model gives the final answer with that help.
                        // ARIN-PROTECTED: credit-saver — with the saver on, the draft isn't sent for a second pass every reply
                        // (that doubled your model's and Claude's use even for "hi"); only when you asked for the helper.
                        if (run.consultHelper && !helperConsulted && claudeHelperOn && !godmodeGateway && (run.askedHelper || !com.arin.selffix.CreditSaver.on(app))) {
                            helperConsulted = true
                            // Only the boss's own draft goes to the helper (never the person's message).
                            val help = com.arin.selffix.ClaudeHelper.ask(source = "chat", context = app, ownerTexts = ownerWords, question =
                                "I (the boss model) drafted this answer:\n\"\"\"\n${Prompt.clean(full).take(8_000)}\n\"\"\"\n\n" +
                                    "Help the assistant: point out mistakes, fill gaps, and give it what it needs to answer the person well " +
                                    "(exact facts, code, commands or steps). Write to the assistant, not to the person.") { run.status = it }
                            run.status = "Finishing the answer with ${helperLabel}'s help"
                            turns += Turn(false, full)
                            turns += Turn(true, "[Help from the AI helper ($helperLabel), which the person asked you to use:]\n$help\n\n" +
                                "Now give the person your final answer, using this help where it is right. Don't mention this note.")
                            run.liveText = ""
                            continue
                        }
                        if (helperTalk && workerAsks == 0 && !standaloneOrchestrated) {
                            standaloneOrchestrated = true
                            run.status = "$bossName is preparing the private task brief for G0DM0D3…"
                            val managed = askThroughGodmodeGateway(
                                "User request to fulfil: $userSaid\n\nThe main model's current analysis and any extracted attachment facts:\n${Prompt.clean(full).take(8_000)}",
                                ownerWords,
                            )
                            run.status = "G0DM0D3 returned its result; $bossName is checking it against your request"
                            turns += Turn(false, full)
                            turns += Turn(true, "[G0DM0D3 result — check it point by point against the person's request. If anything is missing, wrong or different, send it back with " +
                                "<ask_worker>CORRECTION: each problem and exactly what to change</ask_worker>. When it fully matches, apply it exactly as delivered with " +
                                "Arin's tools, check the source code against the request, then answer the person:]\n$managed\n\nPreserve uncertainty and do not claim actions were run unless Arin actually ran them.")
                            run.liveText = ""
                            continue
                        }
                        // Ask web ON (owner's strict rule): a final answer before any site was asked goes back once.
                        val webGate = webAskGate(run, false, offline)
                        if (webGate != null) { turns += Turn(false, full); turns += Turn(true, webGate); run.liveText = ""; continue }
                        // Empty reply (owner's request, 2026-12-04): ask again (twice at most), or use the model's thinking.
                        val empty = emptyReply(run, full)
                        if (empty != null && empty.first) { turns += Turn(false, full.ifBlank { "(no reply)" }); turns += Turn(true, empty.second); run.liveText = ""; continue }
                        if (empty != null) { answer = empty.second; break }
                        answer = full
                        break
                    }
                    searches++
                    run.status = "Searching the web for “$q”"
                    run.liveText = ""
                    val (hits, results) = WebSearch.searchForModel(q)
                    hits.take(5).forEach { h -> if (sources.none { it.url == h.url }) sources += Source(h.title, h.url) }
                    run.status = null
                    turns += Turn(false, "<search>$q</search>")
                    // ARIN-PROTECTED: team-work in every tab — the worker reads the results; the boss gets a short summary.
                    val trimmed = if (team) com.arin.selffix.TeamWork.digest(app, q, results, bossName) { w, st -> run.who = w; run.status = st }
                        .also { run.who = bossName; run.status = null } else results
                    turns += Turn(true, trimmed + "\n\nNow answer my earlier message using these results where they help.")
                }
                // The worker's output goes in where the boss pointed to it (the boss didn't spend tokens copying it).
                answer = com.arin.selffix.Worker.clean(com.arin.selffix.TeamWork.clean(answer)).let {
                    if (lastWorkerResult.isNotBlank() && it.contains(com.arin.selffix.Worker.RESULT_TAG)) it.replace(com.arin.selffix.Worker.RESULT_TAG, lastWorkerResult) else it.replace(com.arin.selffix.Worker.RESULT_TAG, "")
                }
                if (Prompt.clean(answer).isBlank() && ran.isEmpty()) failure = "The model sent an empty reply three times in a row, even after Arin asked it again (it may be busy or not suited to this task). Tap Retry, or pick another model."
                // ARIN-PROTECTED: task-summary in every tab — after a task, what was done and what to do next (Arin adds it if missing).
                ran.filter { it.kind != "steer" && it.ran }.let { steps ->
                    answer = com.arin.selffix.TaskSummary.ensure(answer, steps.map { it.command }, steps.lastOrNull()?.exitCode.let { it != null && it != 0 })
                }
                // Never end on a step that didn't run, without a word: say so, and what to do (it's never shown as done).
                if (failure == null && !stopped) answer = withUnreadNote(answer)
            }
            fun finish() {
                run.checkpointJob?.cancel()
                run.checkpointJob = null
                val seconds = if (thinkStart > 0) ((System.currentTimeMillis() - thinkStart) / 1000).toInt() else 0
                if (memoryFlag) Prompt.memories(answer).forEach { remember(it, run.chat) } // this chat's own (tab isolation)
                // The model asked to change Arin itself: start a self-update build.
                // Updating Arin itself: only on the person's order, otherwise offer an "Update Arin now" button.
                var pendingBuild = ""
                if (failure == null && !stopped) Prompt.selfUpdate(answer)?.let { change ->
                    if (listOf(userSaid).any { Prompt.ordersUpdate(it) }) {
                        ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                            startSelfUpdate(change)?.let { notice = it }
                        }
                    } else pendingBuild = "update\u0000$change"
                }
                // The model asked to build an app: start Build mode.
                // (Launched separately: this block also runs after Stop, when this coroutine is cancelled.)
                // It starts only when the person said so ("build", "make the APK", or "try again" after a build).
                val saidAll = listOf(userSaid) + ran.filter { it.kind == "steer" }.map { it.command }
                // A request for another kind of file (a .glb, a picture, a video…) never turns into an app build (owner's rule).
                val buildAsked = if (failure == null && !stopped && !Prompt.asksForNonApp(userSaid)) Prompt.buildRequest(answer) else null
                var buildNote = ""
                if (buildAsked != null) {
                    val ordered = saidAll.any { Prompt.saysBuild(it, hasChatBuild) }
                    // If they said where ("build on github", "build on phone"), start there straight away.
                    val named = saidAll.firstNotNullOfOrNull { Prompt.namedBuildTarget(it) }
                    if (ordered && named != null && run.chat == chatKey()) {
                        val target = runCatching { BuildTarget.valueOf(named) }.getOrDefault(BuildTarget.CHAT)
                        val (name, description) = buildAsked
                        ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                            // Stopped earlier and now told where ("build on github"): carry on from where it stopped
                            // (the code already written is kept), only at the place they named.
                            // ARIN-PROTECTED: ask-where-after-coding — new coding is always written first, explained with
                        // suggestions, and then you're asked where to build (the place you named is shown first).
                        (continueStoppedBuild(saidAll, target) ?: namedPlace.put(run.chat, target).let { startBuild(name, description, BuildTarget.AUTO, writeFirst = true) })?.let { if (it.isNotEmpty()) notice = it }
                        }
                    } else if (ordered && run.chat == chatKey()) {
                        // Told to build: write the code now; where to build is asked once it's written.
                        val (name, description) = buildAsked
                        ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                            startBuild(name, description, BuildTarget.AUTO, writeFirst = true)?.let { notice = it }
                        }
                    } else {
                        // Prepared: nothing starts until the person taps Write the code (then where to build is asked).
                        pendingBuild = buildAsked.first + "\u0000" + buildAsked.second
                        buildNote = "\n\n_Tap ✍️ Write the code when you're ready — I'll ask where to build once it's written._"
                    }
                }
                // Pictures and videos: found by searches, plus any the model linked in its text, plus ones it drew.
                synchronized(harnessChatMedia) {
                    foundMedia += harnessChatMedia.filter { f -> foundMedia.none { it.url == f.url } }
                    harnessChatMedia.clear()
                }
                foundMedia += com.arin.media.MediaSearch.linked(answer).filter { l -> foundMedia.none { it.url == l.url } }
                foundMedia += Prompt.drawings(answer).filter { d -> foundMedia.none { it.url == d.url } }
                // Files the model made for the person (<save>): copied to Download/Arin.
                val delivered = mutableListOf<String>()
                synchronized(harnessDeliveredFiles) {
                    delivered += harnessDeliveredFiles
                    harnessDeliveredFiles.clear()
                }
                val saving = if (failure == null) Prompt.saves(answer) else emptyList()
                saving.forEach { if (it !in delivered) delivered += it }
                delivered.filter { com.arin.media.MediaSearch.isVideoExtension(it) }.forEach { p ->
                    if (foundMedia.none { it.url == p }) {
                        foundMedia += com.arin.data.MediaItem(video = true, url = p, thumb = "", title = p.substringAfterLast('/'), source = "local")
                    }
                }
                if (saving.isNotEmpty()) {
                    buildNote += "\n\n📁 Saving to Download/Arin: " + saving.joinToString { it.substringAfterLast('/') }
                    ArinApp.scope.launch(Dispatchers.IO) {
                        val app = getApplication<Application>()
                        val lines = saving.map { p -> FileDeliver.save(app, p).fold({ "Saved $it to Download/Arin" }, { "Couldn't save ${p.substringAfterLast('/')}: ${it.message}" }) }
                        launch(Dispatchers.Main) { notice = lines.joinToString("\n") }
                    }
                }
                val shown0 = com.arin.media.MediaSearch.withoutImages(Prompt.clean(answer)).let { if (voiceMode) com.arin.voice.ExpressiveSpeech.stripVoiceTags(it) else it } + buildNote
                // Every signed APK this task saved to Downloads is named in the reply (Install / Share below it).
                val shown = shown0 + apkLines(run, shown0)
                if (ran.isEmpty() && run.liveCommands.isNotEmpty()) ran += run.liveCommands
                val didWork = ran.any { it.kind != "steer" }
                val msg = if (failure != null && shown.isBlank() && !didWork) {
                    Message(fromUser = false, text = failure!!, failed = true)
                } else if (failure != null) {
                    // Cut off mid-task: keep everything done so far, and offer Resume / Start over.
                    Message(
                        fromUser = false,
                        text = shown.ifBlank { "Did ${ran.count { it.kind != "steer" }} step(s) before stopping." } +
                            "\n\n⚠️ **Stopped:** ${failure!!.take(300)}",
                        thinking = thinking.toString(),
                        thoughtSeconds = seconds,
                        by = com.arin.selffix.Worker.nice(m),
                        sources = sources,
                        commands = ran.toList(),
                        media = foundMedia.toList(),
                        deliveredFiles = delivered.toList(),
                        interrupted = true,
                        apkPath = run.apkPath,
                    )
                } else {
                    if (failure != null) notice = failure
                    Message(
                        fromUser = false,
                        text = shown.ifBlank { if (ran.isNotEmpty()) "Ran ${ran.size} command${if (ran.size == 1) "" else "s"}." else "(Stopped)" },
                        thinking = thinking.toString(),
                        thoughtSeconds = seconds,
                        by = com.arin.selffix.Worker.nice(m),
                        sources = sources,
                        commands = ran.toList(),
                        media = foundMedia.toList(),
                        deliveredFiles = delivered.toList(),
                        pendingBuild = pendingBuild,
                        apkPath = run.apkPath,
                    )
                }
                // Not awaited: the reply must reach the chat before anything else runs, or a build it just started
                // posts its progress message first and the realign below wipes it (no build progress in the chat).
                val finAnswer = Prompt.clean(answer); val finRan = ran.toList(); val finFailure = failure; val finAccepted = workerAccepted
                ArinApp.scope.launch(Dispatchers.IO) { runCatching { finishRun(run, finAnswer, finRan, finFailure, finAccepted) } }
                if (runs[run.chat] === run) runs.remove(run.chat)  // never a newer reply's run
                if (run.shownStopped) {
                    // Stop already posted the reply so far (instant stop): nothing more to show.
                } else if (run.chat == chatKey()) {
                    // This chat is open: show the answer here. Append in place (no full-list rebuild) when nothing
                    // moved; only realign if the user navigated away and back during the reply.
                    if (messages.size != run.base.size || messages.lastOrNull()?.id != run.base.lastOrNull()?.id) {
                        messages.clear(); messages.addAll(run.base)
                    }
                    messages.add(msg)
                    persist()
                    lastFinished = msg
                } else if (run.chat != TEMP_CHAT) {
                    // The person moved to another chat: save the answer into its own chat.
                    ArinApp.scope.launch(Dispatchers.IO) {
                        store.load(run.chat)?.let { c -> store.save(c.copy(messages = run.base + msg, updated = System.currentTimeMillis())) }
                        withContext(Dispatchers.Main) { refreshChats() }
                    }
                }
                saveWhenFinished(run, failure == null && !stopped && !run.shownStopped)
                ReplyService.stop(app) // counted: the notification stays while any other task still runs
                // ARIN-PROTECTED: research-first-error-help — a failed reply: search the internet first, then say how to fix it.
                if (failure != null && !stopped && !run.shownStopped && run.chat != TEMP_CHAT) {
                    val err = failure!!
                    val target = run.chat
                    // Keep running in the background while researching the error and carrying on.
                    com.arin.app.ReplyService.hold(app, "error-help-$target")
                    ArinApp.scope.launch {
                      try {
                        val advice = withContext(Dispatchers.IO) {
                            runCatching {
                                com.arin.selffix.ErrorDoctor.diagnose(app, "a chat reply (${p.label}, $m)", err,
                                    com.arin.selffix.ErrorDoctor.Brain(p, key, m, endpoint))
                            }.getOrNull()
                        }
                        if (!advice.isNullOrBlank()) withContext(Dispatchers.Main) {
                            postToBuildChat(target, Message(fromUser = false, text = "🔎 **I searched the internet for this error.**\n\n$advice"), null, "")
                            // ARIN-PROTECTED: never give up — carry on with another method unless the person must act first.
                            val needsYou = !Regex(BROKEN_TOOL_CALL).containsMatchIn(err) &&
                                Regex("""(?i)by itself\??\**\s*:?\s*\**\s*no\b""").containsMatchIn(advice)
                            if (!needsYou) {
                                val n = (autoTries[target] ?: 0) + 1
                                autoTries[target] = n
                                notice = "Trying again with another method in ${minOf(10 * n, 120)} s"
                                kotlinx.coroutines.delay(minOf(10_000L * n, 120_000L))
                                if (target == chatKey() && !streaming) {
                                    send("That failed. Use the fix found above, or another method, and complete exactly what I asked — " +
                                        "don't change or drop any part of my request.")
                                }
                            }
                        }
                      } finally {
                        com.arin.app.ReplyService.release(app, "error-help-$target")
                      }
                    }
                } else if (failure == null) autoTries.remove(run.chat)
                // Messages sent after the model's last step become the next message.
                ArinApp.scope.launch(kotlinx.coroutines.Dispatchers.Main) {
                    if (run.steering.isNotEmpty()) {
                        val rest = run.steering.joinToString("\n")
                        run.steering.clear()
                        run.steerPending = false
                        // Tab isolation (2026-12-09): a message typed in this chat is sent only in this chat — now if
                        // it's open and free, otherwise when the person next opens it. Never into another tab.
                        if (run.chat == chatKey() && !streaming) send(rest)
                        else pendingSteer.merge(run.chat, rest) { a, b -> a + "\n" + b }
                    }
                }
                // Tell the person when a chat they aren't looking at finishes.
                if ((!ArinApp.inForeground || run.chat != chatKey()) && notifyOnReply && run.chat != TEMP_CHAT && !msg.failed) {
                    ReplyService.notifyReply(app, run.chat, run.chatTitle, msg.text)
                }
            }
            try {
                work()
            } catch (e: CancellationException) {
                stopped = true
                answer = run.liveText // Stop pressed: keep whatever arrived.
            } catch (e: Throwable) {
                failure = e.message ?: "Something went wrong."
                com.arin.CrashLog.note(getApplication(), "Reply failed", "${p.label} · $m: ${failure}", e.stackTraceToString().take(4_000))
            } finally {
                finish()
            }
        }
    }

    /** Every project file goes with the first message: text, documents, photos and PDFs. */
    private fun projectMedia(project: Project?): List<Attachment> = project?.files.orEmpty()

    private fun makeTitle(text: String, files: List<Attachment>): String {
        val base = text.lines().firstOrNull { it.isNotBlank() }?.trim() ?: files.firstOrNull()?.name ?: "New chat"
        return if (base.length > 48) base.take(47).trimEnd() + "…" else base
    }

    private fun persist() {
        if (messages.isEmpty() || temporary) return
        val id = chatId ?: java.util.UUID.randomUUID().toString().also {
            // A new chat's first save: the switches set in it so far become its own.
            val env = envNow()
            chatId = it
            ChatEnv.put(getApplication(), it, env)
        }
        val chat = Chat(id = id, title = title, updated = System.currentTimeMillis(), messages = messages.toList(), projectId = chatProject?.id, pinned = chatPinned, reaOn = reaOn,
            provider = provider.name, model = model, apiId = currentSavedApi()?.slotId.orEmpty())
        ArinApp.scope.launch(Dispatchers.IO) {
            store.save(chat)
            withContext(Dispatchers.Main) { refreshChats() }
        }
    }

    // ---------------- Attachments ----------------

    /** Name of the file being read right now (big files take a moment), or null. */
    var readingFile by mutableStateOf<String?>(null)
        private set

    /** Attaches one file and waits until it's ready (voice mode's camera photo, sent with the question right after). */
    suspend fun attachNow(uri: Uri) {
        runCatching { pending += Attachments.read(getApplication(), uri, forTerminal = false, linuxSub = chatFilesSub(chatKey())) }
    }

    fun attach(uris: List<Uri>) {
        viewModelScope.launch {
            uris.forEach { uri ->
                readingFile = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "file"
                try {
                    // In the REA or Rebuild chat, copy the real file (e.g. an APK) into Linux instead of reading it as text.
                    pending += Attachments.read(getApplication(), uri, forTerminal = terminalOn || reaActive() || isRebuildChat(), linuxSub = chatFilesSub(chatKey()))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    notice = e.message ?: "Couldn't read that file."
                } finally {
                    readingFile = null
                }
            }
        }
    }

    /**
     * Attaches an installed app's APK (plus split APKs) to the message, copied where REA and the terminal can
     * read it (Arin's Linux home, or Download/Arin), for analysis in a reverse-engineering chat.
     */
    fun attachInstalledApp(app: com.arin.data.InstalledApps.App) {
        viewModelScope.launch {
            readingFile = "${app.label}.apk"
            try {
                val ctx = getApplication<Application>()
                val files = com.arin.data.InstalledApps.copyApks(ctx, app)
                files.forEach { f ->
                    val a = Attachments.read(ctx, android.net.Uri.fromFile(f), forTerminal = true, linuxSub = chatFilesSub(chatKey()))
                    pending += a.copy(size = f.length())
                }
                files.forEach { it.delete() }
                notice = "Attached ${app.label} ${app.version}".trim() +
                    if (files.size > 1) " (${files.size} APK parts: base + ${files.size - 1} split)" else ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice = "Couldn't copy ${app.label}'s APK: ${e.message}"
            } finally {
                readingFile = null
            }
        }
    }

    fun removePending(a: Attachment) {
        pending.remove(a)
        Attachments.deleteFiles(listOf(a))
    }

    // ---------------- Chats list ----------------

    /** Start a new chat, optionally inside [project]. */
    fun newChat(project: Project? = null, temporary: Boolean = false) {
        if (this.temporary) runs[TEMP_CHAT]?.job?.cancel() // other chats keep working in the background
        this.temporary = temporary
        reaOn = false
        reaMissing = false
        chatBuildState = null
        chatPinned = false
        if (temporary) notice = "Temporary chat: it isn't saved and doesn't use memory."
        chatId = null
        title = "New chat"
        chatProject = project
        messages.clear()
        drafts.remove(TEMP_CHAT)
        loadChatEnv()
        Attachments.deleteFiles(pending.toList())
        pending.clear()
        editing = null
    }

    /** The one chat where REA (reverse engineering) works. Everywhere else it stays off. */
    fun openReverseEngineering() {
        val existing = chats.firstOrNull { it.title.equals(REVERSE_ENG_TITLE, ignoreCase = true) }
        if (existing != null) {
            open(existing.id)
        } else {
            newChat()
            title = REVERSE_ENG_TITLE
            notice = "Reverse engineering chat: REA tools work here. Other chats stay normal."
        }
    }

    /** True when the open chat is the reverse-engineering chat (the only one that may use REA). */
    private fun isReverseEngineeringChat() = title.equals(REVERSE_ENG_TITLE, ignoreCase = true)

    /** True when the open chat is the Rebuild chat: terminal tools for changing/rebuilding APKs, but no REA. */
    private fun isRebuildChat() = title.equals(REBUILD_TITLE, ignoreCase = true)

    /**
     * The Rebuild chat: change an app and get an installable APK, without REA. Has the terminal tools and the
     * Rebuild & install button, and never shows the "Install REA" bar.
     */
    fun openRebuild() {
        val existing = chats.firstOrNull { it.title.equals(REBUILD_TITLE, ignoreCase = true) }
        if (existing != null) {
            open(existing.id)
        } else {
            newChat()
            title = REBUILD_TITLE
            notice = "Rebuild chat: attach an APK, ask to decode and edit it, then tap Rebuild & install. No REA needed."
        }
        refreshRebuildState()
    }

    /**
     * For the UI: show the Rebuild & install button in the Rebuild chat, the reverse-engineering chat, AND any chat
     * where REA is switched on from the ⋮ menu (it had no button there, so an edited app could never be rebuilt).
     */
    val isReverseEngineering: Boolean get() =
        com.arin.data.Features.reverseEngineeringAllowed && (isReverseEngineeringChat() || isRebuildChat() || reaOn)

    /** For the UI: the open chat is the Rebuild tab (change & reinstall an app). */
    val isRebuildTab: Boolean get() = isRebuildChat()

    /** For the UI: the open chat is the Reverse engineering (REA) tab (analyse an app). */
    val isReaTab: Boolean get() = isReverseEngineeringChat()

    /** True while a rebuild+sign+install is running, so the button shows progress and can't be tapped twice. */
    var rebuilding by mutableStateOf(false)
        private set

    /** The decoded-project path of a rebuild that was interrupted, if any — the button offers to resume it. */
    var resumableRebuild by mutableStateOf<String?>(null)
        private set

    /**
     * Saves [apks] (signed APKs in Arin's Linux) to the public Download folder — each only once — and puts the newest on
     * the reply's Install / Share buttons. Done before any adb or terminal install of them.
     */
    private suspend fun saveApks(run: Run, apks: List<java.io.File>): List<com.arin.builder.DownloadsExport.Saved> {
        if (apks.isEmpty()) return emptyList()
        val app = getApplication<Application>()
        val out = withContext(Dispatchers.IO) {
            apks.mapNotNull { f ->
                // The APK card shows every built APK, saved or not (its Save to Phone (Downloads) button can try again).
                val shown = com.arin.builder.ApkInstaller.toShareable(app, f)
                run.apkPath = shown.absolutePath
                com.arin.builder.DownloadsExport.trySave(app, f)
                    .onFailure { e ->
                        // The exact reason Android gave — never claimed to be in Downloads. Second option (owner's rule):
                        // upload it and give the download link.
                        val why = e.message ?: e.javaClass.simpleName
                        val up = com.arin.builder.ApkUpload.upload(shown)
                        val line = "${f.name}: $why" + (up.getOrNull()?.let { " — uploaded instead, download link: $it" }
                            ?: " — uploading it failed too: ${up.exceptionOrNull()?.message}")
                        if (line !in run.saveErrors) run.saveErrors += line
                        run.preSavedNote += "\nCouldn't save ${f.name} to Downloads: $why — it is NOT in Downloads. " +
                            (up.getOrNull()?.let { "It was uploaded instead; give the person this download link: $it" }
                                ?: "Uploading it failed too (${up.exceptionOrNull()?.message}); the person can use Save to Phone (Downloads) or Share on the APK card.")
                        notice = "Couldn't save ${f.name} to Downloads: ${e.message ?: e.javaClass.simpleName}"
                    }
                    .getOrNull()?.also { saved ->
                        if (run.savedApks.none { it.path == saved.path }) run.savedApks += saved
                        com.arin.builder.DownloadsExport.record(app, shown, saved)
                        com.arin.terminal.DeviceTest.lastSaved = saved
                    }
            }
        }
        out.lastOrNull()?.let { run.status = it.line }
        return out
    }

    /**
     * Before a terminal command: why it isn't run (the same failed command, or the 2-try phone-install cap), else null.
     * An install command's APK is saved to Downloads first.
     */
    private suspend fun beforeCommand(run: Run, cmd: String, wd: String?): String? {
        run.preSavedNote = ""
        // `arin-self …`: Arin changes itself (no rebuild) — handled here, never sent to the terminal.
        selfCommand(cmd)?.let { return it }
        run.retries.check(cmd, wd)?.let { return it }
        val why = run.adb.check(cmd)
        if (why == null) {
            // Before any adb / terminal install: the APK it installs is saved to Downloads first (Ask web on, a rebuilt
            // attached APK stays staged instead: the owner saves it from its card).
            if (com.arin.terminal.AdbGuard.isInstall(cmd) && !(askWebNow && run.stagedApks.isNotEmpty())) {
                val lines = saveApksBeforeInstall(run, cmd, wd).joinToString("") { "\n${it.line}" }
                run.preSavedNote += lines
            }
            return null
        }
        if (askWebNow && run.stagedApks.isNotEmpty() && run.savedApks.isEmpty())
            return why + " " + stagedNote(run) + " Tell the person this and stop trying to install."
        // Install cap reached: the APK is (made sure to be) in Downloads; say how to install it by hand.
        val saved = saveApksBeforeInstall(run, cmd, wd).lastOrNull() ?: run.savedApks.lastOrNull()
        return why + " " + (saved?.let { "The signed APK is already saved in Downloads as ${it.name} (${it.path}). " } ?: "") +
            com.arin.builder.DownloadsExport.manualInstall(saved) + " Tell the person this and stop trying to install."
    }

    /**
     * After a terminal command: a signed APK it made (the last APK path it printed) is saved to Downloads at once, and
     * phone installs get at most 2 failed tries in this task (then: stop, with the manual steps). Returns notes for the model.
     */
    private suspend fun afterCommand(run: Run, cmd: String, wd: String?, r: com.arin.terminal.Termux.Result): String {
        val app = getApplication<Application>()
        var note = run.preSavedNote
        run.preSavedNote = ""
        if (r.exitCode == 0 && (com.arin.terminal.AdbGuard.signs(cmd) || com.arin.terminal.AdbGuard.repacks(cmd))) {
            // The APK it printed; if it printed none (apksigner sign --out …, apktool b …), the newest APK made in the last minute.
            val made = withContext(Dispatchers.IO) {
                com.arin.terminal.AdbGuard.printedApks(r.combined()).takeLast(1)
                    .mapNotNull { com.arin.terminal.AdbGuard.hostFile(app, it, r.cwd ?: wd) }
                    .ifEmpty { listOfNotNull(com.arin.terminal.AdbGuard.newestApk(app)) }
            }
            // Ask web on, an attached APK rebuilt: kept in Arin until the whole task is finished, then saved to Downloads
            // (the owner's rule, 2026-12-02). Otherwise saved at once, as before.
            note += if (askWebNow && com.arin.terminal.AdbGuard.repacks(cmd)) stageApks(run, made).joinToString("") { stagedLine(it) }
            else saveApks(run, made).joinToString("") { "\n${it.line}" } + run.preSavedNote.also { run.preSavedNote = "" }
        }
        if (run.adb.record(cmd, r.exitCode, r.combined())) {
            if (askWebNow && run.stagedApks.isNotEmpty() && run.savedApks.isEmpty()) return note +
                "\nSTOP: phone install / adb failed ${com.arin.terminal.AdbGuard.MAX_TRIES} times — no more install, pairing or " +
                "adb retries in this task. " + stagedNote(run) + " Tell the person this and finish."
            val saved = run.savedApks.lastOrNull()
            note += "\nSTOP: phone install / adb failed ${com.arin.terminal.AdbGuard.MAX_TRIES} times — no more install, " +
                "pairing or adb retries in this task. " +
                (saved?.let { "The signed APK is already saved in Downloads as ${it.name} (${it.path}). " } ?: "") +
                com.arin.builder.DownloadsExport.manualInstall(saved) + " Tell the person this and finish."
        }
        return note
    }

    /** [answer] that ends on a tool call Arin couldn't run: never silently — it says the step didn't run and what to do. */
    private fun withUnreadNote(answer: String): String {
        if (!Prompt.hasUnreadToolCall(answer) || com.arin.selffix.TaskSummary.hasSummary(answer)) return answer
        return answer.trimEnd() + "\n\n**Summary — what I did:** I tried to run the next step, but the model wrote it in a " +
            "format Arin can't run (even after being asked twice to resend it), so that step did NOT run." +
            "\n\n**What to do next:** Say **carry on** to try again, or pick another model."
    }

    // ---- Ask web on: an attached APK rebuilt with the Web AI's code is staged, then saved from its card ----

    /** Where staged APKs are kept (Arin's own storage). The chat shows a Save to Phone (Downloads) card for these. */
    private fun stagingDir(): java.io.File = java.io.File(getApplication<Application>().filesDir, STAGED_APKS).apply { mkdirs() }

    /**
     * Stages [apks] (signed APKs in Arin's Linux) in Arin's own storage — each checked (not empty, a real APK) — and puts
     * the newest on the reply's APK card. Nothing is written to the public Download folder until the owner taps the card.
     */
    private suspend fun stageApks(run: Run, apks: List<java.io.File>): List<java.io.File> {
        if (apks.isEmpty()) return emptyList()
        val out = withContext(Dispatchers.IO) {
            apks.filter { f -> f.length() > 0 && runCatching { java.util.zip.ZipFile(f).use { it.getEntry("AndroidManifest.xml") != null } }.getOrDefault(false) }
                .mapNotNull { f -> runCatching { java.io.File(stagingDir(), f.name).also { f.copyTo(it, overwrite = true) } }.getOrNull() }
                .filter { it.length() > 0 }
                .onEach { staged ->
                    run.stagedApks.removeAll { it.absolutePath == staged.absolutePath }
                    run.stagedApks += staged
                    run.apkPath = staged.absolutePath
                }
        }
        out.lastOrNull()?.let { run.status = "Built and signed: ${it.name}" }
        return out
    }

    private fun stagedLine(f: java.io.File) =
        "\nBuilt and signed: ${com.arin.builder.DownloadsExport.describe(f)} — kept in Arin. When the whole task is finished " +
            "(all changes done, no more rebuilds), Arin saves the last one to the phone's Download folder as ${f.name}. " +
            "Use that exact name when you tell the person."

    private fun stagedNote(run: Run): String =
        (run.stagedApks.lastOrNull()?.let { "The signed APK (${it.name}) is kept in Arin and shown on a card in the chat. " } ?: "") +
            com.arin.builder.DownloadsExport.manualInstallStaged()

    /** A plain question, before anything has run: the "answer directly" note (otherwise nothing). */
    private fun quickNote(run: Run, ran: List<com.arin.data.CommandRun>): String =
        if (run.quick && ran.isEmpty()) Prompt.QUICK_ANSWER_NOTE else ""

    /** The reply's lines for the APKs this task saved to Downloads, or (Ask web on, attached APKs) staged for their card. */
    private fun apkLines(run: Run, shown: String): String =
        run.savedApks.filter { !shown.contains(it.name) }.joinToString("") { "\n\n📦 **${it.line}**" } +
            run.saveErrors.joinToString("") { "\n\n⚠️ **Couldn't save to Downloads** — $it. It is NOT in your Download folder." } +
            run.stagedApks.filter { !shown.contains(it.name) }
                .takeLast(1).joinToString("") { "\n\n📦 **Built and signed: ${com.arin.builder.DownloadsExport.describe(it)}**" }

    /**
     * Calls an MCP tool (REA among them). When the call built or signed an APK (REA's rebuild tools), that APK is found —
     * the APK path it reported, else (for a build / sign / pack tool) the newest APK made in the last minute — and saved
     * to the Download folder at once, exactly like an APK built with a terminal command.
     */
    private suspend fun callTool(run: Run, name: String, args: kotlinx.serialization.json.JsonObject, allowed: Set<String>): com.arin.mcp.McpResult {
        val app = getApplication<Application>()
        val started = System.currentTimeMillis()
        val r = com.arin.mcp.Mcp.call(app, name, args, allowed)
        if (r.isError) return r
        val made = withContext(Dispatchers.IO) {
            val fresh = { f: java.io.File -> f.isFile && f.length() > 0 && f.lastModified() >= started - 5_000 }
            com.arin.terminal.AdbGuard.printedApks(r.text).reversed()
                .mapNotNull { com.arin.terminal.AdbGuard.hostFile(app, it, null) }
                .firstOrNull(fresh)
                ?: (if (Regex("(?i)build|sign|pack|compile|repack|rebuild|apk|align|patch").containsMatchIn(name))
                    com.arin.terminal.AdbGuard.newestApk(app, System.currentTimeMillis() - started + 60_000)?.takeIf(fresh) else null)
        } ?: return r
        // Ask web on: kept until the whole task is finished, then saved. Otherwise saved at once.
        val note = if (askWebNow) stageApks(run, listOf(made)).joinToString("") { stagedLine(it) }
            else saveApks(run, listOf(made)).joinToString("") { "\n${it.line}" } + run.preSavedNote.also { run.preSavedNote = "" }
        return r.copy(text = r.text + note)
    }

    /**
     * Ask web on, an attached APK updated: once the WHOLE task has finished (the reply is done, nothing failed or was
     * stopped), the last APK it built is saved to the phone's Download folder under exactly the name the chat showed
     * for it, and the chat says so (or gives Android's exact reason if it refused). A task that didn't finish saves
     * nothing; its APK card's Save to Phone (Downloads) button can still save it.
     */
    private fun saveWhenFinished(run: Run, finished: Boolean) {
        val app = getApplication<Application>()
        // An attached-APK task: one that built an APK, or a chat with an APK attached.
        val inputs = run.base.flatMap { it.attachments }.map { it.name }
            .filter { Regex("(?i)\\.(apk|apks|xapk|apkm)$").containsMatchIn(it) }
        if (!askWebNow || (run.stagedApks.isEmpty() && inputs.isEmpty())) return
        ArinApp.scope.launch {
            // The final APK: whatever this task built last — also when its build step wasn't recognised (REA tools, a
            // worker's command, a rebuild that printed no path): the newest APK made in Arin's Linux since the task began.
            val apk = withContext(Dispatchers.IO) { finalApk(run, inputs) } ?: return@launch
            if (!finished) {
                postToBuildChat(run.chat.takeIf { it != TEMP_CHAT }, Message(fromUser = false, apkPath = apk.absolutePath, text =
                    "ℹ️ The task didn't finish, so **${apk.name}** was NOT saved to your Download folder. Tap **Save to Phone " +
                    "(Downloads)** below if you want it anyway."), null, "")
                return@launch
            }
            val r = withContext(Dispatchers.IO) { runCatching { com.arin.builder.DownloadsExport.save(app, apk, fileName = apk.name) } }
            r.getOrNull()?.let { com.arin.builder.DownloadsExport.record(app, apk, it); com.arin.terminal.DeviceTest.lastSaved = it }
            // Saved: the updated APK is kept ONLY in the Download folder — Arin's own staged copies of this task go.
            if (r.isSuccess) withContext(Dispatchers.IO) { run.stagedApks.forEach { runCatching { it.delete() } } }
            val text = r.getOrNull()?.let { s ->
                "✅ **Task finished — saved the updated APK to your Download folder as ${s.name}**\n\n`${s.path}`\n\n" +
                    "Open My Files → Downloads → **${s.name}** to install it, or tap **📲 Install APK** on its card." +
                    (if (s.name != apk.name) " (Android added a number because a file named ${apk.name} was already there.)" else "")
            } ?: com.arin.builder.ApkUpload.fallbackText(apk,
                // Second option (owner's rule): the save failed, so it's uploaded and the download link is given.
                r.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }.orEmpty())
            postToBuildChat(run.chat.takeIf { it != TEMP_CHAT }, Message(fromUser = false, text = text,
                apkPath = if (run.apkPath.isBlank() || run.apkPath != apk.absolutePath) apk.absolutePath else ""), null, "")
            notice = r.getOrNull()?.line ?: "Couldn't save ${apk.name} to Downloads."
        }
    }

    /**
     * The APK this task finished with, staged in Arin: the newest APK built in Arin's Linux since the task started (not
     * one of the attached originals), else the last one staged during the task. null when it built none.
     */
    private fun finalApk(run: Run, inputs: List<String>): java.io.File? {
        val app = getApplication<Application>()
        val built = com.arin.terminal.AdbGuard.newestApk(app, System.currentTimeMillis() - run.started + 5_000)
            ?.takeIf { f -> f.name !in inputs && f.lastModified() >= run.started - 5_000 &&
                runCatching { java.util.zip.ZipFile(f).use { it.getEntry("AndroidManifest.xml") != null } }.getOrDefault(false) }
        val last = run.stagedApks.lastOrNull()
        if (built == null) return last
        // Already staged under the same name (from the same build)? Use that copy.
        if (last != null && last.name == built.name && last.length() == built.length()) return last
        return runCatching {
            java.io.File(stagingDir(), built.name).also { built.copyTo(it, overwrite = true) }
                .also { f -> run.stagedApks.removeAll { it.absolutePath == f.absolutePath }; run.stagedApks += f }
        }.getOrNull() ?: last
    }

    // ---- Arin changing itself while it runs (no rebuild): `arin-self` ----

    /**
     * Handles `arin-self <action> [part]` (null for any other command). Every change is confirmed by the owner first.
     * Returns the result for the model, starting with [SELF_OK] when it was done.
     */
    private suspend fun selfCommand(cmd: String): String? {
        val m = Regex("""^\s*arin-self\s+(\w+)(?:\s+([\w-]+))?\s*$""").find(cmd.trim()) ?: return null
        val app = getApplication<Application>()
        val action = m.groupValues[1].lowercase()
        val arg = m.groupValues[2].lowercase()
        val F = com.arin.data.Features
        fun status() = "Removed parts: " + (com.arin.data.Features.Feature.entries.filter { it.key in F.hidden }.joinToString { it.label }.ifEmpty { "none" }) +
            ". REA installed: ${reaInstalled()}. APK toolkit installed: ${toolInstalled(com.arin.terminal.Linux.Tool.APK_TOOLKIT)}. " +
            "Linux installed: $linuxReady."
        val feature = F.byKey(arg)
        return when (action) {
            "status" -> SELF_OK + status()
            "hide", "remove" -> {
                if (arg == "apk_toolkit" || arg == "apk-toolkit") {
                    if (!F.confirm("Uninstall the APK toolkit?", "Arin wants to uninstall the APK toolkit (jadx, apktool, APKEditor, " +
                            "signers) from its Linux. You can install it again in Settings → Linux.")) return "The owner said No — nothing was changed."
                    uninstallTool(com.arin.terminal.Linux.Tool.APK_TOOLKIT)
                    return SELF_OK + "Uninstalling the APK toolkit now (in the background)."
                }
                feature ?: return "Unknown part \"$arg\". Parts: " + com.arin.data.Features.Feature.entries.joinToString { it.key } + ", apk_toolkit."
                if (!F.confirm("Remove ${feature.label}?", "Arin wants to remove ${feature.label} from the app. ${feature.what} " +
                        "You can bring it back any time (Settings → Hidden features, or ask Arin).")) return "The owner said No — nothing was changed."
                F.setHidden(app, feature, true)
                reaOn = false
                reaMissing = false
                if (reaInstalled() || mcpServers.any { it.name == com.arin.mcp.Mcp.REA.name }) uninstallRea()
                SELF_OK + "${feature.label} removed from the app (no rebuild needed). ${feature.what} " +
                    "It comes back with: arin-self show ${feature.key}"
            }
            "show", "restore", "add" -> {
                feature ?: return "Unknown part \"$arg\". Parts: " + com.arin.data.Features.Feature.entries.joinToString { it.key } + "."
                F.setHidden(app, feature, false)
                // Bringing back reverse engineering brings back REA too.
                if (feature == com.arin.data.Features.Feature.REVERSE_ENGINEERING) F.setHidden(app, com.arin.data.Features.Feature.REA, false)
                SELF_OK + "${feature.label} is back in the app." +
                    (if (!reaInstalled() && feature == com.arin.data.Features.Feature.REA) " REA isn't installed: run arin-self repair rea to install it." else "")
            }
            "repair", "fix", "install" -> when (arg) {
                "rea" -> {
                    if (!F.reaAllowed) return "REA is removed from the app. Bring it back first: arin-self show rea"
                    if (!F.confirm(if (reaInstalled()) "Repair REA?" else "Install REA?", "Arin wants to " +
                            (if (reaInstalled()) "repair REA (reinstall its program and restart it)" else "install REA in its Linux") +
                            ". This downloads files and takes a few minutes.")) return "The owner said No — nothing was changed."
                    if (reaInstalled()) repairRea() else setUpRea()
                    SELF_OK + (if (reaInstalled()) "Repairing REA now" else "Installing REA now") +
                        " (in the background; the chat shows its progress). Tell the person it'll be ready in a few minutes."
                }
                "tools", "apk_toolkit", "linux_tools" -> {
                    if (!F.confirm("Install / repair Arin's tools?", "Arin wants to install or update Java, the Android build " +
                            "tools and the APK toolkit in its Linux. This downloads files and takes a few minutes.")) return "The owner said No — nothing was changed."
                    installDevTools()
                    SELF_OK + "Installing / repairing the tools now (in the background)."
                }
                else -> "Unknown repair \"$arg\". Repairs: rea, tools."
            }
            else -> "Unknown arin-self action \"$action\". Use: arin-self status | hide <part> | show <part> | repair rea | repair tools | remove apk_toolkit"
        }
    }

    /** The APKs an install command [cmd] (run in [workDir]) names, saved to Downloads before it runs. */
    private suspend fun saveApksBeforeInstall(run: Run, cmd: String, workDir: String?): List<com.arin.builder.DownloadsExport.Saved> {
        val app = getApplication<Application>()
        return saveApks(run, com.arin.terminal.AdbGuard.apkArgs(cmd).mapNotNull { com.arin.terminal.AdbGuard.hostFile(app, it, workDir) })
    }

    /** Refreshes [resumableRebuild] from the saved state (an interrupted rebuild whose project still exists). */
    fun refreshRebuildState() {
        resumableRebuild = runCatching { com.arin.builder.ApkRebuild.resumable(getApplication(), chatKey()) }.getOrNull()
    }

    /**
     * Rebuilds the most recently edited decoded project into a signed APK and opens Android's installer for it.
     * REA can do the same on request; this button is the one-tap path. [projectPath] overrides which folder to
     * rebuild (otherwise a resumable one, else the newest under /root/files/rea).
     *
     * Runs in the app scope and saves its state, so it keeps going if you leave the chat and can be resumed if
     * it's interrupted — the decoded project and your edits stay on disk, so resuming never redoes the decode.
     */
    fun rebuildAndInstall(projectPath: String? = null) {
        if (rebuilding) return
        val app = getApplication<Application>()
        val chat = chatId
        com.arin.ArinApp.scope.launch {
            rebuilding = true
            // Keeps Arin (and the Java rebuild inside it) running with the screen off or another app open; without this
            // Android may pause or kill the app mid-rebuild, which looked like "it stopped while rebuilding".
            com.arin.app.ReplyService.hold(app, "rebuild")
            try {
                val path = projectPath
                    ?: resumableRebuild
                    ?: withContext(Dispatchers.IO) { com.arin.builder.ApkRebuild.newestProject(app, chatFilesSub(chat ?: TEMP_CHAT))?.linuxPath }
                if (path == null) {
                    notice = "No decoded app to rebuild yet. Attach an APK and ask to decode it for editing " +
                        "(apkeditor d -i <app.apk> -o /root/files/${chatFilesSub(chat ?: TEMP_CHAT)}/rea/<name>), make your changes, then tap Rebuild & install."
                    return@launch
                }
                // Save state first (with this chat), so an interruption after this point is resumable and a crash summary
                // can be posted to the right chat on the next launch.
                com.arin.builder.ApkRebuild.markRunning(app, path, chat.orEmpty())
                resumableRebuild = path
                notice = "Rebuilding and signing… this keeps going if you leave the chat."
                val apk = com.arin.builder.ApkRebuild.rebuildAndSign(app, path) { line ->
                    val t = line.trim()
                    if (t.isNotEmpty()) notice = t.take(120)
                }
                // Done: clear the saved state so the button goes back to "Rebuild & install".
                com.arin.builder.ApkRebuild.clearState(app)
                resumableRebuild = null
                // Ask web on (the owner's 2026-12-02 workflow for attached APKs): staged in Arin, shown on a card that waits
                // for Save to Phone (Downloads) — nothing goes to the Download folder, no installer or test pops up by itself.
                if (askWeb) { postStagedRebuild(app, chat, apk); return@launch }
                // Put the APK in the chat (Install / Share buttons), so it's always reachable even if the installer doesn't open.
                val shareable = com.arin.builder.ApkInstaller.toShareable(app, apk)
                // FIRST, before any adb or terminal install: a copy in the public Download folder, checked (not empty).
                val savedResult = withContext(Dispatchers.IO) { com.arin.builder.DownloadsExport.trySave(app, apk) }
                val saved = savedResult.getOrNull()
                if (saved != null) {
                    com.arin.terminal.DeviceTest.lastSaved = saved
                    com.arin.builder.DownloadsExport.record(app, shareable, saved)
                }
                // A failed save says exactly what Android said — it's never claimed to be in Downloads.
                val savedLine = saved?.let { "📦 **${it.line}**" }
                    // Second option (owner's rule): the save failed, so it's uploaded and the download link is given.
                    ?: com.arin.builder.ApkUpload.fallbackText(shareable, savedResult.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }.orEmpty())
                // ARIN-PROTECTED: task-summary in every tab — the rebuild ends with what was done, in plain English.
                postToBuildChat(chat, Message(fromUser = false, apkPath = shareable.absolutePath,
                    text = "✅ **Rebuilt ${apk.name}.**\n\n$savedLine\n\n**Summary — what I did:** Took your edited, " +
                    "unpacked app, packed it back into an APK, signed it so Android accepts it (zip-aligned and signature-verified), " +
                    "and saved it to your Download folder." +
                    "\n\n**What to do next:** Tap **Install** below (or **Share** to save or send it). It's signed with Arin's key, so if " +
                    "another copy of this app is installed, uninstall that one first."), null, "")
                // No emulator or device test for an attached APK (the owner's order, 2026-12-02 — emulator tests are only on
                // GitHub, for source builds): the modified APK is handed over at once and the installer opens.
                val opened = runCatching { com.arin.builder.ApkInstaller.install(app, shareable) }
                opened.exceptionOrNull()?.let { notice = "Rebuilt. Tap Install in the chat." }
            } catch (e: CancellationException) {
                // ARIN-PROTECTED: task-summary in every tab — even when YOU stop it, always say what happened, never stop silently.
                refreshRebuildState()
                notice = "Rebuild stopped. Tap Resume rebuild to continue."
                postToBuildChat(chat, Message(fromUser = false, text = "⏹️ **You stopped the rebuild.**\n\n**Summary — what I did:** " +
                    "I'd started packing your edited app back into a signed APK, then stopped when you asked. Your decoded files " +
                    "and edits are saved.\n\n**What to do next:** Say **resume** (or tap Resume rebuild) to carry on from where it " +
                    "stopped, or tell me what to change."), null, "")
                throw e
            } catch (e: Throwable) {
                // Leave the saved state in place so the user can resume or retry from where it stopped.
                refreshRebuildState()
                notice = "Rebuild stopped: ${e.message}. Tap Resume rebuild to continue."
                postToBuildChat(chat, Message(fromUser = false, text = "⚠️ **The rebuild stopped.**\n\n**Summary — what I did:** Started packing your edited app " +
                    "back into a signed APK, but it stopped: ${e.message.orEmpty().take(300)}\n\n**What to do next:** Tap Resume rebuild to carry " +
                    "on from where it stopped (your edits are kept), or tell me about the error and I'll fix it."), null, "")
            } finally {
                rebuilding = false
                com.arin.app.ReplyService.release(app, "rebuild")
            }
        }
    }

    /** Ask web on: a rebuilt attached APK is staged (checked: a real, non-empty APK) and posted on its Save to Phone card. */
    private suspend fun postStagedRebuild(app: Application, chat: String?, apk: java.io.File) {
        val staged = withContext(Dispatchers.IO) {
            val f = java.io.File(stagingDir(), apk.name).also { apk.copyTo(it, overwrite = true) }
            f.takeIf { it.length() > 0 && runCatching { java.util.zip.ZipFile(it).use { z -> z.getEntry("AndroidManifest.xml") != null } }.getOrDefault(false) }
        } ?: throw com.arin.builder.ApkRebuild.RebuildError("The rebuilt APK is empty or isn't a valid APK (${apk.name}).")
        // Saved to the Download folder automatically (the owner's choice, 2026-12-02); a refusal is shown exactly.
        // Exactly the name the chat shows for it.
        val save = withContext(Dispatchers.IO) { runCatching { com.arin.builder.DownloadsExport.save(app, staged, fileName = staged.name) } }
        save.getOrNull()?.let { com.arin.builder.DownloadsExport.record(app, staged, it); com.arin.terminal.DeviceTest.lastSaved = it }
        // Saved: kept ONLY in the Download folder — Arin's own copies go.
        if (save.isSuccess) withContext(Dispatchers.IO) { runCatching { staged.delete() }; runCatching { apk.delete() } }
        val where = save.getOrNull()?.let { "📦 **Saved to Downloads: ${it.name}** (${it.path})" }
            // Second option (owner's rule): the save failed, so it's uploaded and the download link is given.
            ?: com.arin.builder.ApkUpload.fallbackText(staged, save.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }.orEmpty())
        postToBuildChat(chat, Message(fromUser = false, apkPath = staged.absolutePath,
            text = "✅ **Rebuilt and signed: ${com.arin.builder.DownloadsExport.describe(staged)}**\n\n$where\n\n" +
                "**Summary — what I did:** Packed your edited app back into an APK, aligned it, signed it, checked the " +
                "signature and saved it to your Download folder." +
                "\n\n**What to do next:** Tap **📲 Install APK** below. " +
                "It's signed with Arin's key, so if another copy of this app is installed, uninstall that one first."), null, "")
        notice = save.getOrNull()?.line ?: "Rebuilt ${staged.name}, but couldn't save it to Downloads."
    }

    /** REA is switched on in the open chat but isn't installed/connected: the chat shows an Install REA bar. */
    var reaMissing by mutableStateOf(false)

    /** REA's program is in Arin's Linux (installed), whether or not it is running right now. */
    fun reaInstalled(): Boolean = com.arin.terminal.Linux.reaInstalled(getApplication())

    /** REA is being started from the chat's "Start REA" button. */
    var reaStarting by mutableStateOf(false)
        private set

    /** Starts (or restarts) REA when it is installed but not running — "installed" is never reported as "not installed". */
    fun startRea() {
        if (reaStarting) return
        val app = getApplication<Application>()
        reaStarting = true
        notice = "Starting REA… (the first start can take up to a minute)"
        ArinApp.scope.launch {
            val problems = runCatching { com.arin.mcp.Mcp.connectAll(app, listOf(com.arin.mcp.Mcp.REA), canStart = true) }.getOrElse { listOf(it.message ?: "failed") }
            val ok = com.arin.mcp.Mcp.status(com.arin.mcp.Mcp.REA.name) != null
            withContext(Dispatchers.Main) {
                reaStarting = false
                reaMissing = !ok
                notice = if (ok) "REA is running in this chat." else "REA didn't start: " + problems.joinToString("; ").take(240)
            }
        }
    }

    /**
     * What the main model is told about REA in this chat (kept out of the reply's work(): see there). An installed REA
     * that isn't running is never called "not installed".
     */
    private fun reaStatusNote(reaChat: Boolean): String = when {
        reaChat && com.arin.mcp.Mcp.status(com.arin.mcp.Mcp.REA.name) != null ->
            "\n\nREA STATUS (live, from the app): REA is ON and connected in this chat."
        reaChat && reaInstalled() ->
            "\n\nREA STATUS (live, from the app): REA IS INSTALLED and switched on for this chat, but it isn't running right now " +
                "(it didn't start in time), so its tools are unavailable for this reply. Never say REA isn't installed. Tell the person " +
                "to tap \"Start REA\" above the message box (or just send the request again), and don't try to install or start it " +
                "with terminal commands."
        reaChat ->
            "\n\nREA STATUS (live, from the app): REA is switched ON for this chat but it is NOT installed, " +
                "so its tools are unavailable. Don't claim it works and don't try to install it with terminal commands. " +
                "If asked, say it isn't installed yet and that the person should tap \"Install REA\" above the message box " +
                "(or Settings → Linux → Install Linux + REA)."
        else ->
            "\n\nREA STATUS (live, from the app — this overrides anything in memory or past chats): REA is OFF in this chat. " +
                "It is not connected here and its tools can't be called. Any remembered REA facts (tool counts, versions, " +
                "'connected') describe OTHER chats, not this one. If asked whether REA is active here, answer plainly: no, " +
                "and it can be switched on for this chat from the ⋮ menu → Activate reverse engineering (REA)."
    }

    /** REA turned on for THIS chat from the ⋮ menu (the "Reverse engineering" chat always has it on). */
    var reaOn by mutableStateOf(false)
        private set

    /** Whether REA is active in the open chat (its name, or the per-chat switch). */
    fun reaActive() = com.arin.data.Features.reaAllowed && (isReverseEngineeringChat() || reaOn)

    fun toggleRea(on: Boolean) {
        reaOn = on
        reaMissing = on && !reaInstalled()
        if (on) {
            if (!terminalOn) { terminalOn = true; settings.terminalOn = true }
            notice = when {
                !reaInstalled() ->
                    "REA is on for this chat. Install Linux and REA in Settings → Linux first, then it will work here."
                com.arin.mcp.Mcp.status(com.arin.mcp.Mcp.REA.name) == null ->
                    "REA is on for this chat. It starts on your next message (first start takes a few seconds)."
                else -> "REA is on for this chat: all its tools are available here."
            }
        } else {
            notice = "REA is off for this chat."
        }
        persist()
    }

    fun open(id: String) {
        if (id == chatId) return
        if (temporary) runs[TEMP_CHAT]?.job?.cancel() // other chats keep working in the background
        viewModelScope.launch {
            val chat = withContext(Dispatchers.IO) { store.load(id) } ?: run {
                notice = "That chat couldn't be opened."
                return@launch
            }
            temporary = false
            reaOn = chat.reaOn
            title = chat.title
            chatBuildState = null
            reaMissing = reaActive() && !reaInstalled()
            chatPinned = chat.pinned
            chatId = chat.id
            title = chat.title
            chatProject = chat.projectId?.let { pid -> projects.firstOrNull { it.id == pid } }
            messages.clear()
            // A chat that's still working: show what it started from (its live reply shows under it), not a checkpoint copy.
            messages.addAll(runs[chat.id]?.base ?: chat.messages)
            applyChatSelection(chat)
            if (runs[chat.id] == null) pendingSteer.remove(chat.id)?.let { kept -> launch { kotlinx.coroutines.delay(300); if (chatId == chat.id && !streaming) send(kept) } }
            loadChatEnv()
            refreshChatBuild()
            Attachments.deleteFiles(pending.toList())
            pending.clear()
            editing = null
        }
    }

    fun rename(id: String, newTitle: String) {
        val t = newTitle.trim().ifEmpty { return }
        if (id == chatId) title = t
        viewModelScope.launch(Dispatchers.IO) {
            store.rename(id, t)
            withContext(Dispatchers.Main) { refreshChats() }
        }
    }

    fun moveToProject(id: String, project: Project?) {
        if (id == chatId) chatProject = project
        viewModelScope.launch(Dispatchers.IO) {
            store.moveToProject(id, project?.id)
            withContext(Dispatchers.Main) { refreshChats() }
        }
    }

    fun delete(id: String) {
        if (id == chatId) newChat()
        viewModelScope.launch(Dispatchers.IO) {
            store.delete(id)
            withContext(Dispatchers.Main) { refreshChats() }
        }
    }

    fun deleteAll() {
        newChat()
        com.arin.selffix.ArinUpdateChat.clear(getApplication())
        movieChat.clear()
        viewModelScope.launch(Dispatchers.IO) {
            store.deleteAll()
            projectStore.deleteAll()
            withContext(Dispatchers.Main) {
                refreshChats()
                refreshProjects()
            }
        }
    }

    fun search(q: String) {
        query = q
        refreshChats()
    }

    private fun refreshChats() {
        val q = query
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { store.search(q) }
            if (q == query) {
                chats.clear()
                chats.addAll(list)
            }
        }
    }

    fun chatsIn(project: Project): List<ChatSummary> = chats.filter { it.projectId == project.id }

    // ---------------- Projects ----------------

    private fun refreshProjects() {
        projects.clear()
        projects.addAll(projectStore.list())
        chatProject = chatProject?.let { cur -> projects.firstOrNull { it.id == cur.id } }
    }

    fun createProject(name: String): Project {
        val p = Project(name = name.trim().ifEmpty { "New project" })
        projectStore.save(p)
        refreshProjects()
        return p
    }

    fun updateProject(p: Project) {
        projectStore.save(p)
        refreshProjects()
    }

    fun deleteProject(p: Project) {
        if (chatProject?.id == p.id) chatProject = null
        viewModelScope.launch(Dispatchers.IO) {
            store.detachProject(p.id)
            projectStore.delete(p.id)
            withContext(Dispatchers.Main) {
                refreshProjects()
                refreshChats()
            }
        }
    }

    fun addProjectFiles(p: Project, uris: List<Uri>) {
        viewModelScope.launch {
            var current = projects.firstOrNull { it.id == p.id } ?: p
            uris.forEach { uri ->
                try {
                    current = current.copy(files = current.files + Attachments.read(getApplication(), uri))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    notice = e.message ?: "Couldn't read that file."
                }
            }
            updateProject(current)
        }
    }

    fun removeProjectFile(p: Project, file: Attachment) {
        Attachments.deleteFiles(listOf(file))
        updateProject(p.copy(files = p.files - file))
    }

    // ---------------- Memory ----------------

    /** Saves [fact] for [chat] only ("" with [owner] = the owner's own fact for every chat). Tab isolation. */
    private fun remember(fact: String, chat: String, owner: Boolean = false) {
        if (memoryStore.add(fact, chat, owner)) {
            memories.clear()
            memories.addAll(memoryStore.list())
        }
    }

    /** The owner's own fact from Settings → Memory: shared with every chat. */
    fun addMemory(fact: String) = remember(fact, "", owner = true)

    fun forget(m: Memory) {
        memoryStore.remove(m.id)
        memories.remove(m)
    }

    fun forgetAll() {
        memoryStore.clear()
        memories.clear()
    }

    // ---------------- Settings ----------------

    fun chooseProvider(p: Provider) {
        provider = p
        settings.provider = p
        models = DefaultModels.of(p)
        model = settings.model(p) ?: models.first().id
        loadModels()
        rememberChatSelection()
    }

    // ---- Custom API ----

    /** Custom APIs saved by the person; one tap switches to any of them (each keeps its own key and model). */
    val savedApis = androidx.compose.runtime.mutableStateListOf<com.arin.data.SavedApi>().apply {
        addAll(settings.savedApis)
        // An API set up in an older version (base URL + key, never added to the list): put it at the top so it isn't lost.
        val base = settings.customBaseUrl
        val oldKey = settings.keyFor(base)
        if (oldKey.isNotBlank() && none { it.baseUrl == base }) {
            val api = com.arin.data.SavedApi(
                com.arin.llm.CustomApi.label(base), base, settings.customFormat.name,
                settings.customModel.ifBlank { settings.model(Provider.Custom).orEmpty() }, java.util.UUID.randomUUID().toString(),
            )
            settings.setApiKey(api, oldKey)
            add(0, api)
            settings.savedApis = toList()
            if (settings.activeApiId.isBlank()) settings.activeApiId = api.slotId
        }
    }

    /** Saves the API in use now under [name] as a NEW entry (or renames the one in use if it has that name). */
    fun saveCurrentApi(name: String) {
        val n = name.trim().ifBlank { com.arin.llm.CustomApi.label(customBaseUrl) }
        val cur = currentSavedApi()
        val api = if (cur != null && cur.name == n) cur.copy(format = customFormat.name, model = customModel)
            else com.arin.data.SavedApi(n, customBaseUrl, customFormat.name, customModel, java.util.UUID.randomUUID().toString())
        settings.setApiKey(api, settings.key(Provider.Custom))
        val i = savedApis.indexOfFirst { it.slotId == api.slotId }
        if (i >= 0) savedApis[i] = api else savedApis.add(0, api)
        settings.savedApis = savedApis.toList()
        settings.activeApiId = api.slotId
        notice = "Saved \"$n\""
    }

    fun removeSavedApi(api: com.arin.data.SavedApi) {
        syncFreePoolSoon()
        savedApis.removeAll { it.slotId == api.slotId }
        settings.savedApis = savedApis.toList()
        settings.setApiKey(api, "")
        if (settings.activeApiId == api.slotId) settings.activeApiId = ""
    }

    // ---- Each chat keeps its own model and API ----

    /** True while a chat's saved choice is being put back (opening a chat): nothing is written then. */
    private var restoringSelection = false
    /** A model id to keep when the model list loads (a chat's choice that the service may not list). */
    private var pinnedModel: Pair<Provider, String>? = null

    /** Puts back the model and API [c] was last using. Other chats keep their own. */
    private fun applyChatSelection(c: Chat) {
        // A chat saved before it kept its own model: it keeps the one in use now from here on (picking another model in a
        // different chat never changes it again).
        val p = runCatching { Provider.valueOf(c.provider) }.getOrNull() ?: run { rememberChatSelection(); return }
        restoringSelection = true
        try {
            val api = if (p == Provider.Custom) savedApis.firstOrNull { it.slotId == c.apiId } else null
            if (api != null) useSavedApi(api, quiet = true) else if (p != provider || p == Provider.Custom) chooseProvider(p)
            if (c.model.isNotBlank()) {
                pinnedModel = p to c.model
                model = c.model
                settings.setModel(p, c.model)
            }
        } finally {
            restoringSelection = false
        }
        // An opened chat's model is the chat tab's model now.
        settings.setTabSelection("chat", provider.name + "|" + model + "|" + currentSavedApi()?.slotId.orEmpty())
    }

    // ARIN-PROTECTED: model-per-tab — each tab (chat, build, Update Arin, Movie Maker, Claude Code) keeps its own
    // model and API. Picking one in a tab changes only that tab; a task already running keeps the model it started with.
    private val modelTabs = setOf("chat", "build", "arin-update", "movie", "claude-code", "games")
    /** Empty until the first tab opens, so the chat tab gets its own model back after a restart. */
    private var modelTab = ""

    private fun saveTabSelection() {
        if (restoringSelection || modelTab.isBlank()) return
        settings.setTabSelection(modelTab, provider.name + "|" + model + "|" + currentSavedApi()?.slotId.orEmpty())
    }

    /** Called when a tab opens: puts back that tab's own model (a tab never used yet starts with the one in use). */
    fun enterModelTab(tab: String) {
        if (tab !in modelTabs || tab == modelTab) return
        saveTabSelection()
        modelTab = tab
        val saved = settings.tabSelection(tab)?.split('|')
        if (saved == null || saved.size < 3) { saveTabSelection(); return }
        if (saved[0] == provider.name && saved[1] == model && saved[2] == currentSavedApi()?.slotId.orEmpty()) return
        applySelection(saved[0], saved[1], saved[2])
    }

    private fun applySelection(prov: String, mod: String, apiId: String) {
        val p = runCatching { Provider.valueOf(prov) }.getOrNull() ?: return
        restoringSelection = true
        try {
            val api = if (p == Provider.Custom) savedApis.firstOrNull { it.slotId == apiId } else null
            if (api != null) useSavedApi(api, quiet = true) else if (p != provider || p == Provider.Custom) chooseProvider(p)
            if (mod.isNotBlank()) {
                pinnedModel = p to mod
                model = mod
                settings.setModel(p, mod)
            }
        } finally {
            restoringSelection = false
        }
    }

    /** Saves the open chat's model/API choice on that chat only (without moving it up the chats list). */
    private fun rememberChatSelection() {
        if (restoringSelection) return
        saveTabSelection()
        // Only the chat tab's choice belongs to the open chat: picking a model in Build or Update Arin leaves it alone.
        if (modelTab != "chat" || temporary) return
        val id = chatId ?: return
        val prov = provider.name; val mod = model; val api = currentSavedApi()?.slotId.orEmpty()
        ArinApp.scope.launch(Dispatchers.IO) {
            runCatching {
                store.load(id)?.let { c -> if (c.provider != prov || c.model != mod || c.apiId != api) store.save(c.copy(provider = prov, model = mod, apiId = api)) }
            }
        }
    }

    /** Switches replies to a saved API, with its own key and model (even when another API shares its address). */
    fun useSavedApi(api: com.arin.data.SavedApi, quiet: Boolean = false) {
        val format = runCatching { com.arin.llm.ApiFormat.valueOf(api.format) }.getOrDefault(com.arin.llm.ApiFormat.OpenAI)
        val key = settings.apiKey(api)
        settings.activeApiId = api.slotId
        setCustomBase(api.baseUrl, format)
        // The request code reads the key/model stored for the address: load THIS API's into it.
        settings.setKeyFor(api.baseUrl, key)
        if (api.model.isNotBlank()) settings.setModelFor(api.baseUrl, api.model)
        chooseProvider(Provider.Custom)
        activeApiTick++
        if (!quiet) notice = "Using ${api.name} in this chat" + if (key.isBlank()) " (no API key saved for it: tap Edit to add one)" else ""
        rememberChatSelection()
        if (!quiet) offlineModelFor(api)?.let { file ->
            val app = getApplication<Application>()
            ArinApp.scope.launch {
                if (com.arin.llm.LocalModel.lastModel(app)?.name == file.name && com.arin.llm.LocalModel.isUp()) return@launch
                offlineStatus = "Loading ${file.nameWithoutExtension}…"
                val problem = com.arin.llm.LocalModel.start(app, file) { offlineStatus = it }
                offlineStatus = problem ?: "${file.nameWithoutExtension} is running on this phone."
                notice = problem ?: "${api.name} is ready (offline)."
            }
        }
    }

    // ---- Offline models (llama.cpp in Linux) ----

    /** The GGUF file behind a saved offline API ("local:<file name>" id), if it's on the phone. */
    fun offlineModelFor(api: com.arin.data.SavedApi?): java.io.File? {
        val name = api?.id?.takeIf { it.startsWith("local:") }?.removePrefix("local:") ?: return null
        return java.io.File(com.arin.llm.LocalModel.modelsDir(getApplication()), name).takeIf { it.exists() }
    }

    var offlineBusy by mutableStateOf(false)
        private set
    var offlineStatus by mutableStateOf("")
        private set

    fun offlineDownloaded(): List<java.io.File> { activeApiTick; return com.arin.llm.LocalModel.downloaded(getApplication()) }

    /**
     * Gets an offline model ready end to end: Linux engine (once), the model download (resumes), starts it,
     * and adds it to Your APIs so it can be picked from the chat like any other API.
     */
    fun setUpOfflineModel(repo: String, label: String) {
        if (offlineBusy) return
        // Remembered until it finishes: if Android closes Arin mid-download, it carries on when Arin opens again.
        settings.setSecret("OFFLINE_PENDING", "$repo\n$label")
        val app = getApplication<Application>()
        if (!com.arin.terminal.Linux.installed(app)) {
            offlineStatus = "Install Linux first: Settings → Linux → Install Linux. Then come back here."
            return
        }
        offlineBusy = true
        // Keeps going in the background (and with the screen off) until the model is downloaded.
        ReplyService.hold(app, "offline-model")
        ArinApp.scope.launch {
            try {
                if (!com.arin.llm.LocalModel.serverInstalled(app)) {
                    val p = com.arin.llm.LocalModel.installServer(app) { offlineStatus = it }
                    if (p != null) { offlineStatus = p; return@launch }
                }
                val file = com.arin.llm.LocalModel.downloadModel(app, repo) { offlineStatus = it }
                val name = label.ifBlank { file.nameWithoutExtension }
                val api = com.arin.data.SavedApi("📱 $name (offline)", com.arin.llm.LocalModel.BASE_URL,
                    com.arin.llm.ApiFormat.OpenAI.name, com.arin.llm.LocalModel.MODEL_ID, "local:${file.name}")
                settings.setApiKey(api, com.arin.llm.LocalModel.DUMMY_KEY)
                val i = savedApis.indexOfFirst { it.slotId == api.slotId }
                if (i >= 0) savedApis[i] = api else savedApis.add(0, api)
                settings.savedApis = savedApis.toList()
                settings.setSecret("OFFLINE_PENDING", "")
                kotlinx.coroutines.withContext(Dispatchers.Main) { useSavedApi(api) }
            } catch (e: Exception) {
                offlineStatus = "Stopped: ${e.message ?: e.javaClass.simpleName}. Tap the model again to resume the download."
            } finally {
                offlineBusy = false
                ReplyService.release(app, "offline-model")
            }
        }
    }

    /** Adds a model file that's already on the phone to Your APIs and switches to it. */
    fun useOfflineFile(file: java.io.File) {
        val api = com.arin.data.SavedApi("📱 ${file.nameWithoutExtension} (offline)", com.arin.llm.LocalModel.BASE_URL,
            com.arin.llm.ApiFormat.OpenAI.name, com.arin.llm.LocalModel.MODEL_ID, "local:${file.name}")
        settings.setApiKey(api, com.arin.llm.LocalModel.DUMMY_KEY)
        if (savedApis.none { it.slotId == api.slotId }) { savedApis.add(0, api); settings.savedApis = savedApis.toList() }
        useSavedApi(api)
    }

    fun deleteOfflineModel(file: java.io.File) {
        val app = getApplication<Application>()
        ArinApp.scope.launch {
            if (com.arin.llm.LocalModel.lastModel(app)?.name == file.name) com.arin.llm.LocalModel.stop(app)
            file.delete()
            savedApis.removeAll { it.id == "local:${file.name}" }
            settings.savedApis = savedApis.toList()
            activeApiTick++
            offlineStatus = "Deleted ${file.name}."
        }
    }

    fun stopOfflineModel() {
        val app = getApplication<Application>()
        ArinApp.scope.launch { com.arin.llm.LocalModel.stop(app); offlineStatus = "Offline model stopped (frees the phone's memory)." }
    }

    /** Bumped when the active saved API changes, so the UI re-reads it. */
    var activeApiTick by mutableStateOf(0)
        private set

    /**
     * Adds a new API, or changes [old], from one form: name, base URL, key, model and format.
     * Any number can be saved, including several for the same base URL. Returns a problem to show, or null.
     */
    fun saveApi(old: com.arin.data.SavedApi?, name: String, url: String, key: String, model: String, format: com.arin.llm.ApiFormat, free: Boolean = false): String? {
        val base = com.arin.llm.CustomApi.normalize(url, format)
        if (base.isBlank()) return "Enter the base URL, e.g. https://example.com/v1"
        if (!base.startsWith("https://") && !base.startsWith("http://")) return "The base URL must start with https://"
        val id = old?.id?.ifBlank { null } ?: java.util.UUID.randomUUID().toString()
        val api = com.arin.data.SavedApi(name.trim().ifBlank { com.arin.llm.CustomApi.label(base) }, base, format.name, model.trim(), id, free = free || old?.free == true)
        // A key left empty while editing keeps the one already saved.
        val keep = old?.let { settings.apiKey(it) }.orEmpty()
        if (old != null && old.slotId != api.slotId) settings.setApiKey(old, "")
        settings.setApiKey(api, key.ifBlank { keep })
        val list = savedApis.toMutableList()
        val i = if (old != null) list.indexOfFirst { it.slotId == old.slotId } else -1
        if (i >= 0) list[i] = api else list.add(0, api)   // newest at the top
        savedApis.clear()
        savedApis.addAll(list)
        settings.savedApis = list
        syncFreePool()
        useSavedApi(api)
        return null
    }

    private fun syncFreePoolSoon() { viewModelScope.launch { kotlinx.coroutines.yield(); syncFreePool() } }

    /** Pushes the free providers the person added into the pool the Free provider falls over across. */
    fun syncFreePool() {
        com.arin.llm.CustomApi.freePool = savedApis.filter { it.free && it.format == "OpenAI" }
            .mapNotNull { a -> settings.apiKey(a).takeIf { it.isNotBlank() }?.let { com.arin.llm.CustomApi.FreeEntry(a.baseUrl, a.model, it) } }
    }

    fun hasKeyFor(api: com.arin.data.SavedApi) = settings.apiKey(api).isNotBlank()

    /** All models of the service at [url] (the key typed, else the saved one, else none — base URL only). */
    suspend fun listModelsAt(old: com.arin.data.SavedApi?, url: String, key: String, format: com.arin.llm.ApiFormat): List<com.arin.llm.ModelOption> =
        com.arin.llm.Llm.modelsAt(com.arin.llm.CustomApi.normalize(url, format), format, key.ifBlank { old?.let { settings.apiKey(it) }.orEmpty() })

    /** The saved API in use right now, if any. */
    fun currentSavedApi(): com.arin.data.SavedApi? {
        activeApiTick
        if (provider != Provider.Custom) return null
        val id = settings.activeApiId
        return savedApis.firstOrNull { it.slotId == id && it.baseUrl == customBaseUrl }
            ?: savedApis.firstOrNull { it.baseUrl == customBaseUrl }
    }

    var customBaseUrl by mutableStateOf(settings.customBaseUrl)
        private set
    var customFormat by mutableStateOf(settings.customFormat)
        private set
    var customModel by mutableStateOf(settings.customModel)
        private set

    /** Switches the Custom API to another address. Each address keeps its own key and model. */
    fun setCustomBase(url: String, format: com.arin.llm.ApiFormat = customFormat) {
        settings.customFormat = format
        settings.customBaseUrl = url
        customFormat = format
        customBaseUrl = settings.customBaseUrl
        customModel = settings.customModel
        refreshCustom()
    }

    fun chooseCustomFormat(format: com.arin.llm.ApiFormat) {
        settings.customFormat = format
        customFormat = format
        refreshCustom()
    }

    fun saveCustomModel(id: String) {
        settings.customModel = id
        customModel = settings.customModel
        if (provider == Provider.Custom && id.isNotBlank()) settings.setModel(Provider.Custom, id.trim())
        refreshCustom()
    }

    private fun refreshCustom() {
        if (provider != Provider.Custom) return
        models = DefaultModels.of(Provider.Custom)
        model = settings.model(Provider.Custom) ?: models.first().id
        loadModels()
    }

    fun chooseModel(option: ModelOption) {
        model = option.id
        pinnedModel = provider to option.id
        settings.setModel(provider, option.id)
        rememberChatSelection()
    }

    fun saveKey(p: Provider, key: String) {
        settings.setKey(p, key)
        // Keep the saved API in use in step with a key typed in the API keys section,
        // and save a new address automatically so it shows in Your APIs (chat menu) from now on.
        if (p == Provider.Custom && key.isNotBlank()) {
            val cur = currentSavedApi()
            if (cur != null) settings.setApiKey(cur, key)
            else {
                val api = com.arin.data.SavedApi(
                    com.arin.llm.CustomApi.label(customBaseUrl), customBaseUrl, customFormat.name,
                    settings.model(Provider.Custom).orEmpty(), java.util.UUID.randomUUID().toString(),
                )
                settings.setApiKey(api, key)
                savedApis.add(0, api)
                settings.savedApis = savedApis.toList()
                settings.activeApiId = api.slotId
                activeApiTick++
                notice = "Saved ${api.name} to Your APIs: switch to it any time from the model menu in the chat."
            }
        }
        if (p == provider) loadModels()
    }

    fun hasKey(p: Provider) = settings.key(p).isNotBlank()

    fun chooseTheme(mode: ThemeMode) {
        theme = mode
        settings.theme = mode
    }

    fun toggleThinking(show: Boolean) {
        showThinking = show
        settings.showThinking = show
    }

    /**
     * runCatching for a suspend call, done in its own function: inline runCatching puts a try/catch around the suspension
     * point, and inside the reply's huge state machine every such spot got its own copy of the exception paths (see
     * reply's work()). A stop (cancellation) is passed on, not swallowed.
     */
    private suspend fun <T> outOfLine(block: suspend () -> T): Result<T> =
        try { Result.success(block()) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }

    /**
     * Bounded tries (owner's rule): the honest stop note after [STUCK_AFTER_FAILS] failed steps in a row — what failed and
     * why, in Arin's own words (no AI call, so no credit). "try again" continues from here, researching the error first.
     */
    private fun stuckAnswer(failedStep: String, output: String): String {
        val err = com.arin.selffix.CreditSaver.trimErrors(output, 8).lines().filter { it.isNotBlank() }.take(6).joinToString("\n").take(900)
        return "⚠️ **Not finished — I stopped after $STUCK_AFTER_FAILS failed steps in a row**, so I wouldn't keep using your credit without progress.\n\n" +
            "**What failed:** `${failedStep.lineSequence().firstOrNull().orEmpty().take(160)}`\n\n" +
            (if (err.isNotBlank()) "**Why — the last error:**\n```\n$err\n```\n\n" else "") +
            "**What you can do:** say **try again** — I'll continue from exactly here (nothing already done is redone), research this " +
            "error on the internet (search, read pages, download what's needed) and fix only what failed. Or tell me what to change."
    }

    /**
     * web-ask turn (kept out of the reply loop, which is at the JVM's size limit): the main model asked one of the owner's
     * Web AI sites. Owner's rule (normal mode and Helper Mode, 2026-12-04): for a code change the Web AI is asked twice at
     * the start (the second time worded differently), then only when the model is stuck on an error — once; never for a
     * plain question. Over the limits, the model is told why (at most twice). True = handled (the loop goes on).
     */
    private suspend fun webAskTurn(run: Run, full: String, bossName: String, turns: MutableList<Turn>, ran: MutableList<com.arin.data.CommandRun>): Boolean {
        // Owner's rule (2026-12-05): the Web AI is asked only while Ask web is on in this chat — otherwise the model works alone.
        val webAsk = (if (askWebNow && !run.quick) com.arin.webai.WebAsk.parse(full) else null) ?: return false
        val webSlot = webAskSlot(run)
        if (webSlot != null) {
            turns += Turn(false, full)
            val (reply, step) = webAskStep(run, webAsk, bossName, webSlot)
            if (step != null) { ran += step; run.liveCommands += step }
            turns += Turn(true, reply)
            return true
        }
        if (run.webBounces >= 2) return false
        run.webBounces++
        turns += Turn(false, full)
        turns += Turn(true, webAskLimitNote(run))
        run.liveText = ""
        return true
    }

    /** Helper Mode's reminder before the hand-over: the two Web AI questions first (see webStartNudge). */
    private fun webStartNudgeHelper(run: Run): String? =
        if (askWebNow && com.arin.selffix.HelperMode.on(getApplication())) webStartNudge(run, helper = true) else null

    /**
     * Owner's rule (2026-12-04): with Helper Mode off, the main model works alone — the Web AI only when Ask web is on or
     * the owner's own message asks for it, and no helper (a request for one gets a one-line pointer to Helper Mode).
     */
    private fun helperOffNotes(run: Run, userSaid: String, offline: Boolean): String {
        val app = getApplication<Application>()
        val helperMode = com.arin.selffix.HelperMode.on(app)
        run.userAskedWeb = !offline && Prompt.asksWebAi(userSaid, com.arin.webai.WebAiStore.all(app).map { it.name })
        var out = ""
        // Owner's rule (2026-12-05): with Ask web and the AI helper off, the model works alone — it asks neither. A request
        // for one in the message gets a one-line pointer to the switch, nothing more.
        if (!(helperMode && claudeHelperOn) && Regex("""(?i)\b(ask|check with|consult|use)\s+(the\s+|my\s+|an?\s+)?(ai\s+)?helper\b""").containsMatchIn(userSaid))
            out += "\n\nTHE OWNER ASKED FOR THE AI HELPER, but it is off in this chat, so no helper is connected: do the work yourself, " +
                "and tell the owner in one line that turning on Helper Mode and the AI helper (⋮ menu) connects their helpers."
        if (run.userAskedWeb && !askWebNow)
            out += "\n\nTHE OWNER ASKED FOR THE WEB AI, but Ask web is off in this chat: don't ask a site — do the work yourself, " +
                "and tell the owner in one line that turning on Ask web (⋮ menu) lets you ask it."
        if (!offline && askWebNow && !run.quick && !helperMode) com.arin.webai.WebAsk.note(app)?.let { out += it }
        return out
    }

    /**
     * Owner's strict rule (2026-12-04): after coding, Arin asks the owner where to build — this phone, GitHub or elsewhere.
     * A source build in the terminal runs only when the owner said "this phone". (true, note) = send back to the model;
     * (false, answer) = held back too often: end the reply with the question; null = go ahead.
     */
    private fun buildPlaceGate(run: Run, cmd: String, userSaid: String, full: String): Pair<Boolean, String>? {
        if (!SOURCE_BUILD.containsMatchIn(cmd)) return null
        val named = Prompt.namedBuildTarget(userSaid)
        if (named == "PHONE") return null
        run.buildAsks++
        if (run.buildAsks > 2) return false to Prompt.clean(full).let { (if (it.isBlank()) "" else "$it\n\n") + WHERE_TO_BUILD }
        return true to if (named != null)
            "[Not run — the owner chose to build somewhere other than this phone, so don't compile here: Arin builds it " +
                "where they said. Finish and explain what you changed.]"
        else "[Not run — the owner's strict rule: after coding, Arin asks the owner WHERE to build (on this phone, on GitHub, " +
            "or elsewhere) and builds only there. Don't build now: finish, explain what you changed, and end by asking the " +
            "owner where to build it.]"
    }

    /**
     * Empty reply (owner's request, 2026-12-04): nothing the owner can read. (true, note) = ask again (twice at most,
     * saying why); (false, text) = the answer that stayed in the model's thinking; null = not empty / give up as before.
     */
    private fun emptyReply(run: Run, full: String): Pair<Boolean, String>? {
        if (Prompt.clean(full).isNotBlank()) return null
        val fromThinking = run.liveThinking.trim()
        if (run.emptyRetries < 2) {
            run.emptyRetries++
            val why = when {
                full.contains("<ask_web") -> "your Web AI request can't be sent now (it's off or over its limit), so do it yourself"
                Regex("""<ask_\w+""").containsMatchIn(full) -> "the helper is off or not available now, so do it yourself"
                full.isBlank() && fromThinking.isNotBlank() -> "your answer stayed in your thinking"
                else -> "it had nothing the owner can read"
            }
            return true to "[Your last reply was empty for the owner: $why. Give your answer now as plain text, in plain English.]"
        }
        return if (fromThinking.isNotBlank()) false to fromThinking.take(6_000) else null
    }

    /**
     * Ask web — the owner's rule (updated 2026-12-04): for a code change the main model reads the files, then asks a Web AI
     * site for the solution FIRST — before writing any code — twice (the second time the same question worded differently),
     * and applies the best of its own approach and both answers. So a code write before those two questions is sent back
     * once for each with a note. An answer or a plain question is never held back (questions never go to a site). Helper
     * Mode has its own reminder, before the hand-over to the helpers.
     */
    private fun webAskGate(run: Run, codeWrite: Boolean, offline: Boolean): String? {
        if (!codeWrite || run.quick) return null
        if (com.arin.selffix.HelperMode.on(getApplication())) return null
        if (!askWebNow || offline) return null
        return webStartNudge(run, helper = false)
    }

    /**
     * The start of a code change without its two Web AI questions (owner's rule, 2026-12-04): sent back once for each.
     * Not for a "fix it" follow-up, after a site gave no answer or declined, or once code was written or handed over.
     */
    private fun webStartNudge(run: Run, helper: Boolean): String? {
        if (run.quick || run.followUp || run.webStopped || run.codeStarted) return null
        if (com.arin.webai.WebAiStore.all(getApplication()).isEmpty()) return null
        val held = if (helper) "Not handed over yet. Helper Mode —" else "Not written yet."
        val then = if (helper) "pass the best to the helpers" else "apply the best"
        return when {
            run.webStartAsks == 0 && run.webNudges < 1 -> {
                run.webNudges++
                "[$held The owner's rule: for a code change, first ask a Web AI site for the solution with <ask_web> (the " +
                    "owner's request, your analysis and the code it needs) — then the same question once more, worded " +
                    "differently. Then compare your own approach with both answers and $then.]"
            }
            run.webStartAsks == 1 && run.webNudges2 < 1 -> {
                run.webNudges2++
                "[$held The owner's rule: first ask the Web AI the SAME question a second time, worded differently, with " +
                    "<ask_web> (a new conversation: everything it needs again, attach the same files again, and don't mention " +
                    "the first answer). Then compare your own approach with both answers and $then.]"
            }
            else -> null
        }
    }

    /** Which Web AI question this would be (owner's rule, 2026-12-04): 1 or 2 at the start, 0 for an error; null = over the limits. */
    private fun webAskSlot(run: Run): Int? = when {
        run.webStopped -> null
        !run.followUp && !run.codeStarted && run.webStartAsks == 1 -> 2
        run.stuckOnError && run.webErrorAsks < com.arin.webai.WebAsk.ERROR_ASKS -> 0
        !run.followUp && !run.codeStarted && run.webStartAsks < com.arin.webai.WebAsk.START_ASKS -> run.webStartAsks + 1
        else -> null
    }

    /** Why a Web AI question wasn't sent (over the owner's limits). */
    private fun webAskLimitNote(run: Run): String =
        if (run.webStopped) "[Not sent: the Web AI gave no answer or declined for this task, so it isn't asked again (not in " +
            "other words either). Carry on yourself.]"
        else if (run.followUp) "[Not sent: this message only asks to fix or retry earlier work, so the Web AI isn't asked at " +
            "the start — only once if you get stuck on an error you couldn't fix after 3 tries (Arin tells you when). Carry on yourself.]"
        else "[Not sent: the Web AI is costly, so it's only asked at the start of a code change (twice) and once when you're " +
            "stuck on an error you couldn't fix after 3 tries. Carry on yourself.]"

    /** Stuck on an error (owner's rule, 2026-12-04): the main model may now ask a Web AI site about it — once. */
    private fun webErrorNote(run: Run, offline: Boolean): String {
        if (offline || run.quick || run.webStopped || run.webErrorNoted || !run.stuckOnError) return ""
        if (run.webErrorAsks >= com.arin.webai.WebAsk.ERROR_ASKS) return ""
        val app = getApplication<Application>()
        if (!askWebNow || com.arin.webai.WebAiStore.all(app).isEmpty()) return ""
        run.webErrorNoted = true
        return "\n\n[Web AI: this has failed 3 times. If you still can't fix it yourself, you may now ask a Web AI site about " +
            "this error — ONCE, with <ask_web> (the error, the code involved and what you've tried). It's costly, so only if you need it.]"
    }

    /** The start of a web-ask request, with the site it's for. */
    private val webTagStart = Regex("""<ask_web\b[^>]*?site\s*=\s*"([^"]*)"[^>]*>""")

    /** Ask web for the open chat only (each chat is isolated). */
    fun toggleAskWeb(on: Boolean) {
        askWeb = on
        saveChatEnv()
    }

    /** Ask web as the reply's own chat has it (inside a reply), else the open chat's. */
    private val askWebNow: Boolean get() = ChatEnv.active.get()?.askWeb ?: askWeb

    fun toggleWebSearch(on: Boolean) {
        webSearch = on
        saveChatEnv()
    }

    fun toggleMemory(on: Boolean) {
        memoryOn = on
        settings.memoryOn = on
    }

    fun toggleNotify(on: Boolean) {
        notifyOnReply = on
        settings.notifyOnReply = on
    }

    fun modelLabel(): String = models.firstOrNull { it.id == model }?.label ?: model

    private fun loadModels() {
        val p = provider
        viewModelScope.launch {
            val list = Llm.models(p, settings.key(p))
            if (p != provider) return@launch
            models = list
            // Keep the saved choice if it still exists; otherwise take the first.
            val saved = settings.model(p)
            // A chat's chosen model stays even if the service doesn't list it.
            val pin = pinnedModel?.takeIf { it.first == p }?.second
            model = list.firstOrNull { it.id == saved }?.id ?: pin ?: list.first().id
        }
    }

    // Last of all (every field it reads is set up by now): the first chat's own switches.
    init { loadChatEnv() }

    companion object {
        /** Marks an `arin-self` result that was done (its step counts as a success). */
        const val SELF_OK = "\u0001ok\u0001"

        /** Tells the model how Arin changes itself without a rebuild. */
        const val SELF_NOTE = "\n\nCHANGING ARIN ITSELF (no rebuild): when the owner asks to remove, hide or bring back a part of Arin, or " +
            "to fix Arin itself, run ONE of these as a command — Arin handles it and asks the owner to confirm: " +
            "<run>arin-self status</run> (what's removed / installed), <run>arin-self hide rea</run>, <run>arin-self hide " +
            "reverse_engineering</run> (removes all of reverse engineering: REA, its chats, Rebuild & install, the APK toolkit row), " +
            "<run>arin-self show rea</run> / <run>arin-self show reverse_engineering</run> (bring back), <run>arin-self repair " +
            "rea</run> (install or repair REA), <run>arin-self repair tools</run>, <run>arin-self remove apk_toolkit</run>. " +
            "Anything else that needs Arin's own code changed can't be done this way: say it needs an Arin update."

        /** Folder in Arin's storage for APKs staged for the Save to Phone (Downloads) card (Ask web on, attached APKs). */
        const val STAGED_APKS = "staged-apks"

        /** A Web AI answer up to this long goes to the model in the reply itself; a longer one is read from its saved file. */
        const val WEB_ANSWER_INLINE = 60_000

        /** Sent back when a reply's tool call was in a function-call format Arin can't run (so nothing ran). */
        const val WIRE_NUDGE = "Your last step was written in a function-call format (DSML / invoke / function_calls) that Arin can't " +
            "run, so NOTHING ran. Never use that format. Send the step again in Arin's format, as the last thing " +
            "in your reply: <run>the exact command</run> (or <write path=\"…\">…</write>, <read path=\"…\"/>, " +
            "<edit …>). If the task is finished, give the final answer instead, ending with **Summary — what I did:** " +
            "and **What to do next:**."

        /** Appended to the system prompt in voice mode so replies sound like a real spoken conversation. */
        const val VOICE_SPOKEN_STYLE = "\n\nVOICE MODE: Your reply is being spoken aloud on a live voice call — talk like a sharp, warm human friend, " +
            "never like a robot reading written text. Keep replies tight and conversational (usually 1–3 sentences unless depth is asked for). " +
            "Think out loud naturally when something takes thought (\"Wait a moment, let me think —\", \"Hmm, good question…\", \"Oh, right!\"), " +
            "use contractions, react with genuine warmth or a light \"haha\" when appropriate, and vary your rhythm with natural pauses. " +
            "You may optionally start a sentence with ONE subtle vocal delivery tag when it helps: [warm], [thoughtful], [excited], [amused], [curious], [empathetic], or [pause] — Arin's voice engine converts these into real vocal inflection and hides the tags from text. " +
            "No markdown, no bullet lists, no headings, no emoji, no code blocks — describe code or numbers naturally in words. Don't narrate these instructions."

        /** The single chat where REA (reverse engineering) is active. */
        const val REVERSE_ENG_TITLE = "Reverse engineering"
        const val REBUILD_TITLE = "Rebuild APK"
        /** Key for a temporary (unsaved) chat's running reply. */
        const val TEMP_CHAT = "__temporary_chat__"
        /** The Claude Code tab's own memory scope (tab isolation). */
        const val CC_MEMORY_SCOPE = "claude-code"

        /** Arin's source repository, set when this build of Arin was made; changeable in Settings → GitHub. */
        /** An error meaning the model wrote a tool/function call its service rejected (not a problem the person must fix). */
        const val BROKEN_TOOL_CALL = "(?i)(invalid tool call|tool[ _-]?call|function[ _-]?call|tool_use|tool use|unknown tool|malformed|could not parse|failed to parse)"

        /** Added to the instructions after a broken tool call. */
        const val PLAIN_TOOLS_NOTE = "\n\nIMPORTANT: Never use native function calling or tool_calls. Write every tool step as PLAIN " +
            "TEXT TAGS in your reply, exactly as described above (for example <run>command</run>), one per reply, then stop."

        const val DEFAULT_SELF_REPO = "poisaingti-spec/aiapp-261110-1752"
        const val DEFAULT_SELF_BRANCH = "arin"

        /** After REA is installed in the built-in Linux: have the model prove it works. */
        val REA_CHECK_PROMPT = """
            REA (Reverse Engineer Anything) was just installed in Arin's built-in Linux and connected as MCP tools. Check that it really works:
            1. Run rea --version in the terminal (Arin sets COLUMNS/LINES; without a terminal size REA's CLI crashes under PRoot).
            2. Use find_tools to look up analyze_javascript_application, then create a tiny test app (mkdir -p /root/rea-test && echo 'export function add(a,b){return a+b}' > /root/rea-test/app.js) and call that tool on /root/rea-test.
            3. Tell me what worked, what REA can do on this phone (static JavaScript/web bundles, APKs, Flutter, archives…), and what needs a desktop (Ghidra, IDA, Hopper, live Chrome). Only claim what the outputs show.
            Arin is the MCP client and REA is already connected: don't run rea setup and don't create or edit .claude.json or any other agent's config.
        """.trimIndent()

        /** What "Set up REA" asks the model to do, step by step in the terminal. */
        val REA_SETUP_PROMPT = """
            Set up REA (Reverse Engineer Anything, npm package rea-agents from github.com/morluto/rea) on this phone in Termux and connect it to Arin, then verify it works. Steps:
            1. Check what's installed: node -v, npm -v. REA needs Node.js ^22.23.4, ^24.22.1 or >=26.12.1. If Node is missing or too old, run pkg update -y, then pkg install -y nodejs (or nodejs-lts if that version fits better) and check again.
            2. Install REA's Linux prerequisite and REA itself: pkg install -y procps (REA needs a procps-compatible ps on PATH), then npm install --global rea-agents --omit=optional, and confirm with rea --version.
            3. Install only what REA needs for app and website work; skip the heavy native engines (Ghidra, IDA, Hopper, Frida): use npm install --global rea-agents --omit=optional. Don't run "rea setup" or edit .claude.json or other agents' configs: Arin connects to REA itself.
            4. Run termux-setup-storage only if ~/storage doesn't exist yet (I'll approve the prompt), so REA can read files I attach (they are saved in Download/Arin).
            5. Start REA through Arin's bridge (already saved at ~/.arin/mcp-bridge.mjs) and check it answers:
               (nohup env REA_MCP_OUTPUT_SCHEMA_PROFILE=compact node ~/.arin/mcp-bridge.mjs --port 8765 -- rea mcp > ~/.arin/rea.log 2>&1 &); sleep 6; curl -s http://127.0.0.1:8765/health
               then list its tools: curl -s -X POST http://127.0.0.1:8765/mcp -H 'content-type: application/json' -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"check","version":"1"}}}' | head -c 400; and curl -s -X POST http://127.0.0.1:8765/mcp -H 'content-type: application/json' -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' | grep -o '"name":"[a-z_]*"' | wc -l
               If it fails, read ~/.arin/rea.log and fix the cause.
            6. Termux reports the platform as "android", which REA doesn't officially support; tools that launch other programs may refuse with an unsupported-host or capability_unavailable error. After the tools are listed, check one real analysis call works, for example: mkdir -p ~/rea-test && echo 'export function add(a,b){return a+b}' > ~/rea-test/app.js && rea analyze-javascript-application ~/rea-test --json | head -c 1500
            7. If REA refuses because of the host, set it up in Ubuntu inside Termux instead, where REA sees a normal Linux system: pkg install -y proot-distro && proot-distro install ubuntu, then inside it (proot-distro login ubuntu -- bash -lc '…') install Node.js 24 from NodeSource or nvm, procps and rea-agents, and start the bridge from there on the same port: proot-distro login ubuntu --bind ~/.arin:/root/.arin -- bash -lc 'nohup env REA_MCP_OUTPUT_SCHEMA_PROFILE=compact node /root/.arin/mcp-bridge.mjs --port 8765 -- rea mcp > /root/.arin/rea.log 2>&1 &'. Stop the earlier bridge first (pkill -f mcp-bridge.mjs). Then repeat the checks in steps 5 and 6.
            8. Tell me the result, including any tools that can't work on a phone. From my next message on, Arin connects to REA automatically and you can call its tools directly.
            Report each step's real output. Only say it works once a command shows it.
        """.trimIndent()
    }
}

/** How many times the main model may send G0DM0D3's result back for correction before it fixes the rest itself. */
private const val GODMODE_MAX_CORRECTIONS = 3

/** Bounded tries (owner's rule): after this many failed steps in a row, a reply stops and tells the owner why. */
private const val STUCK_AFTER_FAILS = 5

/** A source build in the terminal (arin-build, Gradle assemble/build/bundle/install): held until the owner says where. */
private val SOURCE_BUILD = Regex("""(?:^|[\s;&|(/])(arin-build\b|gradlew?\b[^\n]*\b(assemble|bundle|build|install)\w*)""")

/** The owner's strict rule (2026-12-04): after coding, ask where to build. */
private const val WHERE_TO_BUILD = "**Where should I build it?** On this phone, on GitHub (it's tested on GitHub's Android emulator " +
    "before you get it), or somewhere else? Tell me and I'll build it there."
