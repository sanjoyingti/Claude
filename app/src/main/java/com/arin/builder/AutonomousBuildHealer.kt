package com.arin.builder

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Autonomous self-correcting build loop and dependency management engine for Arin.
 *
 * Intercepts Gradle / `kotlinc` / `aapt2` compiler logs, diagnoses failures, resolves and injects
 * missing Maven/Gradle dependencies (via `KotlinLibraries` + live Maven Central lookup), applies
 * deterministic source/Gradle patches, and orchestrates iterative verify-and-heal rounds inside an
 * isolated project workspace without touching unrelated code or the user's Custom API settings.
 */
object AutonomousBuildHealer {

    enum class ErrorKind {
        UnresolvedReference,
        MissingDependency,
        UnsupportedEscape,
        MissingRepository,
        JvmTargetMismatch,
        ResourceCompilation,
        Unknown,
    }

    data class BuildDiagnostic(
        val kind: ErrorKind,
        val filePath: String? = null,
        val line: Int? = null,
        val symbolOrArtifact: String = "",
        val rawLine: String,
    )

    data class HealAction(
        val description: String,
        val modifiedFiles: List<String> = emptyList(),
        val addedDependencies: List<String> = emptyList(),
    )

    data class HealPassResult(
        val diagnostics: List<BuildDiagnostic>,
        val actions: List<HealAction>,
        val resolvedCount: Int,
        val needsModelFix: Boolean,
        val summary: String,
    )

    data class LoopOutcome(
        val succeeded: Boolean,
        val rounds: Int,
        val appliedActions: List<HealAction>,
        val lastLog: String,
    )

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val kotlincErrorRegex = Regex("""(?m)^e:\s+(?:file://)?([^\s:]+\.kt):(\d+)(?::\d+)?\s+(.+)$""")
    private val unresolvedRefRegex = Regex("""Unresolved reference(?::\s*|\s+')([A-Za-z0-9_.]+)'?""")
    private val missingArtifactRegex = Regex("""Could not find\s+([\w.-]+:[\w.-]+(?::[\w.-]+)?)""")
    private val unsupportedEscapeRegex = Regex("""Unsupported escape sequence""")
    private val jvmMismatchRegex = Regex("""Cannot inline bytecode built with JVM target|Inconsistent JVM-target compatibility""")
    private val aaptResourceRegex = Regex("""(?m)(?:AAPT:\s*error:|Android resource linking failed)(.*)$""")

    /** Parses raw Gradle / `kotlinc` / `aapt2` logs into structured [BuildDiagnostic] items. */
    fun parseBuildLog(log: String): List<BuildDiagnostic> {
        val out = mutableListOf<BuildDiagnostic>()
        val seen = mutableSetOf<String>()

        kotlincErrorRegex.findAll(log).forEach { m ->
            val file = m.groupValues[1]
            val line = m.groupValues[2].toIntOrNull()
            val msg = m.groupValues[3].trim()
            val (kind, sym) = when {
                unsupportedEscapeRegex.containsMatchIn(msg) -> ErrorKind.UnsupportedEscape to ""
                unresolvedRefRegex.containsMatchIn(msg) -> {
                    val s = unresolvedRefRegex.find(msg)?.groupValues?.get(1).orEmpty()
                    ErrorKind.UnresolvedReference to s
                }
                else -> ErrorKind.Unknown to ""
            }
            val key = "$kind|$file|$line|$sym"
            if (seen.add(key)) {
                out += BuildDiagnostic(kind, file, line, sym, m.value.trim())
            }
        }

        missingArtifactRegex.findAll(log).forEach { m ->
            val coord = m.groupValues[1].trimEnd('.')
            val key = "${ErrorKind.MissingDependency}|$coord"
            if (seen.add(key)) {
                out += BuildDiagnostic(
                    kind = ErrorKind.MissingDependency,
                    symbolOrArtifact = coord,
                    rawLine = m.value.trim(),
                )
            }
        }

        if (jvmMismatchRegex.containsMatchIn(log)) {
            out += BuildDiagnostic(
                kind = ErrorKind.JvmTargetMismatch,
                rawLine = jvmMismatchRegex.find(log)?.value.orEmpty(),
            )
        }

        aaptResourceRegex.findAll(log).forEach { m ->
            val key = "${ErrorKind.ResourceCompilation}|${m.groupValues[1].trim()}"
            if (seen.add(key)) {
                out += BuildDiagnostic(
                    kind = ErrorKind.ResourceCompilation,
                    rawLine = m.value.trim(),
                )
            }
        }

        return out
    }

    /**
     * Queries Maven Central's public Solr API to resolve the latest stable version of a `group:artifact`
     * coordinate (or class/symbol name) when it isn't already in [KotlinLibraries].
     */
    fun resolveLatestMavenCoordinate(groupOrSymbol: String, artifact: String? = null): String? {
        val query = if (!artifact.isNullOrBlank()) {
            "g:\"$groupOrSymbol\" AND a:\"$artifact\""
        } else {
            "fc:\"$groupOrSymbol\""
        }
        val url = "https://search.maven.org/solrsearch/select?q=" +
            URLEncoder.encode(query, "UTF-8") + "&rows=1&wt=json"
        val req = Request.Builder().url(url).header("User-Agent", "Arin-AutoHealer").build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                val docs = org.json.JSONObject(body)
                    .optJSONObject("response")
                    ?.optJSONArray("docs") ?: return@use null
                if (docs.length() == 0) return@use null
                val first = docs.getJSONObject(0)
                val g = first.optString("g", "")
                val a = first.optString("a", "")
                val v = first.optString("latestVersion", first.optString("v", ""))
                if (g.isNotBlank() && a.isNotBlank() && v.isNotBlank()) "$g:$a:$v" else null
            }
        }.getOrNull()
    }

    /**
     * Runs one deterministic self-healing pass over [projectDir] using [buildLog]:
     * 1. Scans all `.kt` imports via [KotlinLibraries.needed] and injects any missing Gradle dependencies.
     * 2. Fixes `Unsupported escape sequence` regex literals (converting `"...\s..."` to raw `"""..."""`).
     * 3. Ensures `mavenCentral()` and `google()` (and `jitpack.io` when a `com.github.*` artifact fails)
     *    are declared in `settings.gradle.kts` / `settings.gradle`.
     */
    fun healProjectOnce(
        projectDir: File,
        buildLog: String,
        allowNetworkLookup: Boolean = true,
    ): HealPassResult {
        val diagnostics = parseBuildLog(buildLog)
        val actions = mutableListOf<HealAction>()
        var resolved = 0

        // 1. Auto-detect and inject missing dependencies from Kotlin imports.
        val gradleFile = listOf(
            File(projectDir, "app/build.gradle.kts"),
            File(projectDir, "app/build.gradle"),
        ).firstOrNull { it.isFile }

        if (gradleFile != null) {
            val isKts = gradleFile.name.endsWith(".kts")
            val gradleText = gradleFile.readText()
            val existing = KotlinLibraries.inGradle(gradleText)
            val ktFiles = projectDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .associate { it.relativeTo(projectDir).path to it.readText() }

            val missingDeps = KotlinLibraries.needed(ktFiles, existing).toMutableList()

            // Also resolve explicit missing Maven coordinates reported by Gradle if network lookup is enabled.
            if (allowNetworkLookup) {
                diagnostics.filter { it.kind == ErrorKind.MissingDependency }.forEach { d ->
                    val parts = d.symbolOrArtifact.split(":")
                    if (parts.size >= 2) {
                        val key = "${parts[0]}:${parts[1]}"
                        if (key !in existing && missingDeps.none { KotlinLibraries.key(it) == key }) {
                            resolveLatestMavenCoordinate(parts[0], parts[1])?.let { coord ->
                                missingDeps += coord
                            }
                        }
                    }
                }
            }

            if (missingDeps.isNotEmpty()) {
                val updated = KotlinLibraries.addToGradle(gradleText, missingDeps, kts = isKts)
                if (updated != null && updated != gradleText) {
                    gradleFile.writeText(updated)
                    resolved += missingDeps.size
                    actions += HealAction(
                        description = "Auto-added ${missingDeps.size} missing Gradle dependenc${if (missingDeps.size == 1) "y" else "ies"}",
                        modifiedFiles = listOf(gradleFile.relativeTo(projectDir).path),
                        addedDependencies = missingDeps,
                    )
                }
            }
        }

        // 2. Auto-fix Kotlin unsupported escape sequences in Regex("...") calls.
        val escapeFiles = diagnostics
            .filter { it.kind == ErrorKind.UnsupportedEscape && !it.filePath.isNullOrBlank() }
            .mapNotNull { it.filePath }
            .distinct()
        for (rawPath in escapeFiles) {
            val target = resolveProjectFile(projectDir, rawPath) ?: continue
            val before = target.readText()
            val after = fixRegexEscapeSequences(before)
            if (after != before) {
                target.writeText(after)
                resolved++
                actions += HealAction(
                    description = "Converted invalid Regex escape sequence to raw triple-quoted string",
                    modifiedFiles = listOf(target.relativeTo(projectDir).path),
                )
            }
        }

        // 3. Auto-add JitPack repository when a com.github.* dependency cannot be resolved.
        val needsJitPack = diagnostics.any {
            it.kind == ErrorKind.MissingDependency && it.symbolOrArtifact.startsWith("com.github.")
        }
        if (needsJitPack) {
            val settingsFile = listOf(
                File(projectDir, "settings.gradle.kts"),
                File(projectDir, "settings.gradle"),
            ).firstOrNull { it.isFile }
            if (settingsFile != null) {
                val before = settingsFile.readText()
                val after = ensureJitPackRepository(before, isKts = settingsFile.name.endsWith(".kts"))
                if (after != null && after != before) {
                    settingsFile.writeText(after)
                    resolved++
                    actions += HealAction(
                        description = "Added JitPack Maven repository for GitHub dependency resolution",
                        modifiedFiles = listOf(settingsFile.relativeTo(projectDir).path),
                    )
                }
            }
        }

        val needsModelFix = diagnostics.isNotEmpty() && actions.isEmpty()
        val summary = if (actions.isEmpty()) {
            "Found ${diagnostics.size} diagnostic(s); escalating to AI code-fix pass."
        } else {
            actions.joinToString("; ") { it.description }
        }
        return HealPassResult(
            diagnostics = diagnostics,
            actions = actions,
            resolvedCount = resolved,
            needsModelFix = needsModelFix,
            summary = summary,
        )
    }

    /**
     * Executes an autonomous build -> diagnose -> heal -> re-verify loop in an isolated workspace.
     *
     * @param projectDir Root directory of the Android/Kotlin project.
     * @param maxRounds Safety cap on automated heal iterations.
     * @param runBuild Callback that executes the build (e.g., `./gradlew assembleDebug`) and returns
     *   `Pair(succeeded, combinedOutputLog)`.
     * @param onModelFallback Optional callback invoked when deterministic healing finds no local
     *   patch, allowing the LLM agent to inspect diagnostics and edit files before the next round.
     */
    suspend fun runSelfHealingLoop(
        projectDir: File,
        maxRounds: Int = 6,
        allowNetworkLookup: Boolean = true,
        runBuild: suspend (round: Int) -> Pair<Boolean, String>,
        onModelFallback: (suspend (diagnostics: List<BuildDiagnostic>, log: String) -> Boolean)? = null,
    ): LoopOutcome {
        val allActions = mutableListOf<HealAction>()
        var lastLog = ""
        for (round in 1..maxRounds) {
            val (ok, log) = runBuild(round)
            lastLog = log
            if (ok) {
                return LoopOutcome(
                    succeeded = true,
                    rounds = round,
                    appliedActions = allActions,
                    lastLog = log,
                )
            }
            val pass = healProjectOnce(projectDir, log, allowNetworkLookup = allowNetworkLookup)
            allActions += pass.actions
            if (pass.actions.isNotEmpty()) continue
            if (onModelFallback != null && pass.diagnostics.isNotEmpty()) {
                val patched = onModelFallback(pass.diagnostics, log)
                if (patched) continue
            }
            return LoopOutcome(
                succeeded = false,
                rounds = round,
                appliedActions = allActions,
                lastLog = log,
            )
        }
        return LoopOutcome(
            succeeded = false,
            rounds = maxRounds,
            appliedActions = allActions,
            lastLog = lastLog,
        )
    }

    /** Converts `Regex("...\\s...")` with single-escaped regex tokens into raw `Regex("""...""")`. */
    fun fixRegexEscapeSequences(source: String): String {
        val singleQuoteRegexCall = Regex("""Regex\("([^"\n]*\\(?:s|d|w|b|S|D|W|B)[^"\n]*)"\)""")
        return singleQuoteRegexCall.replace(source) { m ->
            val inner = m.groupValues[1]
            "Regex(\"\"\"$inner\"\"\")"
        }
    }

    /** Inserts JitPack into `dependencyResolutionManagement { repositories { ... } }` if missing. */
    fun ensureJitPackRepository(settingsText: String, isKts: Boolean): String? {
        if (settingsText.contains("jitpack.io")) return null
        val anchor = Regex("""mavenCentral\(\)""").find(settingsText) ?: return null
        val addition = if (isKts) "\n        maven(url = \"https://jitpack.io\")" else "\n        maven { url 'https://jitpack.io' }"
        return settingsText.substring(0, anchor.range.last + 1) + addition + settingsText.substring(anchor.range.last + 1)
    }

    private fun resolveProjectFile(projectDir: File, rawPath: String): File? {
        val direct = File(rawPath)
        if (direct.isFile) return direct
        val rel = File(projectDir, rawPath.removePrefix("/"))
        if (rel.isFile) return rel
        return null
    }
}
