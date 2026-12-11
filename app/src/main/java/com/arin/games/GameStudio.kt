package com.arin.games

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.arin.ArinApp
import com.arin.builder.BuildAgent
import com.arin.builder.BuildRequest
import com.arin.builder.BuildRunner
import com.arin.builder.BuildService
import com.arin.builder.BuildSession
import com.arin.builder.GitHubClient
import com.arin.builder.TimelineItem
import com.arin.chat.ChatViewModel
import com.arin.llm.Delta
import com.arin.llm.Llm
import com.arin.llm.Provider
import com.arin.llm.Turn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * The Games tab: talk a game through with the tab's own model (which uses the game-dev skills), then Arin builds it —
 * for Android only when the owner says Android, for Windows only when the owner says Windows.
 * - Android: Arin's own build pipeline (Build mode) writes the game as an Android app with the game guide, asks where to
 *   build it, builds it (GitHub with the emulator test, or the phone) and gives the APK.
 * - Windows: the model writes an HTML5 game; Arin adds an Electron shell and packs NAME-windows.zip (with NAME.exe) on GitHub
 *   Actions (after opening the game for 10 seconds to catch errors, fixed automatically) or on this phone.
 */
object GameStudio {
    @Serializable
    data class Msg(
        val id: String = UUID.randomUUID().toString(),
        val fromUser: Boolean,
        val text: String,
        /** Buttons under the message (see GamesScreen). */
        val action: String = "",
        /** Arin's own status line (not part of the game discussion the model reads). */
        val note: Boolean = false,
    )

    /** The Windows game: its files are in [winSrc]; this is what's known about it. */
    @Serializable
    data class WinGame(
        val name: String = "",
        val slug: String = "",
        val owner: String = "",
        val repo: String = "",
        val branch: String = "main",
        val repoUrl: String = "",
        /** path -> hash of what GitHub already has, so only changed files are uploaded. */
        val sent: Map<String, String> = emptyMap(),
        val written: Boolean = false,
        val downloadUrl: String = "",
    )

    @Serializable
    private data class Saved(
        val messages: List<Msg> = emptyList(),
        val target: String = "",
        val gameName: String = "",
        val androidSession: String? = null,
        val androidSeen: Int = 0,
        val win: WinGame = WinGame(),
        val winErrors: String = "",
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val messages = mutableStateListOf<Msg>()
    /** The model is answering in the chat. */
    var busy by mutableStateOf(false)
        private set
    var live by mutableStateOf("")
        private set
    var status by mutableStateOf<String?>(null)
        private set
    /** "android" or "windows": the platform the owner named last ("" = not said yet). */
    var target by mutableStateOf("")
        private set
    var gameName by mutableStateOf("")
        private set
    /** The Build-mode session of the Android game. */
    var androidSession by mutableStateOf<String?>(null)
        private set
    private var androidSeen = 0
    var win by mutableStateOf(WinGame())
        private set
    /** The Windows game is being written or built. */
    var winRunning by mutableStateOf(false)
        private set
    val winSteps = mutableStateListOf<String>()
    var skillsBusy by mutableStateOf(false)
        private set
    var skillsStatus by mutableStateOf("")
        private set

    private var chatJob: Job? = null
    private var winJob: Job? = null
    @Volatile private var winStop = false
    private var winErrors = ""
    private var loaded = false
    private var lastAndroidRequest: BuildRequest? = null
    private val saveSeq = java.util.concurrent.atomic.AtomicLong()

    private const val ELECTRON = "33.2.1"
    private const val MAX_FIX_ROUNDS = 5

    private fun stateFile(c: Context) = File(c.filesDir, "games/state.json")
    fun winDir(c: Context) = File(c.filesDir, "games/windows")
    fun winSrc(c: Context) = File(winDir(c), "src")
    fun winGameDir(c: Context) = File(winSrc(c), "game")

    // ---------------- saved conversation ----------------

    suspend fun load(c: Context) {
        if (loaded) return
        loaded = true
        val app = c.applicationContext
        launchSkillsInstall(app)
        val s = withContext(Dispatchers.IO) {
            runCatching { json.decodeFromString(Saved.serializer(), stateFile(app).readText()) }.getOrNull()
        } ?: return
        messages.clear()
        messages.addAll(s.messages)
        target = s.target
        gameName = s.gameName
        androidSession = s.androidSession
        androidSeen = s.androidSeen
        win = s.win
        winErrors = s.winErrors
    }

    private fun save(c: Context) {
        val n = saveSeq.incrementAndGet()
        val snap = Saved(messages.toList(), target, gameName, androidSession, androidSeen, win, winErrors)
        val f = stateFile(c.applicationContext)
        ArinApp.scope.launch(Dispatchers.IO) {
            synchronized(this@GameStudio) {
                if (n != saveSeq.get()) return@synchronized // a newer save is on its way
                runCatching {
                    f.parentFile?.mkdirs()
                    val tmp = File(f.path + ".tmp")
                    tmp.writeText(json.encodeToString(Saved.serializer(), snap))
                    if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
                }
            }
        }
    }

    private fun say(c: Context, text: String, action: String = "", note: Boolean = true) {
        messages += Msg(fromUser = false, text = text, action = action, note = note)
        save(c)
    }

    /** True while anything of this tab is working. */
    fun working(c: Context): Boolean = busy || winRunning || androidRunning(c)

    fun androidRunning(c: Context): Boolean = androidSession?.let { id -> BuildRunner.sessions[id]?.running } == true

    /** A new game: the conversation starts over (the old Android project stays in the Build tab's Projects). */
    fun newGame(c: Context): String? {
        if (working(c)) return "Wait until the current work finishes (or stop it) before starting a new game."
        messages.clear()
        target = ""
        gameName = ""
        androidSession = null
        androidSeen = 0
        win = WinGame()
        winErrors = ""
        winSteps.clear()
        lastAndroidRequest = null
        val app = c.applicationContext
        ArinApp.scope.launch(Dispatchers.IO) { runCatching { winDir(app).deleteRecursively() } }
        save(app)
        return null
    }

    // ---------------- the skills ----------------

    private fun launchSkillsInstall(app: Context) {
        ArinApp.scope.launch(Dispatchers.IO) { runCatching { GameSkills.ensureInstalled(app) } }
    }

    fun updateSkills(c: Context) {
        if (skillsBusy) return
        val app = c.applicationContext
        skillsBusy = true
        skillsStatus = "Starting…"
        ArinApp.scope.launch {
            val problem = GameSkills.update(app) { s -> ArinApp.scope.launch(Dispatchers.Main) { skillsStatus = s } }
            skillsStatus = problem ?: "Updated from GitHub."
            skillsBusy = false
        }
    }

    // ---------------- what the owner said ----------------

    private val windowsWord = Regex("""(?i)(\bwindows\b|\bwin ?1[01]\b|\.exe\b|\bexe\b|\bpc game\b|\bfor (?:the |a )?pc\b|\bon (?:the |my |a )?pc\b)""")
    private val androidWord = Regex("""(?i)(\bandroid\b|\bapk\b)""")
    private val negated = Regex("""(?i)\b(not|no|without|instead of|except|rather than)\s+(?:for\s+|on\s+|an?\s+|the\s+)?$""")

    /** The platform [text] names ("android" / "windows"), the last one mentioned; null when it names none. */
    fun targetIn(text: String): String? {
        val hits = windowsWord.findAll(text).map { it.range.first to "windows" } + androidWord.findAll(text).map { it.range.first to "android" }
        return hits.filter { (at, _) -> !negated.containsMatchIn(text.substring(maxOf(0, at - 24), at)) }
            .maxByOrNull { it.first }?.second
    }

    private val buildVerb = Regex("""(?i)\b(build|make|create|develop|generate|compile|export|package|port|convert|turn it into|ship)\b""")
    private val buildAgain = Regex("""(?i)^\s*(build|build it|build now|build the game|build again|rebuild|make it|go|go ahead|start building|compile it|try again|retry)\s*[.!]*\s*$""")
    private val retryWords = Regex("""(?i)^\s*(try again|retry|again)\s*[.!]*\s*$""")

    /** A message from the owner: a build when it says to build for a platform; otherwise the game designer answers. */
    fun send(c: Context, vm: ChatViewModel, text: String) {
        val t = text.trim()
        if (t.isEmpty() || busy) return
        val app = c.applicationContext
        messages += Msg(fromUser = true, text = t)
        val named = targetIn(t)
        if (named != null) target = named
        save(app)
        val lastAction = messages.dropLast(1).lastOrNull { !it.fromUser }?.action.orEmpty()
        // "try again" after a failed or stopped build (also when Arin was closed meanwhile): carry on with that build.
        if (retryWords.matches(t)) {
            val which = when {
                lastAction == "retry-android" -> "android"
                lastAction == "retry-windows" -> "windows"
                named == null && target == "windows" && win.written && win.downloadUrl.isBlank() -> "windows"
                named == null && target == "android" && androidSession != null -> "android"
                else -> ""
            }
            if (which == "android") { retryAndroid(app, vm)?.let { say(app, "⚠️ $it") }; return }
            if (which == "windows") { retryWindows(app, vm); return }
        }
        // Written and waiting for "where": a short "on github" / "on this phone" answers it (a question is just a question).
        val shortAnswer = t.split(Regex("\\s+")).size <= 6 && !t.endsWith("?")
        if ((lastAction == "where-android" || lastAction == "where-windows") && shortAnswer) {
            val where = when {
                Regex("""(?i)\bgit ?hub\b""").containsMatchIn(t) -> "github"
                Regex("""(?i)\b(this |my |the )?phone\b""").containsMatchIn(t) -> "phone"
                Regex("""(?i)\bcodespace\b""").containsMatchIn(t) && lastAction == "where-android" -> "codespace"
                buildAgain.matches(t) -> "auto"
                else -> null
            }
            if (where != null) {
                if (lastAction == "where-android") buildAndroidAt(app, vm, where)?.let { say(app, "⚠️ $it") }
                else buildWindowsAt(app, vm, where)
                return
            }
        }
        val wantsBuild = (named != null && (buildVerb.containsMatchIn(t) || t.split(Regex("\\s+")).size <= 4)) || buildAgain.matches(t)
        if (wantsBuild) {
            val tgt = named ?: target
            if (tgt.isBlank()) { say(app, "Which platform should I build the game for?", action = "ask-target"); return }
            build(app, vm, tgt, t)
            return
        }
        chat(app, vm)
    }

    /** The owner tapped Build for Android / Build for Windows (that's saying it). */
    fun buildFor(c: Context, vm: ChatViewModel, tgt: String) {
        if (busy) return
        val app = c.applicationContext
        target = tgt
        val t = if (tgt == "windows") "Build it for Windows." else "Build it for Android."
        messages += Msg(fromUser = true, text = t)
        save(app)
        build(app, vm, tgt, t)
    }

    private fun build(c: Context, vm: ChatViewModel, tgt: String, instruction: String) {
        // The code for this platform is written and Arin asked where to build it: saying the platform again builds it.
        val last = messages.dropLast(1).lastOrNull { !it.fromUser }?.action.orEmpty()
        if (last == "where-$tgt") {
            if (tgt == "windows") buildWindowsAt(c, vm, "auto") else buildAndroidAt(c, vm, "auto")?.let { say(c, "⚠️ $it") }
            return
        }
        if (tgt == "windows") startWindows(c, vm, instruction) else startAndroid(c, vm, instruction)
    }

    /** Everything said about the game (Arin's own status lines left out), for the model that writes it. */
    private fun transcript(max: Int = 24_000): String {
        val text = messages.filter { !it.note }.joinToString("\n\n") { m ->
            (if (m.fromUser) "OWNER: " else "GAME DESIGNER (Arin): ") + m.text.replace(Regex("(?s)```html.*?```"), "[a playable HTML prototype was shown]")
        }
        return if (text.length <= max) text else "…(earlier messages left out)\n" + text.takeLast(max)
    }

    /** What was asked since the last build of [tgt] started: the change to make. */
    private fun changeSinceLastBuild(tgt: String): String {
        val word = if (tgt == "windows") "Windows" else "Android"
        val lastBuild = messages.indexOfLast { it.note && (it.text.contains("Writing the $word game") || it.text.contains("Changing the $word game")) }
        return messages.drop(lastBuild + 1).filter { !it.note }.joinToString("\n\n") { m ->
            (if (m.fromUser) "OWNER: " else "GAME DESIGNER (Arin): ") + m.text.replace(Regex("(?s)```html.*?```"), "[a playable HTML prototype was shown]")
        }.takeLast(12_000)
    }

    private val nameLine = Regex("""(?im)^[\s*#>-]*(?:game\s+)?(?:name|title)\s*[:：]\s*\**\s*["“]?([^"”\n*]{2,40})""")

    /** The game's name, when the designer gave one. */
    private fun nameFrom(text: String): String? = nameLine.find(text)?.groupValues?.get(1)?.trim()?.trimEnd('.', ',')?.takeIf { it.isNotBlank() }

    // ---------------- the game designer (the tab's model) ----------------

    /** The tab's model and API, fixed when a task starts (switching tabs never changes a task already running). */
    private data class Brain(val provider: Provider, val model: String, val key: String, val endpoint: com.arin.llm.CustomApi.Endpoint?)

    private fun brainOf(vm: ChatViewModel) = Brain(vm.provider, vm.model, vm.key(vm.provider),
        if (vm.provider == Provider.Custom) com.arin.llm.CustomApi.Endpoint(vm.customBaseUrl, vm.customFormat) else null)

    private suspend fun ask(b: Brain, system: String, turns: List<Turn>, conv: String, maxTokens: Int? = null, onText: (String) -> Unit = {}): String {
        // Straight to the API (the game's files come back as text, not through a tool harness).
        Llm.directConvs += conv
        val sb = StringBuilder()
        var last = 0L
        Llm.stream(b.provider, b.key, b.model, system, merge(turns), maxTokens = maxTokens, endpoint = b.endpoint, conv = conv).collect { d ->
            if (d is Delta.Text) {
                sb.append(d.text)
                val now = System.currentTimeMillis()
                if (now - last > 150) { last = now; onText(sb.toString()) }
            }
        }
        onText(sb.toString())
        return sb.toString()
    }

    /** Turns that start with the owner and alternate (some APIs refuse anything else). */
    private fun merge(turns: List<Turn>): List<Turn> {
        val out = mutableListOf<Turn>()
        turns.dropWhile { !it.fromUser }.forEach { t ->
            val prev = out.lastOrNull()
            if (prev != null && prev.fromUser == t.fromUser) out[out.lastIndex] = Turn(t.fromUser, prev.text + "\n\n" + t.text)
            else out += t
        }
        return out
    }

    private fun designerSystem(c: Context, conversation: String): String {
        val base = runCatching { c.assets.open("games/designer.md").bufferedReader().use { it.readText() } }.getOrDefault("")
        val (catalog, skills) = GameSkills.designerParts(c, conversation, target)
        val built = buildList {
            if (androidSession != null) add("an Android version (Build mode project)")
            if (win.written) add("a Windows version" + if (win.downloadUrl.isNotBlank()) " (built: ${win.downloadUrl})" else " (written, not built yet)")
        }
        val targetNote = (if (target.isBlank()) "The owner hasn't named a platform yet." else "The owner named: ${target.uppercase()}.") +
            (if (built.isNotEmpty()) " Made so far: " + built.joinToString("; ") + ". Changes the owner asks for are built when they say so." else "") +
            (if (gameName.isNotBlank()) " The game is called \"$gameName\"." else "")
        return base.replace("{TARGET}", targetNote).replace("{CATALOG}", catalog).replace("{SKILLS}", skills)
    }

    private fun chat(c: Context, vm: ChatViewModel) {
        val b = brainOf(vm)
        busy = true
        live = ""
        status = "Thinking"
        com.arin.app.ReplyService.hold(c, "games-chat")
        chatJob = ArinApp.scope.launch(Dispatchers.Main + com.arin.selffix.TabScope("games")) {
            var answer = ""
            try {
                val convo = messages.filter { !it.note }.joinToString("\n") { it.text }
                val system = withContext(Dispatchers.IO) { runCatching { GameSkills.ensureInstalled(c) }; designerSystem(c, convo) }
                val turns = messages.filter { !it.note }.takeLast(30).map { Turn(it.fromUser, it.text) }.toMutableList()
                var steps = 0
                while (true) {
                    answer = ask(b, system, turns, "games:chat") { t -> live = clean(t); status = null }
                    val search = com.arin.builder.WebTools.searchTag.find(answer)?.groupValues?.get(1)?.trim()
                    val fetch = com.arin.builder.WebTools.fetchTag.find(answer)?.groupValues?.get(1)?.trim()
                    if (steps < 4 && (search != null || fetch != null)) {
                        steps++
                        live = ""
                        status = if (search != null) "Searching the web for \"${search.take(60)}\"" else "Reading ${fetch!!.take(70)}"
                        val result = runCatching { if (search != null) com.arin.builder.WebTools.search(search) else com.arin.builder.WebTools.fetch(fetch!!) }
                            .getOrElse { "That didn't work: ${it.message}" }
                        turns += Turn(false, answer.trim())
                        turns += Turn(true, "[Result]\n" + result.take(8_000) + "\n\nNow continue your answer to the owner.")
                        continue
                    }
                    break
                }
                val text = clean(answer).ifBlank { "(No answer — check the model and its key in the model menu at the top.)" }
                messages += Msg(fromUser = false, text = text)
                if (gameName.isBlank()) nameFrom(text)?.let { gameName = it }
            } catch (e: CancellationException) {
                if (live.isNotBlank()) messages += Msg(fromUser = false, text = live + "\n\n_(stopped)_")
                throw e
            } catch (e: Exception) {
                messages += Msg(fromUser = false, text = "⚠️ " + (e.message ?: "The model didn't answer."), note = true)
            } finally {
                busy = false
                live = ""
                status = null
                com.arin.app.ReplyService.release(c, "games-chat")
                save(c)
            }
        }
    }

    private fun clean(t: String) = t.replace(com.arin.builder.WebTools.searchTag, "").replace(com.arin.builder.WebTools.fetchTag, "").trim()

    fun stopChat() { chatJob?.cancel() }

    // ---------------- Android: Arin's build pipeline with the game guide ----------------

    private fun startAndroid(c: Context, vm: ChatViewModel, instruction: String) {
        if (vm.githubToken().isBlank()) {
            say(c, "⚠️ Sign in with GitHub in Settings first — Arin writes the Android game into a GitHub repository, then builds it " +
                "on GitHub (with the emulator test) or on this phone.")
            return
        }
        val existing = androidSession?.let { BuildRunner.sessionFor(c, it) }
        if (existing?.running == true) { say(c, "The Android game is still being worked on — wait for it to finish, or stop it."); return }
        val project = existing?.project
        val b = brainOf(vm)
        val convo = transcript()
        val change = if (project != null) changeSinceLastBuild("android").ifBlank { instruction } else ""
        say(c, if (project == null) "🛠 Writing the Android game" + (if (gameName.isNotBlank()) " \"$gameName\"" else "") +
            "… I'll ask where to build it when the code is written." else "🛠 Changing the Android game… I'll ask where to build it when the code is written.")
        ArinApp.scope.launch {
            val guide = withContext(Dispatchers.IO) { runCatching { GameSkills.ensureInstalled(c) }; GameSkills.buildGuide(c, convo, "android") }
            val req = BuildRequest(
                description = if (project == null) "Make this game as an Android app (it's a game the owner designed in Arin's Games tab): $instruction"
                    else "Change the game exactly as the owner asks (keep everything else working as it is):\n$change",
                appName = project?.appName ?: gameName,
                provider = b.provider,
                model = b.model,
                apiKey = b.key,
                customBaseUrl = b.endpoint?.baseUrl.orEmpty(),
                customFormat = (b.endpoint?.format ?: vm.customFormat).name,
                testApp = vm.testApps,
                effort = vm.effort,
                githubToken = vm.githubToken(),
                allowOtherSites = true,
                project = project,
                requirements = if (project == null) convo else "",
                // Owner's rule in every tab: the code is written first, then Arin asks where to build it.
                stopAfterWriting = true,
                consultHelper = vm.helperOn("games"),
                helperTab = "games",
                gameGuide = guide,
            )
            val session = existing ?: BuildRunner.createSession()
            androidSession = session.id
            androidSeen = session.timeline.count { it is TimelineItem.Result }
            lastAndroidRequest = req
            save(c)
            BuildService.start(c, req, session)
        }
    }

    /** New results of the Android build become messages here (the code is written → where to build; built → the APK). */
    fun syncAndroid(c: Context) {
        val id = androidSession ?: return
        val session = BuildRunner.sessions[id] ?: BuildRunner.sessionFor(c, id) ?: return
        if (session.running) return
        val results = session.timeline.filterIsInstance<TimelineItem.Result>()
        if (results.size <= androidSeen) return
        val fresh = results.drop(androidSeen)
        androidSeen = results.size
        fresh.forEach { r -> messages += resultMsg(session, r) }
        save(c)
    }

    private fun resultMsg(session: BuildSession, r: TimelineItem.Result): Msg {
        val name = session.project?.appName?.ifBlank { null } ?: gameName.ifBlank { "the game" }
        return when {
            r.success && r.message.startsWith(BuildAgent.CODE_READY) -> {
                val n = r.message.removePrefix(BuildAgent.CODE_READY).split(',').count { it.isNotBlank() }
                Msg(fromUser = false, note = true, action = "where-android", text = "✍️ **The code for $name is written** ($n file" +
                    (if (n == 1) "" else "s") + ").\n\n" + (if (r.explanation.isNotBlank()) r.explanation.trim() + "\n\n" else "") +
                    "_Where should I build it? Every APK is tested on GitHub's Android emulator first, so GitHub is the first choice._")
            }
            r.success -> Msg(fromUser = false, note = true, action = "built-android", text = buildString {
                append("✅ **$name is built for Android.**\n\n")
                r.apkUrl?.let { append("- **APK:** [Download $name]($it)\n") }
                session.project?.takeIf { it.owner != BuildAgent.LOCAL_OWNER }?.let { p ->
                    append("- **Source code (zip):** [Download](${BuildRunner.sourceZipUrl(p)})\n")
                    append("- **GitHub:** [Open the repository](${BuildRunner.repoPage(p)})\n")
                }
                r.message.substringAfter("📥", "").takeIf { it.isNotBlank() }?.let { append("\n📥").append(it.trim()).append('\n') }
                if (r.explanation.isNotBlank()) append("\n").append(r.explanation.trim()).append('\n')
                append("\nTell me what to change — the new version installs over this one.")
            })
            r.message == "Stopped." -> Msg(fromUser = false, note = true, action = "retry-android",
                text = "⏹ The Android build was stopped. Everything done so far is saved — say \"try again\" to carry on.")
            else -> Msg(fromUser = false, note = true, action = "retry-android", text = "⚠️ **The Android build didn't finish.**\n\n" + r.message.take(3_000))
        }
    }

    /** The code is written: build it where the owner chose ("github", "phone", "codespace" or "auto"). Nothing is rewritten. */
    fun buildAndroidAt(c: Context, vm: ChatViewModel, where: String): String? {
        val id = androidSession ?: return "There's no written Android game to build yet."
        val session = BuildRunner.sessionFor(c, id) ?: return "That build isn't on this phone any more."
        if (session.running) return "It's still working. Wait a moment."
        val base = session.lastRequest ?: lastAndroidRequest ?: return "Couldn't find that build's request — say \"build it for Android\" again."
        val token = vm.githubToken()
        val phoneReady = com.arin.terminal.Linux.androidBuildReady(c)
        val target = if (where == "auto") (if (token.isNotBlank()) "github" else "phone") else where
        when {
            target == "phone" && !phoneReady -> return "To build on this phone, install the Android build tools in Settings → Linux first."
            target != "phone" && token.isBlank() -> return "Sign in with GitHub in Settings first."
        }
        if (target == "phone") com.arin.terminal.DeviceTest.reminder(c)?.let { vm.notice = "📱 $it" }
        BuildService.start(
            c,
            base.copy(
                apiKey = com.arin.data.Settings(c).key(base.provider).ifBlank { base.apiKey },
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
        say(c, "🛠 Building the Android game " + when (target) { "phone" -> "on this phone"; "codespace" -> "on GitHub with a Codespace"; else -> "on GitHub" } + "…")
        return null
    }

    /** Carries on with a stopped or failed Android build from where it stopped. */
    fun retryAndroid(c: Context, vm: ChatViewModel): String? {
        val id = androidSession ?: return "There's no Android game yet."
        val session = BuildRunner.sessionFor(c, id) ?: return "That build isn't on this phone any more."
        if (session.running) return "It's still working."
        val base = session.lastRequest ?: lastAndroidRequest ?: return "Couldn't find that build's request — say what to change and \"for Android\" again."
        BuildService.start(c, base.copy(
            description = "Retry",
            apiKey = com.arin.data.Settings(c).key(base.provider).ifBlank { base.apiKey },
            githubToken = vm.githubToken().ifBlank { base.githubToken },
            project = session.project ?: base.project,
            resume = true,
        ), session)
        say(c, "▶️ Carrying on with the Android game from where it stopped…")
        return null
    }

    fun stopAndroid(c: Context) { androidSession?.let { BuildService.stop(c, it) } }

    // ---------------- Windows: HTML5 game + Electron, packed on GitHub or on the phone ----------------

    private fun slugOf(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).trim('-').ifBlank { "my-game" }

    private fun step(text: String) {
        status = text
        if (winSteps.lastOrNull() != text) winSteps += text
        while (winSteps.size > 200) winSteps.removeAt(0)
    }

    private fun startWindows(c: Context, vm: ChatViewModel, instruction: String) {
        if (winRunning) { say(c, "The Windows game is still being worked on — wait for it, or stop it."); return }
        val b = brainOf(vm)
        val change = win.written && winGameDir(c).exists()
        val name = win.name.ifBlank { gameName.ifBlank { "My Game" } }
        if (!change) win = WinGame(name = name, slug = slugOf(name), owner = win.owner, repo = win.repo, branch = win.branch, repoUrl = win.repoUrl, sent = win.sent)
        val changeText = if (change) changeSinceLastBuild("windows").ifBlank { instruction } else ""
        val convo = transcript()
        say(c, if (change) "🛠 Changing the Windows game… I'll ask where to build it when the code is written."
            else "🛠 Writing the Windows game \"$name\"… I'll ask where to build it when the code is written.")
        runWindows(c) {
            val system = withContext(Dispatchers.IO) { runCatching { GameSkills.ensureInstalled(c) }; winSystem(c, convo) }
            val prompt = if (!change) buildString {
                appendLine("Make this game for Windows. Build EVERY point the owner asked for or agreed to, in full.")
                appendLine()
                appendLine("=== THE GAME (the conversation about it) ===")
                appendLine(convo)
                appendLine("=== END ===")
                appendLine()
                appendLine("Game name: $name")
                append("Latest instruction: $instruction")
            } else buildString {
                appendLine("Change the Windows game exactly as the owner asks — only that; keep everything else working as it is.")
                appendLine()
                appendLine("=== THE CHANGE (what was said since the last version) ===")
                appendLine(changeText)
                appendLine("=== END ===")
                appendLine()
                appendLine(currentFiles(c))
                append("Send back only the files you change or add, each one in full.")
            }
            step(if (change) "Writing the changes…" else "Writing the game…")
            val out = writeAll(b, system, prompt)
            val (n, notes) = applyFiles(c, out)
            if (n == 0) {
                say(c, "⚠️ The model didn't send any game files." + (if (notes.isNotEmpty()) "\n\n" + notes.joinToString("\n") else "") +
                    "\n\nSay \"build it for Windows\" to try again, or switch to another model at the top.")
                return@runWindows
            }
            if (!File(winGameDir(c), "index.html").exists()) {
                say(c, "⚠️ The game has no game/index.html, so it can't start. Say \"build it for Windows\" to try again.")
                return@runWindows
            }
            writeShell(c)
            win = win.copy(written = true)
            winErrors = ""
            save(c)
            val files = winGameDir(c).walkTopDown().count { it.isFile }
            say(c, "✍️ **The code for ${win.name} is written** ($files file" + (if (files == 1) "" else "s") + " for Windows" +
                (if (notes.isNotEmpty()) "; " + notes.joinToString("; ").take(300) else "") + ").\n\n" +
                "_Where should I build it? On GitHub the game is opened for 10 seconds first and any error is fixed by itself, so GitHub is the first choice._",
                action = "where-windows")
        }
    }

    /** Builds the written Windows game where the owner chose: "github", "phone" or "auto". */
    fun buildWindowsAt(c: Context, vm: ChatViewModel, where: String) {
        if (winRunning) return
        if (!win.written || !File(winGameDir(c), "index.html").exists()) { say(c, "There's no written Windows game yet — say \"build it for Windows\"."); return }
        val token = vm.githubToken()
        val linux = com.arin.terminal.Linux.installed(c)
        val place = when (where) {
            "auto" -> if (token.isNotBlank()) "github" else if (linux) "phone" else ""
            else -> where
        }
        when {
            place == "github" && token.isBlank() -> { say(c, "⚠️ Sign in with GitHub in Settings first (or build it on this phone).", action = "where-windows"); return }
            place == "phone" && !linux -> { say(c, "⚠️ To pack it on this phone, install Linux in Settings → Linux first (or build on GitHub).", action = "where-windows"); return }
            place.isBlank() -> { say(c, "⚠️ Sign in with GitHub in Settings, or install Linux in Settings → Linux, to build the Windows game.", action = "where-windows"); return }
        }
        val b = brainOf(vm)
        say(c, if (place == "github") "🛠 Building the Windows game on GitHub…" else "🛠 Packing the Windows game on this phone…")
        runWindows(c) {
            if (place == "github") githubBuild(c, b, token) else phoneBuild(c)
        }
    }

    /** "try again" after a failed Windows build: fixes the last errors first, then builds on GitHub again. */
    fun retryWindows(c: Context, vm: ChatViewModel) {
        if (winRunning) return
        if (!win.written) { say(c, "There's no written Windows game yet — say \"build it for Windows\"."); return }
        val token = vm.githubToken()
        if (token.isBlank()) { buildWindowsAt(c, vm, "auto"); return }
        val b = brainOf(vm)
        say(c, "▶️ Carrying on with the Windows game…")
        runWindows(c) {
            if (winErrors.isNotBlank()) {
                step("Fixing the errors from the last build…")
                val out = writeAll(b, withContext(Dispatchers.IO) { winSystem(c, transcript()) }, fixPrompt(c, winErrors))
                applyFiles(c, out)
            }
            githubBuild(c, b, token)
        }
    }

    fun stopWindows() {
        winStop = true
        winJob?.cancel()
    }

    private fun runWindows(c: Context, work: suspend () -> Unit) {
        winRunning = true
        winStop = false
        winSteps.clear()
        com.arin.app.ReplyService.hold(c, "games-windows")
        winJob = ArinApp.scope.launch(Dispatchers.Main + com.arin.selffix.TabScope("games")) {
            try {
                work()
            } catch (e: CancellationException) {
                say(c, "⏹ Stopped. What's done so far is kept — say \"try again\" to carry on.", action = "retry-windows")
            } catch (e: Exception) {
                com.arin.CrashLog.record(c, e, "Games tab (Windows)")
                say(c, "⚠️ ${e.message ?: e.javaClass.simpleName}\n\nSay \"try again\" to carry on.", action = "retry-windows")
            } finally {
                winRunning = false
                live = ""
                status = null
                com.arin.app.ReplyService.release(c, "games-windows")
                save(c)
            }
        }
    }

    private fun winSystem(c: Context, conversation: String): String {
        val rules = runCatching { c.assets.open("games/windows-rules.md").bufferedReader().use { it.readText() } }.getOrDefault("")
        return rules + "\n\nGAME-DEVELOPMENT SKILLS (from awesome-gamedev-agent-skills, adapted for Arin). They are reference: use what fits " +
            "this game; they are not extra features and never change what the owner asked for.\n\n" + GameSkills.buildGuide(c, conversation, "windows")
    }

    private val moreLine = Regex("""(?m)^=+\s*MORE\s*=+\s*$""")
    private val fileLine = Regex("""(?m)^=+\s*FILE:\s*(.+?)\s*=*\s*$""")

    /** Asks the model and collects every file, also when they come in several replies (=== MORE ===). */
    private suspend fun writeAll(b: Brain, system: String, prompt: String): String {
        val turns = mutableListOf(Turn(true, prompt))
        val all = StringBuilder()
        for (round in 0 until 8) {
            val reply = ask(b, system, turns, "games:windows", maxTokens = com.arin.builder.BUILD_MAX_TOKENS) { t ->
                fileLine.findAll(t).lastOrNull()?.groupValues?.get(1)?.let { step("Writing ${it.trim('`', ' ')}") }
            }
            all.append(reply).append('\n')
            if (!moreLine.containsMatchIn(reply)) break
            turns += Turn(false, reply)
            turns += Turn(true, "Continue: write the remaining files in the same format. End with the line === DONE === when every file is written.")
        }
        return all.toString()
    }

    private fun normalizePath(raw: String): String? {
        var p = raw.trim().trim('`', '"', '\'', ' ', '*').removePrefix("./").removePrefix("/")
        if (p.isBlank() || p.contains("..") || p.startsWith(".github/")) return null
        if (!p.startsWith("game/")) p = "game/$p"
        return p
    }

    /** Puts the model's files (and downloads) in place. Returns how many files changed, and notes. */
    private suspend fun applyFiles(c: Context, output: String): Pair<Int, List<String>> = withContext(Dispatchers.IO) {
        val parsed = BuildAgent.parse(output)
        val notes = mutableListOf<String>()
        var changed = 0
        val src = winSrc(c)
        parsed.files.forEach { (raw, content) ->
            val path = normalizePath(raw) ?: run { notes += "left out $raw"; return@forEach }
            val f = File(src, path)
            if (content.trim() == "DELETE") { if (f.delete()) changed++ }
            else { f.parentFile?.mkdirs(); f.writeText(content); changed++ }
        }
        parsed.downloads.forEach { (url, raw) ->
            val path = normalizePath(raw) ?: run { notes += "skipped a download to $raw"; return@forEach }
            val bytes = download(url)
            if (bytes == null) notes += "couldn't download $url"
            else { File(src, path).apply { parentFile?.mkdirs(); writeBytes(bytes) }; changed++ }
        }
        changed to notes
    }

    private fun download(url: String): ByteArray? {
        if (!url.startsWith("https://")) return null
        return runCatching {
            com.arin.builder.Http.client.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val len = r.body?.contentLength() ?: -1L
                if (len > 15L * 1024 * 1024) return@use null
                r.body?.bytes()?.takeIf { it.size <= 15 * 1024 * 1024 }
            }
        }.getOrNull()
    }

    /** Arin's Electron shell next to the game (also what the phone packs and the preview uses). */
    private suspend fun writeShell(c: Context) = withContext(Dispatchers.IO) {
        val src = winSrc(c)
        src.mkdirs()
        File(src, "main.js").writeBytes(asset(c, "games/windows/main.js"))
        File(src, "package.json").writeText(packageJson())
    }

    private fun asset(c: Context, path: String): ByteArray = c.assets.open(path).use { it.readBytes() }

    private fun packageJson(): String = JSONObject()
        .put("name", win.slug)
        .put("productName", win.name)
        .put("version", "1.0.0")
        .put("description", win.name + " — made with Arin")
        .put("main", "main.js")
        .put("author", "Arin")
        .toString(2)

    /** The game's text files for the model (the engine library and pictures left out). */
    private fun currentFiles(c: Context, max: Int = 90_000): String {
        val game = winGameDir(c)
        val text = Regex("""(?i)\.(html|htm|js|mjs|css|json|txt|md|glsl|vert|frag|csv|xml|svg)$""")
        val files = game.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
        val sb = StringBuilder("CURRENT FILES OF THE GAME:\n")
        val left = mutableListOf<String>()
        files.forEach { f ->
            val rel = "game/" + f.relativeTo(game).path.replace(File.separatorChar, '/')
            val skip = rel.startsWith("game/lib/") || rel.endsWith(".min.js") || !text.containsMatchIn(rel)
            if (skip || sb.length + f.length() > max) { left += rel; return@forEach }
            sb.append("=== FILE: ").append(rel).append(" ===\n").append(f.readText()).append("\n=== END FILE ===\n\n")
        }
        if (left.isNotEmpty()) sb.append("Other files (not shown; keep them): ").append(left.joinToString(", ")).append('\n')
        return sb.toString()
    }

    private fun fixPrompt(c: Context, errors: String): String = buildString {
        appendLine("The Windows build of the game failed. Fix the cause — change only what's needed; the game must stay exactly as asked.")
        appendLine()
        appendLine("=== ERRORS ===")
        appendLine(errors.take(8_000))
        appendLine("=== END ===")
        appendLine()
        appendLine(currentFiles(c))
        append("Send back only the files you change, each one in full.")
    }

    private fun sha1(b: ByteArray): String = java.security.MessageDigest.getInstance("SHA-1").digest(b).joinToString("") { "%02x".format(it) }

    /** Everything the GitHub repository holds: the game, Arin's Electron shell, the packer and the workflow. */
    private fun repoFiles(c: Context): Map<String, ByteArray> {
        val out = linkedMapOf<String, ByteArray>()
        val game = winGameDir(c)
        game.walkTopDown().filter { it.isFile }.forEach { f -> out["game/" + f.relativeTo(game).path.replace(File.separatorChar, '/')] = f.readBytes() }
        out["main.js"] = asset(c, "games/windows/main.js")
        out["package.json"] = packageJson().toByteArray()
        out["pack.py"] = asset(c, "games/windows/pack.py")
        out[".github/workflows/windows-game.yml"] = String(asset(c, "games/windows/windows-game.yml")).replace("__NAME__", win.slug).toByteArray()
        out["README.md"] = ("# ${win.name}\n\nA Windows game made with Arin (Games tab) on a phone.\n\n" +
            "Every push opens the game for 10 seconds to catch errors, then packs it with Electron: download " +
            "`${win.slug}-windows.zip` from Releases, unzip it and run `${win.slug}.exe`.\n").toByteArray()
        return out
    }

    private suspend fun githubBuild(c: Context, b: Brain, token: String) {
        val gh = GitHubClient(token, tag = "games-windows", stopped = { winStop })
        if (win.repo.isBlank()) {
            step("Creating a GitHub repository for the game…")
            val repo = gh.createRepo(win.slug + "-windows", win.name + " — a Windows game made with Arin")
            win = win.copy(owner = repo.owner, repo = repo.name, branch = repo.branch, repoUrl = repo.url, sent = emptyMap())
            save(c)
        }
        val repo = GitHubClient.Repo(win.owner, win.repo, win.branch, win.repoUrl)
        var round = 0
        while (true) {
            val all = withContext(Dispatchers.IO) { repoFiles(c) }
            val hashes = all.mapValues { sha1(it.value) }
            val changed = LinkedHashMap<String, ByteArray?>()
            all.forEach { (p, bytes) -> if (win.sent[p] != hashes[p]) changed[p] = bytes }
            win.sent.keys.filter { it !in all }.forEach { changed[it] = null }
            // Always a new commit, so GitHub always builds (also when nothing else changed).
            changed[".arin-build"] = System.currentTimeMillis().toString().toByteArray()
            step("Uploading ${changed.size - 1} file${if (changed.size == 2) "" else "s"} to GitHub…")
            val sha = gh.commit(repo, changed, if (round == 0) "Arin: ${win.name} for Windows" else "Arin: fix the Windows build (round $round)")
            win = win.copy(sent = hashes)
            save(c)
            val run = waitRun(gh, repo, sha)
            if (run == null) {
                say(c, "⚠️ GitHub didn't start the build. Check that Actions are allowed for ${win.repoUrl} (Settings → Actions), then say \"try again\".",
                    action = "retry-windows")
                return
            }
            if (run.conclusion == "success") {
                val zip = "${win.slug}-windows.zip"
                val tag = "windows-${run.number}"
                var link: String? = null
                for (i in 0 until 4) {
                    link = runCatching { gh.releaseAssetLink(repo, tag, zip) }.getOrNull()
                    if (link != null) break
                    delay(4_000)
                }
                val url = link ?: "${win.repoUrl}/releases/download/$tag/$zip"
                win = win.copy(downloadUrl = url)
                winErrors = ""
                save(c)
                say(c, "✅ **${win.name} is built for Windows.**\n\n" +
                    "- **Download (a zip with the game's .exe):** [$zip]($url)\n" +
                    "- **GitHub:** [Open the repository](${win.repoUrl})\n\n" +
                    "On the PC: unzip it and run **${win.slug}.exe** (F11 = fullscreen). The first time, Windows may say \"Windows protected " +
                    "your PC\" because the game isn't signed: choose More info → Run anyway.\n\nTell me what to change and I'll make a new version.",
                    action = "built-windows:$url")
                return
            }
            val errors = runCatching { gh.failureSummary(repo, run.id) }.getOrDefault("").ifBlank { "The build failed (${run.conclusion}). Log: ${run.url}" }
            winErrors = errors
            save(c)
            if (round >= MAX_FIX_ROUNDS) {
                say(c, "⚠️ **The Windows build still fails after $round fixes.**\n\n```\n${errors.take(2_500)}\n```\n\n" +
                    "Full log: ${run.url}\n\nSay \"try again\" and I'll keep fixing it, or tell me what to change.", action = "retry-windows")
                return
            }
            round++
            step("The build found errors — fixing them (round $round of $MAX_FIX_ROUNDS)…")
            val out = writeAll(b, withContext(Dispatchers.IO) { winSystem(c, transcript()) }, fixPrompt(c, errors))
            val (n, _) = applyFiles(c, out)
            if (n == 0) {
                say(c, "⚠️ The build failed and the model sent no fix.\n\n```\n${errors.take(2_000)}\n```\n\nSay \"try again\", or switch to another model at the top.",
                    action = "retry-windows")
                return
            }
        }
    }

    private suspend fun waitRun(gh: GitHubClient, repo: GitHubClient.Repo, sha: String): GitHubClient.Run? {
        val start = System.currentTimeMillis()
        var run: GitHubClient.Run? = null
        while (System.currentTimeMillis() - start < 40 * 60_000L) {
            if (winStop) throw CancellationException("Stopped")
            run = runCatching { gh.runFor(repo, sha, "windows-game.yml") }.getOrNull() ?: run
            val r = run
            when {
                r == null && System.currentTimeMillis() - start > 5 * 60_000L -> return null
                r == null -> step("Waiting for GitHub to start the build…")
                r.status == "completed" -> return r
                else -> step("Building on GitHub (build #${r.number}: ${r.status.replace('_', ' ')})… it opens the game, then packs it")
            }
            delay(if (r == null) 5_000 else 10_000)
        }
        return run?.takeIf { it.status == "completed" }
    }

    /** Packs the game on the phone (no test: GitHub's build opens the game first). The zip goes to the Download folder. */
    private suspend fun phoneBuild(c: Context) {
        val root = com.arin.terminal.Linux.rootfs(c)
        val work = "/root/files/games/${win.slug}"
        val dir = File(root, work.removePrefix("/"))
        withContext(Dispatchers.IO) {
            File(dir, "src").deleteRecursively()
            File(dir, "src").mkdirs()
            winGameDir(c).copyRecursively(File(dir, "src/game"), overwrite = true)
            File(winSrc(c), "main.js").copyTo(File(dir, "src/main.js"), overwrite = true)
            File(winSrc(c), "package.json").copyTo(File(dir, "src/package.json"), overwrite = true)
            File(dir, "pack.py").writeBytes(asset(c, "games/windows/pack.py"))
        }
        step("Getting Electron for Windows (about 110 MB, only the first time)…")
        val script = String(asset(c, "games/windows/pack-on-phone.sh"))
            .replace("__ELECTRON__", ELECTRON).replace("__WORK__", work).replace("__NAME__", win.slug)
        val r = com.arin.terminal.Linux.run(c, script, timeoutMs = 40 * 60_000L) { line ->
            if (line.isNotBlank()) ArinApp.scope.launch(Dispatchers.Main) { step(line.trim().take(140)) }
        }
        val zip = File(dir, "${win.slug}-windows.zip")
        if (r.exitCode != 0 || !zip.exists()) {
            say(c, "⚠️ Packing on this phone didn't work:\n\n```\n${r.combined().takeLast(1_500)}\n```\n\nTry again, or build on GitHub.", action = "where-windows")
            return
        }
        step("Saving it to the Download folder…")
        val saved = withContext(Dispatchers.IO) { runCatching { saveToDownloads(c, zip, "${win.slug}-windows.zip") } }
        saved.onSuccess { name ->
            say(c, "✅ **${win.name} is packed for Windows on this phone:** Download/$name\n\n" +
                "Copy it to the PC, unzip it and run **${win.slug}.exe**. (Packed here without the 10-second test — build on GitHub to have it tested.)\n\n" +
                "Tell me what to change and I'll make a new version.", action = "built-windows-phone")
        }.onFailure { e ->
            say(c, "✅ **${win.name} is packed for Windows**, but Android didn't let Arin put it in Download (${e.message}). " +
                "It's in Arin's Linux at $work/${win.slug}-windows.zip.", action = "built-windows-phone")
        }
    }

    /** Downloads the built Windows zip into the phone's Download folder (Android's downloader shows the progress). */
    fun downloadToPhone(c: Context, url: String): String = runCatching {
        val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "${win.slug}-windows.zip" }
        val dm = c.getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
        dm.enqueue(
            android.app.DownloadManager.Request(android.net.Uri.parse(url))
                .setTitle(name)
                .setDescription("Saved by Arin (Games)")
                .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, name),
        )
        "Downloading $name into your Download folder…"
    }.getOrElse { "Couldn't start the download: ${it.message}" }

    /** Copies [file] to the phone's public Download folder; returns the name it got. */
    private fun saveToDownloads(c: Context, file: File, name: String): String {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val resolver = c.contentResolver
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw java.io.IOException("Android didn't let Arin create $name in Download")
            try {
                (resolver.openOutputStream(uri, "w") ?: throw java.io.IOException("couldn't open $name")).use { o -> file.inputStream().use { it.copyTo(o, 1 shl 16) } }
                resolver.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
            return runCatching {
                resolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { cur -> if (cur.moveToFirst()) cur.getString(0) else null }
            }.getOrNull() ?: name
        }
        @Suppress("DEPRECATION")
        val dl = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        dl.mkdirs()
        file.copyTo(File(dl, name), overwrite = true)
        return name
    }
}
