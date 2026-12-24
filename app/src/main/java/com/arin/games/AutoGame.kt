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
import com.arin.builder.ProjectTemplate
import com.arin.builder.TimelineItem
import com.arin.chat.ChatViewModel
import com.arin.llm.Delta
import com.arin.llm.Llm
import com.arin.llm.Provider
import com.arin.llm.Turn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Auto Game Maker (Games tab → Auto): the owner types only a game description and Arin does everything else with no more
 * questions — researches the kind of game on the internet, designs it, picks the engine, writes it, builds the APK on
 * GitHub (the owner's first choice), checks it (the game check before the build, then GitHub's Android emulator) and
 * hands over the APK and the source code.
 *
 * - 3D games (battle royale and other shooters, survival, zombies, open world, racing, flight…) are written on Arin 3D,
 *   Arin's tested 3D engine (three.js in a WebView, assets/autogame/template): the model writes the game's config, its own
 *   rules and any engine changes; Arin adds the Android shell and builds it as an uploaded project.
 * - 2D games go to Arin's own Android build pipeline (Build mode) with the game-dev skills.
 *
 * Added on the owner's request (2026-12-11). It only adds to Arin: Build mode, the Games tab chat and every protected rule
 * work exactly as before (a build that still fails after its automatic fixes stops and asks, as the owner's
 * ask-before-building rule says).
 */
object AutoGame {
    @Serializable
    data class State(
        val description: String = "",
        val name: String = "",
        val engine: String = "",
        val mode: String = "",
        val summary: String = "",
        val limits: String = "",
        val design: String = "",
        val sessionId: String? = null,
        val seen: Int = 0,
        val phase: String = "",
        val result: String = "",
        val apkUrl: String = "",
        val sourceUrl: String = "",
        val repoUrl: String = "",
        val preview: Boolean = false,
        val steps: List<String> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    var state by mutableStateOf(State())
        private set
    /** Research, design or writing is running (the build itself runs in its Build-mode session). */
    var working by mutableStateOf(false)
        private set
    var live by mutableStateOf("")
        private set
    val steps = mutableStateListOf<String>()
    private var job: Job? = null
    private var loaded = false

    private const val WEBKIT = "1.18.0"

    fun dir(c: Context) = File(c.filesDir, "autogame")
    /** The 3D game's Android project (what's zipped and built). */
    fun projectDir(c: Context) = File(dir(c), "project")
    fun gameDir(c: Context) = File(projectDir(c), "app/src/main/assets/game")
    private fun stateFile(c: Context) = File(dir(c), "state.json")

    fun load(c: Context) {
        if (loaded) return
        loaded = true
        runCatching { state = json.decodeFromString(State.serializer(), stateFile(c).readText()) }
        steps.clear(); steps.addAll(state.steps)
    }

    private fun save(c: Context) {
        state = state.copy(steps = steps.toList().takeLast(120))
        runCatching { stateFile(c).apply { parentFile?.mkdirs() }.writeText(json.encodeToString(State.serializer(), state)) }
    }

    private fun step(c: Context, text: String) {
        steps += text
        while (steps.size > 120) steps.removeAt(0)
        state = state.copy(phase = text)
        save(c)
    }

    fun buildRunning(): Boolean = state.sessionId?.let { BuildRunner.sessions[it]?.running } == true
    fun busy(): Boolean = working || buildRunning()

    // ---------------- the one-step flow ----------------

    /** Makes the whole game from [description]. Returns a problem to show, or null when it started. */
    fun start(c: Context, vm: ChatViewModel, description: String): String? {
        val app = c.applicationContext
        val d = description.trim()
        if (d.isEmpty()) return "Describe the game first."
        if (busy()) return "A game is still being made — wait for it, or stop it."
        if (vm.githubToken().isBlank()) return "Sign in with GitHub in Settings first: Arin builds the game's APK on GitHub (and tests it on GitHub's Android emulator)."
        val b = Brain(vm.provider, vm.model, vm.key(vm.provider),
            if (vm.provider == Provider.Custom) com.arin.llm.CustomApi.Endpoint(vm.customBaseUrl, vm.customFormat) else null)
        steps.clear()
        state = State(description = d)
        save(app)
        working = true
        live = ""
        com.arin.app.ReplyService.hold(app, "autogame")
        job = ArinApp.scope.launch(Dispatchers.Main + com.arin.selffix.TabScope("games")) {
            try {
                step(app, "🔎 Researching this kind of game on the internet…")
                val research = research(d)
                step(app, "🧠 Designing the game (" + b.provider.label + ")…")
                val design = design(app, b, d, research)
                state = state.copy(name = design.name, engine = design.engine, mode = design.mode, summary = design.summary,
                    limits = design.limits, design = design.doc)
                step(app, "📋 \"${design.name}\" — " + (if (design.engine == "arin3d") "3D, on Arin 3D (mode: ${design.mode})" else "2D, Arin's Android builder"))
                if (design.engine == "arin3d") make3d(app, vm, b, design) else make2d(app, vm, b, design)
            } catch (e: CancellationException) {
                step(app, "⏹ Stopped. What's done so far is kept.")
                throw e
            } catch (e: Exception) {
                com.arin.CrashLog.record(app, e, "Auto Game Maker")
                step(app, "⚠️ " + (e.message ?: e.javaClass.simpleName))
                state = state.copy(result = "⚠️ The game couldn't be made: " + (e.message ?: e.javaClass.simpleName) +
                    "\n\nCheck the model and its key in the model menu at the top, then tap Make the game again.")
                save(app)
            } finally {
                working = false
                live = ""
                com.arin.app.ReplyService.release(app, "autogame")
                save(app)
            }
        }
        return null
    }

    fun stop(c: Context) {
        job?.cancel()
        state.sessionId?.let { BuildService.stop(c.applicationContext, it) }
    }

    /** Clears the last game from this screen (its project stays on GitHub and in the Build tab). */
    fun clear(c: Context): String? {
        if (busy()) return "Wait until the current game finishes (or stop it)."
        steps.clear()
        state = State()
        save(c.applicationContext)
        return null
    }

    // ---------------- research ----------------

    private suspend fun research(d: String): String = coroutineScope {
        val topic = d.take(160)
        val queries = listOf(
            "$topic game design core mechanics features",
            "$topic mobile game controls HUD best practices",
            "how to make a game like $topic gameplay systems",
        )
        queries.map { q ->
            async(Dispatchers.IO) { runCatching { "## $q\n" + com.arin.builder.WebTools.search(q).take(2_500) }.getOrDefault("") }
        }.awaitAll().filter { it.isNotBlank() }.joinToString("\n\n").take(7_000)
    }

    // ---------------- design ----------------

    private data class Design(val name: String, val engine: String, val mode: String, val summary: String, val limits: String, val doc: String)

    private suspend fun design(c: Context, b: Brain, d: String, research: String): Design {
        val system = asset(c, "autogame/designer.md")
        val prompt = "THE OWNER'S GAME DESCRIPTION:\n$d\n\nRESEARCHED ON THE INTERNET (notes, use what helps):\n" +
            research.ifBlank { "(no results)" } + "\n\nReply with the JSON object only."
        var text = ask(b, system, listOf(Turn(true, prompt)), "games:auto-design") { t -> live = t.takeLast(600) }
        var o = jsonIn(text)
        if (o == null) {
            text = ask(b, system, listOf(Turn(true, prompt), Turn(false, text.take(4_000)),
                Turn(true, "That wasn't one valid JSON object. Send it again as ONE valid JSON object only.")), "games:auto-design")
            o = jsonIn(text)
        }
        o ?: throw IllegalStateException("The model didn't send the game design.")
        val name = o.optString("name").trim().take(40).ifBlank { "My Game" }
        val engine = o.optString("engine").lowercase().let { if (it.contains("android") || it.contains("2d")) "android" else "arin3d" }
        val mode = o.optString("mode").lowercase().trim().let { m ->
            if (engine == "android") "2d" else listOf("battle_royale", "deathmatch", "zombies", "custom").firstOrNull { m.contains(it) } ?: "custom"
        }
        return Design(name, engine, mode, o.optString("summary").trim(), o.optString("limits").trim(), o.optString("design").trim().ifBlank { d })
    }

    private fun jsonIn(text: String): JSONObject? {
        val t = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = t.indexOf('{')
        val end = t.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(t.substring(start, end + 1)) }.getOrNull()
    }

    // ---------------- 3D: Arin 3D ----------------

    private suspend fun make3d(c: Context, vm: ChatViewModel, b: Brain, design: Design) {
        val slug = slugOf(design.name)
        val pkg = "com.arin.game." + slug.replace("-", "").filter { it.isLetterOrDigit() }.let { if (it.firstOrNull()?.isLetter() == true) it else "g$it" }.take(30)
        step(c, "🧱 Setting up Arin 3D (engine, three.js r187, game check, Android shell)…")
        withContext(Dispatchers.IO) {
            val proj = projectDir(c)
            proj.deleteRecursively()
            copyAssetDir(c, "autogame/template", proj)
            writeShell(c, proj, design.name, pkg)
        }
        val guide = withContext(Dispatchers.IO) { runCatching { GameSkills.ensureInstalled(c) }; GameSkills.buildGuide(c, design.doc, "android") }
        step(c, "✍️ Writing the game (${b.provider.label})…")
        val baseSystem = asset(c, "autogame/engine-rules.md")
        val system = if (guide.isNotBlank()) {
            "$baseSystem\n\n=== GAME-DEV SKILLS (apply where relevant to this 3D game) ===\n${guide.take(2_500)}"
        } else baseSystem
        val prompt = buildString {
            appendLine("Make this game on Arin 3D. Build EVERY point of the design, in full.")
            appendLine()
            appendLine("=== THE OWNER'S DESCRIPTION ===")
            appendLine(state.description)
            appendLine("=== THE GAME DESIGN (yours, approved) ===")
            appendLine("Name: ${design.name}\nMode: ${design.mode}\n")
            appendLine(design.doc.take(8_000))
            appendLine("=== END ===")
            appendLine()
            appendLine("The starter files you replace (send game-config.js and custom.js in full):")
            for (rel in listOf("game-config.js", "custom.js")) {
                val f = File(gameDir(c), rel)
                if (f.exists()) appendLine("=== CURRENT: app/src/main/assets/game/$rel ===\n" + f.readText().take(6_000) + "\n=== END CURRENT ===")
            }
        }
        var out = writeAll(c, b, system, prompt)
        var (n, notes) = applyFiles(c, out)
        if (n == 0) {
            step(c, "🔁 Retrying game code with explicit file markers…")
            val retryPrompt = prompt + "\n\nIMPORTANT: Reply ONLY with file blocks in this exact format:\n" +
                "=== FILE: app/src/main/assets/game/game-config.js ===\n<full file>\n=== END FILE ===\n" +
                "=== FILE: app/src/main/assets/game/custom.js ===\n<full file>\n=== END FILE ===\n=== DONE ==="
            out = writeAll(c, b, system, retryPrompt)
            val second = applyFiles(c, out)
            n = second.first
            notes = second.second
        }
        if (n == 0) {
            val preview = out.trim().replace(Regex("\\s+"), " ").take(240)
            val detail = buildList {
                if (notes.isNotEmpty()) add(notes.joinToString("; "))
                add(if (preview.isBlank()) "reply was empty or thinking-only" else "model replied: $preview")
            }.joinToString(" | ")
            throw IllegalStateException("The model didn't send any game files. ($detail)")
        }
        step(c, "✅ Written: $n file(s)" + (if (notes.isNotEmpty()) " — " + notes.joinToString("; ").take(300) else ""))
        state = state.copy(preview = true)
        save(c)
        val zip = withContext(Dispatchers.IO) { zipProject(c, slug) }
        step(c, "🛠 Building the APK on GitHub: game check (code + a 40-second bot match), then the Android emulator test…")
        val req = BuildRequest(
            description = "Build this game exactly as it is: \"${design.name}\", made by Arin's Auto Game Maker on Arin 3D (the 3D game is in " +
                "app/src/main/assets/game, run by the WebView in MainActivity). Fix only what the build, the game check " +
                "(lines starting with GAME ERROR) or the emulator test reports, keeping every feature of the game.",
            appName = design.name,
            provider = b.provider,
            model = b.model,
            apiKey = b.key,
            customBaseUrl = b.endpoint?.baseUrl.orEmpty(),
            customFormat = (b.endpoint?.format ?: vm.customFormat).name,
            effort = vm.effort,
            githubToken = vm.githubToken(),
            allowOtherSites = true,
            zipPath = zip.absolutePath,
            zipName = slug,
            requirements = "The owner's description:\n${state.description}\n\nThe game design:\n${design.doc}".take(20_000),
            testApp = vm.testApps,
            target = "github",
            consultHelper = vm.helperOn("games"),
            helperTab = "games",
            gameGuide = system,
        )
        startBuild(c, req)
    }

    private fun writeShell(c: Context, proj: File, name: String, pkg: String) {
        val safe = name.replace("\"", "").replace("\\", "")
        fun put(path: String, text: String) = File(proj, path).apply { parentFile?.mkdirs() }.writeText(text.trimIndent() + "\n")
        put("settings.gradle.kts", """
            pluginManagement {
                repositories {
                    google()
                    mavenCentral()
                    gradlePluginPortal()
                }
            }
            dependencyResolutionManagement {
                repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                repositories {
                    google()
                    mavenCentral()
                }
            }
            rootProject.name = "$safe"
            include(":app")
        """)
        put("build.gradle.kts", """
            plugins {
                // AGP 9 compiles Kotlin itself (built-in Kotlin); this line only picks the Kotlin version.
                id("com.android.application") version "${ProjectTemplate.AGP}" apply false
                id("org.jetbrains.kotlin.android") version "${ProjectTemplate.KOTLIN}" apply false
            }
        """)
        put("gradle.properties", """
            org.gradle.jvmargs=-Xmx4g -Dfile.encoding=UTF-8
            android.useAndroidX=true
            kotlin.code.style=official
            android.nonTransitiveRClass=true
        """)
        put("app/build.gradle.kts", """
            plugins {
                id("com.android.application")
            }

            android {
                namespace = "$pkg"
                compileSdk = ${ProjectTemplate.SDK}
                defaultConfig {
                    applicationId = "$pkg"
                    minSdk = 26
                    targetSdk = ${ProjectTemplate.SDK}
                    versionCode = 1
                    versionName = "1.0"
                }
                signingConfigs {
                    getByName("debug") {
                        if (file("signing.keystore").exists()) {
                            storeFile = file("signing.keystore")
                            storePassword = "android"
                            keyAlias = "app"
                            keyPassword = "android"
                        }
                    }
                }
                buildTypes { release { isMinifyEnabled = false } }
                compileOptions {
                    sourceCompatibility = JavaVersion.VERSION_17
                    targetCompatibility = JavaVersion.VERSION_17
                }
            }

            kotlin {
                compilerOptions {
                    jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
                }
            }

            dependencies {
                implementation("androidx.core:core-ktx:${ProjectTemplate.CORE}")
                implementation("androidx.webkit:webkit:$WEBKIT")
            }

            // Arin's game check before every build (when Node.js is installed — GitHub has it): the game's JavaScript must
            // parse, every import must exist, and a 40-second bot match in headless Chrome must run without an error.
            val checkGame = tasks.register<Exec>("checkGame") {
                group = "verification"
                description = "Checks the game in app/src/main/assets/game (tools/check-game.mjs)."
                workingDir = rootProject.projectDir
                commandLine("node", "tools/check-game.mjs", "app/src/main/assets/game")
                onlyIf { runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false) }
            }
            tasks.named("preBuild") { dependsOn(checkGame) }
        """)
        put("app/src/main/AndroidManifest.xml", """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <uses-permission android:name="android.permission.INTERNET" />
                <application
                    android:label="@string/app_name"
                    android:icon="@drawable/ic_launcher"
                    android:hardwareAccelerated="true"
                    android:theme="@android:style/Theme.Black.NoTitleBar.Fullscreen">
                    <activity
                        android:name=".MainActivity"
                        android:exported="true"
                        android:launchMode="singleTask"
                        android:screenOrientation="sensorLandscape"
                        android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboard|keyboardHidden|navigation|uiMode">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
        """)
        put("app/src/main/res/values/strings.xml", """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <string name="app_name">${safe.replace("&", "&amp;").replace("<", "&lt;").replace("'", "\\'")}</string>
            </resources>
        """)
        put("app/src/main/res/drawable/ic_launcher.xml", """
            <?xml version="1.0" encoding="utf-8"?>
            <vector xmlns:android="http://schemas.android.com/apk/res/android"
                android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
                <path android:fillColor="#1B263B" android:pathData="M0,0h108v108h-108z" />
                <path android:fillColor="#FFB000" android:pathData="M54,22a32,32 0,1 1,0 64a32,32 0,1 1,0 -64zM54,30a24,24 0,1 0,0 48a24,24 0,1 0,0 -48z" />
                <path android:fillColor="#FFB000" android:pathData="M51,14h6v30h-6zM51,64h6v30h-6zM14,51h30v6h-30zM64,51h30v6h-30z" />
                <path android:fillColor="#FFFFFF" android:pathData="M54,50a4,4 0,1 1,0 8a4,4 0,1 1,0 -8z" />
            </vector>
        """)
        val main = asset(c, "autogame/shell/MainActivity.kt.txt").replace("{{PKG}}", pkg)
        File(proj, "app/src/main/java/" + pkg.replace('.', '/') + "/MainActivity.kt").apply { parentFile?.mkdirs() }.writeText(main)
        put(".gitignore", """
            .gradle/
            build/
            app/build/
            local.properties
            .idea/
            *.iml
        """)
        put("README.md", """
            # $safe

            Made by Arin's Auto Game Maker on Arin 3D (three.js r187 in an Android WebView).

            - The game: `app/src/main/assets/game` — `game-config.js` (everything about this game), `custom.js` (its own rules),
              `engine/` (Arin 3D), `lib/three.bundle.js` (three.js + GLTFLoader).
            - Play it in a browser: serve `app/src/main/assets/game` with any web server and open `index.html`
              (`index.html?autotest=1` plays a match with bots by itself).
            - Before every build `tools/check-game.mjs` checks the game (needs Node.js; the play test uses Chrome).
            - Build: `./gradlew assembleDebug` (Android Studio opens it as it is).
        """)
    }

    private fun zipProject(c: Context, slug: String): File {
        val out = File(c.cacheDir, "autogame/$slug.zip").apply { parentFile?.mkdirs(); delete() }
        val root = projectDir(c)
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            root.walkTopDown().filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry("$slug/" + f.relativeTo(root).invariantSeparatorsPath))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return out
    }

    private fun copyAssetDir(c: Context, from: String, to: File) {
        val names = c.assets.list(from).orEmpty()
        if (names.isEmpty()) {
            to.parentFile?.mkdirs()
            c.assets.open(from).use { input -> to.outputStream().use { input.copyTo(it) } }
            return
        }
        to.mkdirs()
        for (n in names) copyAssetDir(c, "$from/$n", File(to, n))
    }

    // ---------------- 2D: Arin's Android builder ----------------

    private suspend fun make2d(c: Context, vm: ChatViewModel, b: Brain, design: Design) {
        step(c, "🛠 Writing and building the Android game on GitHub (then the Android emulator test)…")
        val guide = withContext(Dispatchers.IO) { runCatching { GameSkills.ensureInstalled(c) }; GameSkills.buildGuide(c, design.doc, "android") }
        val req = BuildRequest(
            description = "Make this game as an Android app, complete, exactly as designed (Arin's Auto Game Maker; the owner " +
                "gave only the description — build every feature of the design):\n\nName: ${design.name}\n\n" + design.doc.take(14_000),
            appName = design.name,
            provider = b.provider,
            model = b.model,
            apiKey = b.key,
            customBaseUrl = b.endpoint?.baseUrl.orEmpty(),
            customFormat = (b.endpoint?.format ?: vm.customFormat).name,
            effort = vm.effort,
            githubToken = vm.githubToken(),
            allowOtherSites = true,
            requirements = "The owner's description:\n${state.description}\n\nThe game design:\n${design.doc}".take(20_000),
            testApp = vm.testApps,
            target = "github",
            consultHelper = vm.helperOn("games"),
            helperTab = "games",
            gameGuide = guide,
        )
        startBuild(c, req)
    }

    private fun startBuild(c: Context, req: BuildRequest) {
        val session = BuildRunner.createSession()
        state = state.copy(sessionId = session.id, seen = 0)
        save(c)
        BuildService.start(c, req, session)
    }

    /** Called by the screen: when the build finishes, its APK (or what went wrong) becomes the result. */
    fun sync(c: Context) {
        val id = state.sessionId ?: return
        val session = BuildRunner.sessions[id] ?: BuildRunner.sessionFor(c, id) ?: return
        if (session.running) return
        val results = session.timeline.filterIsInstance<TimelineItem.Result>()
        if (results.size <= state.seen) return
        val r = results.last()
        val p = session.project?.takeIf { it.owner != BuildAgent.LOCAL_OWNER }
        state = state.copy(
            seen = results.size,
            apkUrl = r.apkUrl.orEmpty(),
            sourceUrl = p?.let { BuildRunner.sourceZipUrl(it) }.orEmpty(),
            repoUrl = p?.let { BuildRunner.repoPage(it) } ?: r.repoUrl.orEmpty(),
            result = when {
                r.success && r.apkUrl != null -> buildString {
                    append("✅ **${state.name} is ready** — built on GitHub, game-checked and tested on the Android emulator.\n\n")
                    if (r.explanation.isNotBlank()) append(r.explanation.trim()).append("\n\n")
                    append("Tell the Games tab or Build tab what to change — the new version installs over this one.")
                }
                r.success -> "✅ " + r.message.take(2_000)
                r.message == "Stopped." -> "⏹ The build was stopped. Open it in the Build tab and say \"try again\" to carry on."
                else -> "⚠️ **The build didn't finish.**\n\n" + r.message.take(3_000) +
                    "\n\nIt's in the Build tab's Projects: say \"try again\" there to carry on from where it stopped."
            },
        )
        steps += if (r.success) "🎉 Done" else "⚠️ The build stopped"
        save(c)
    }

    // ---------------- the model ----------------

    private data class Brain(val provider: Provider, val model: String, val key: String, val endpoint: com.arin.llm.CustomApi.Endpoint?)

    private suspend fun ask(b: Brain, system: String, turns: List<Turn>, conv: String, maxTokens: Int? = null, quick: Boolean = false, onText: (String) -> Unit = {}): String {
        Llm.directConvs += conv
        suspend fun runOnce(mt: Int?, q: Boolean): Pair<String, Int> {
            val sb = StringBuilder()
            var thinkChars = 0
            var last = 0L
            Llm.stream(b.provider, b.key, b.model, system, turns, maxTokens = mt, endpoint = b.endpoint, conv = conv, quick = q).collect { d ->
                when (d) {
                    is Delta.Text -> {
                        sb.append(d.text)
                        val now = System.currentTimeMillis()
                        if (now - last > 200) { last = now; onText(sb.toString()) }
                    }
                    is Delta.Thinking -> thinkChars += d.text.length
                }
            }
            onText(sb.toString())
            return sb.toString() to thinkChars
        }
        val first = try {
            runOnce(maxTokens, quick)
        } catch (e: com.arin.llm.LlmException) {
            val m = e.message.orEmpty().lowercase()
            if ((maxTokens != null || quick) && ("max_tokens" in m || "max tokens" in m || "context" in m || "range" in m || "400" in m)) {
                runOnce(null, false)
            } else throw e
        }
        if (first.first.isNotBlank() || (maxTokens == null && !quick)) return first.first
        // Empty text with custom max_tokens/quick: retry with the exact default request shape that worked in design().
        return runOnce(null, false).first
    }

    private val moreLine = Regex("""(?m)^=+\s*MORE\s*=+\s*$""")
    private val fileLine = Regex("""(?m)^=+\s*FILE:\s*(.+?)\s*=*\s*$""")

    /** All the files, also when they come in several replies (=== MORE ===). */
    private suspend fun writeAll(c: Context, b: Brain, system: String, prompt: String): String {
        val turns = mutableListOf(Turn(true, prompt))
        val all = StringBuilder()
        for (round in 0 until 8) {
            val reply = ask(b, system, turns, "games:auto-write", maxTokens = if (b.provider == Provider.Custom) null else com.arin.builder.BUILD_MAX_TOKENS, quick = false) { t ->
                fileLine.findAll(t).lastOrNull()?.groupValues?.get(1)?.let { live = "Writing " + it.trim('`', ' ').substringAfter("assets/game/") }
            }
            all.append(reply).append('\n')
            if (!moreLine.containsMatchIn(reply)) break
            turns += Turn(false, reply)
            turns += Turn(true, "Continue: write the remaining files in the same format. End with the line === DONE === when every file is written.")
        }
        live = ""
        return all.toString()
    }

    /** Only files of the game (never three.js itself); downloads only into the game's models/sounds/textures. */
    private fun gamePath(raw: String): String? {
        var p = raw.trim().trim('`', '"', '\'', ' ', '*').removePrefix("./").removePrefix("/")
        if (p.isBlank() || p.contains("..")) return null
        if (!p.startsWith("app/src/main/assets/game/")) p = "app/src/main/assets/game/" + p.removePrefix("game/")
        if (p.endsWith("lib/three.bundle.js")) return null
        return p
    }

    private suspend fun applyFiles(c: Context, output: String): Pair<Int, List<String>> = withContext(Dispatchers.IO) {
        val parsed = BuildAgent.parse(output)
        val notes = mutableListOf<String>()
        var changed = 0
        val proj = projectDir(c)
        parsed.files.forEach { (raw, content) ->
            val path = gamePath(raw) ?: run { notes += "left out $raw"; return@forEach }
            val f = File(proj, path)
            if (content.trim() == "DELETE") { if (f.delete()) changed++ }
            else { f.parentFile?.mkdirs(); f.writeText(content); changed++ }
        }
        parsed.downloads.forEach { (url, raw) ->
            val path = gamePath(raw)
            if (path == null || !Regex("/game/(models|sounds|textures)/").containsMatchIn(path)) { notes += "skipped a download to $raw"; return@forEach }
            val bytes = download(url)
            if (bytes == null) notes += "couldn't download $url (the game uses its built-in look instead)"
            else { File(proj, path).apply { parentFile?.mkdirs(); writeBytes(bytes) }; changed++ }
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

    private fun asset(c: Context, path: String): String = c.assets.open(path).bufferedReader().use { it.readText() }

    private fun slugOf(name: String) = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).trim('-').ifBlank { "my-game" }
}
