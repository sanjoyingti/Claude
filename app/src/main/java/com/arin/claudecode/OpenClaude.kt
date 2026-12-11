package com.arin.claudecode

import android.content.Context
import com.arin.terminal.Linux
import com.arin.terminal.Shell
import org.json.JSONObject
import java.io.File

/**
 * Integrates the OpenClaude harness & full tool suite (bundled byte-for-byte in assets/openclaude-src.tar.gz)
 * into Arin's built-in Linux environment. Runs on Node.js >= 20 via /usr/local/lib/arin-openclaude/dist/cli.mjs
 * and exposes all OpenClaude tools (Agent, Bash, Read, Edit, Write, Glob, Grep, WebFetch, WebSearch, TodoWrite,
 * NotebookEdit, TaskCreate/Get/Update/List/Output/Stop, Enter/ExitPlanMode, Enter/ExitWorktree, AskUserQuestion,
 * Skill, Brief, SendMessage, TeamCreate/Delete, ListMcpResources, ReadMcpResource, ToolSearch) plus Arin's MCP tools.
 */
object OpenClaude {
    const val DIR = "/usr/local/lib/arin-openclaude"
    const val CLI_MJS = "$DIR/dist/cli.mjs"
    const val BIN = "/usr/local/bin/openclaude"

    /** Every built-in tool in OpenClaude (src/tools.ts). */
    val ALL_TOOLS: List<String> = listOf(
        "Agent",
        "TaskOutput",
        "Bash",
        "Glob",
        "Grep",
        "ExitPlanMode",
        "Read",
        "Edit",
        "Write",
        "NotebookEdit",
        "WebFetch",
        "TodoWrite",
        "WebSearch",
        "TaskStop",
        "AskUserQuestion",
        "Skill",
        "EnterPlanMode",
        "TaskCreate",
        "TaskGet",
        "TaskUpdate",
        "TaskList",
        "EnterWorktree",
        "ExitWorktree",
        "SendMessage",
        "TeamCreate",
        "TeamDelete",
        "Brief",
        "ListMcpResources",
        "ReadMcpResource",
        "ToolSearch",
        "LSP",
        "VerifyPlanExecution",
    )

    val ALL_TOOLS_CSV: String = ALL_TOOLS.joinToString(",")

    /** Autonomous tool-routing instructions so models use every OpenClaude tool proactively like the OpenClaude CLI. */
    const val AGENTIC_TOOL_GUIDE =
        "\n\nOPENCLAUDE FULL HARNESS MODE: You are running inside the full OpenClaude agentic harness with every built-in tool unlocked and auto-approved. " +
        "Proactively choose and chain the best tools whenever a task needs them: " +
        "use Read/Glob/Grep/LSP to inspect code and symbols before editing; " +
        "use Edit/Write/NotebookEdit for exact file changes; " +
        "use Bash for shell commands, builds, tests, git, and Android/APK toolchains; " +
        "use Agent (subagents) and TeamCreate/SendMessage/TeamDelete to parallelize complex research or multi-file work; " +
        "use TaskCreate/TaskUpdate/TaskList/TaskGet/TaskOutput/TaskStop and TodoWrite to track multi-step plans; " +
        "use EnterPlanMode/ExitPlanMode/VerifyPlanExecution for structured architecture changes and EnterWorktree/ExitWorktree for isolated git branches; " +
        "use WebSearch/WebFetch for live internet research; " +
        "use Skill, Brief, AskUserQuestion, ListMcpResources, ReadMcpResource, and Arin's MCP tools (mcp__arin__*, including mcp__arin__find_images and mcp__arin__find_videos whenever the user asks to show or find pictures/images/videos, and ALWAYS call mcp__arin__deliver_file with the file path whenever you create a zip, apk, pdf, document, archive, or any file for the user so it appears as a downloadable card directly in chat) for Arin-native actions. " +
        "ARIN LINUX TOOLCHAIN (available in Bash; if any command is missing, run arin-tools install or apt/pip/npm): " +
        "adb, curl, wget, apkeditor, bundletool, apkanalyzer, aapt2, apktool, jadx, dex2jar, baksmali, smali, vineflower, cfr, " +
        "androguard, dexdump, strings, readelf, patchelf, ripgrep (rg), xmllint, protoc, unzip, 7zz, zstd, brotli, sed, python3, " +
        "d8, r8, keytool, openssl, ImageMagick (convert), rsvg-convert, cwebp, optipng, osv-scanner, proguard, retrace, logcat, " +
        "frida-tools (frida), zipalign, apksigner, uber-apk-signer, rebuild-sign.sh, arin-verify-apk, arin-tools, arin-update-tools, arin-doctor."


    private fun esc(s: String) = s.replace("'", "'\\''")

    fun installedSync(context: Context): Boolean =
        File(Linux.rootfs(context), CLI_MJS.removePrefix("/")).let { it.exists() && it.length() > 10_000L }

    suspend fun installed(context: Context): Boolean {
        if (installedSync(context)) return true
        return Shell.run(context, "[ -s $CLI_MJS ] && echo yes || echo no", 20_000).stdout.contains("yes")
    }

    /**
     * Unpack the bundled OpenClaude source into Arin's Linux, install Node.js >= 20 + npm dependencies,
     * and build dist/cli.mjs with Bun (or esbuild fallback). Returns null on success or an error message.
     */
    suspend fun install(context: Context, log: (String) -> Unit): String? {
        if (!Linux.installed(context)) return "Install Arin's Linux first: Settings → Linux → Install Linux."
        val root = Linux.rootfs(context)
        val targetDir = File(root, DIR.removePrefix("/")).apply { mkdirs() }
        // Fast path: if GitHub Actions pre-built assets/openclaude-cli.mjs into the APK, install it in seconds.
        val prebuiltOk = runCatching {
            val distDir = File(targetDir, "dist").apply { mkdirs() }
            val dstMjs = File(distDir, "cli.mjs")
            context.assets.open("openclaude-cli.mjs").use { input -> dstMjs.outputStream().use { input.copyTo(it) } }
            dstMjs.length() > 10_000L
        }.getOrDefault(false)
        if (prebuiltOk) {
            log("Installed pre-built OpenClaude bundle — setting up Node.js launcher…")
            val fastScript = """
                if ! command -v node >/dev/null 2>&1; then
                  apt-get update -qq >/dev/null 2>&1 || true
                  apt-get install -y -qq nodejs ripgrep git python3 >/dev/null 2>&1 || true
                fi
                printf '#!/bin/sh\nfor _p in /etc/profile.d/*.sh; do [ -r "${'$'}_p" ] && . "${'$'}_p" >/dev/null 2>&1; done\nexport PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:${'$'}PATH"\nexec node $CLI_MJS "${'$'}@"\n' > $BIN
                chmod 755 $BIN
                command -v node >/dev/null 2>&1 && echo ARIN_OPENCLAUDE_OK || echo ARIN_OPENCLAUDE_FAIL
            """.trimIndent()
            val fr = Shell.run(context, fastScript, timeoutMs = 10 * 60_000L)
            if (fr.stdout.contains("ARIN_OPENCLAUDE_OK")) {
                log("OpenClaude harness & all 32 tools ready ✓")
                return null
            }
        }
        val tgzFile = File(root, "tmp/openclaude-src.tar.gz").apply { parentFile?.mkdirs() }
        val fallbackScript = File(root, "tmp/openclaude-build-fallback.mjs")

        log("Unpacking OpenClaude source into Arin's Linux…")
        runCatching {
            context.assets.open("openclaude-src.tar.gz").use { input ->
                tgzFile.outputStream().use { input.copyTo(it) }
            }
            context.assets.open("openclaude-build-fallback.mjs").use { input ->
                fallbackScript.outputStream().use { input.copyTo(it) }
            }
        }.onFailure {
            return "Couldn't read OpenClaude bundle from app assets: ${it.message}"
        }

        log("Installing Node.js, dependencies, and building OpenClaude harness (first time may take a few minutes)…")
        val script = """
            set -o pipefail
            mkdir -p $DIR/scripts
            tar -xzf /tmp/openclaude-src.tar.gz -C $DIR
            cp -f /tmp/openclaude-build-fallback.mjs $DIR/scripts/build-node.mjs
            rm -f /tmp/openclaude-src.tar.gz /tmp/openclaude-build-fallback.mjs

            # Ensure Node.js >= 20
            NEED_NODE=0
            if ! command -v node >/dev/null 2>&1; then
              NEED_NODE=1
            else
              NV=${'$'}(node -v 2>/dev/null | sed 's/^v//' | cut -d. -f1)
              [ -z "${'$'}NV" ] || [ "${'$'}NV" -lt 20 ] && NEED_NODE=1
            fi
            if [ "${'$'}NEED_NODE" = 1 ]; then
              echo "Installing Node.js 20+…"
              apt-get update -qq >/dev/null 2>&1 || true
              apt-get install -y -qq curl ca-certificates gnupg ripgrep git python3 >/dev/null 2>&1 || true
              curl -fsSL https://deb.nodesource.com/setup_20.x | bash - >/dev/null 2>&1 || true
              apt-get install -y -qq nodejs >/dev/null 2>&1 || apt-get install -y -qq nodejs npm >/dev/null 2>&1 || true
            else
              apt-get install -y -qq ripgrep git python3 >/dev/null 2>&1 || true
            fi

            if ! command -v node >/dev/null 2>&1; then
              echo "Node.js installation failed."
              echo ARIN_OPENCLAUDE_FAIL; exit 0
            fi
            echo "Node.js: ${'$'}(node -v)"

            cd $DIR
            echo "Installing npm packages…"
            npm install --no-audit --no-fund --ignore-scripts 2>&1 | tail -n 8

            # Try Bun first (OpenClaude's primary bundler), then fall back to esbuild
            BUILT=0
            if ! command -v bun >/dev/null 2>&1 && [ ! -x /root/.bun/bin/bun ]; then
              echo "Installing Bun…"
              curl -fsSL https://bun.sh/install | bash >/dev/null 2>&1 || true
            fi
            export PATH="/root/.bun/bin:${'$'}PATH"
            if command -v bun >/dev/null 2>&1; then
              echo "Building OpenClaude with Bun…"
              if bun run build 2>&1 | tail -n 10 && [ -s $CLI_MJS ]; then
                BUILT=1
              fi
            fi
            if [ "${'$'}BUILT" != 1 ]; then
              echo "Building OpenClaude with esbuild fallback…"
              npm install --no-save --no-audit --no-fund esbuild >/dev/null 2>&1 || true
              if node scripts/build-node.mjs 2>&1 | tail -n 10 && [ -s $CLI_MJS ]; then
                BUILT=1
              fi
            fi

            if [ "${'$'}BUILT" = 1 ]; then
              printf '#!/bin/sh\nfor _p in /etc/profile.d/*.sh; do [ -r "${'$'}_p" ] && . "${'$'}_p" >/dev/null 2>&1; done\nexport PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:${'$'}PATH"\nexec node $CLI_MJS "${'$'}@"\n' > $BIN
              chmod 755 $BIN
              timeout 60 node $CLI_MJS --version 2>&1 | head -n 2
              echo ARIN_OPENCLAUDE_OK
            else
              echo ARIN_OPENCLAUDE_FAIL
            fi
        """.trimIndent()

        val r = Shell.run(context, script, timeoutMs = 45 * 60_000L)
        r.stdout.lines()
            .filter { it.isNotBlank() && !it.contains("ARIN_OPENCLAUDE_") }
            .takeLast(14)
            .forEach(log)

        return if (r.stdout.contains("ARIN_OPENCLAUDE_OK") && installedSync(context)) {
            log("OpenClaude harness & all tools installed ✓")
            null
        } else {
            "OpenClaude install failed. " + (r.stdout.lines().lastOrNull { it.isNotBlank() && !it.contains("ARIN_OPENCLAUDE_") } ?: r.stderr).trim().takeLast(300)
        }
    }

    /**
     * Environment variables for running OpenClaude directly against any provider:
     * - "openai": native OpenAI / OpenRouter / DeepSeek / Ollama / Gemini-OpenAI shim (no cc-bridge.py needed!)
     * - "anthropic": direct Anthropic Messages API
     * - "pro": Claude Pro/Max OAuth token
     */
    fun forceCodexOn(c: Context) = com.arin.data.Settings(c).secret("OPENCLAUDE_FORCE_CODEX") == "on"
    fun setForceCodexOn(c: Context, on: Boolean) = com.arin.data.Settings(c).setSecret("OPENCLAUDE_FORCE_CODEX", if (on) "on" else "off")
    fun reasoningEffort(c: Context): String = com.arin.data.Settings(c).secret("OPENCLAUDE_REASONING").ifBlank { "auto" }
    fun setReasoningEffort(c: Context, level: String) = com.arin.data.Settings(c).setSecret("OPENCLAUDE_REASONING", level)

    fun envFor(kind: String, base: String, key: String, model: String, tokenFile: String = ClaudeCode.tokenFile(), forceCodex: Boolean = false, reasoning: String = "auto"): String {
        val effectiveModel = if (kind == "openai" && reasoning in setOf("low", "medium", "high", "xhigh") && !model.contains("?")) "$model?reasoning=$reasoning" else model
        val m = esc(effectiveModel)
        val b = esc(base.trimEnd('/'))
        val k = esc(key)
        val allToolFlags = "CLAUDE_CODE_EXPERIMENTAL_AGENT_TEAMS=1 ENABLE_LSP_TOOL=1 CLAUDE_CODE_VERIFY_PLAN=true ENABLE_TOOL_SEARCH=false"
        val quiet = "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 DISABLE_AUTOUPDATER=1 DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 $allToolFlags"
        return when (kind) {
            "openai" -> {
                val apiBase = if (b.endsWith("/chat/completions")) b.removeSuffix("/chat/completions") else b
                val codexFlag = if (forceCodex) "CLAUDE_CODE_FORCE_CODEX=1 " else ""
                "unset ANTHROPIC_API_KEY ANTHROPIC_BASE_URL ANTHROPIC_AUTH_TOKEN ANTHROPIC_MODEL CLAUDE_CODE_OAUTH_TOKEN CLAUDE_CODE_USE_GEMINI; " +
                    "export CLAUDE_CODE_USE_OPENAI=1 ${codexFlag}OPENAI_API_KEY='$k' CODEX_API_KEY='$k' OPENAI_BASE_URL='$apiBase' OPENAI_MODEL='$m' $quiet; "
            }
            "anthropic" -> {
                val antBase = b.removeSuffix("/v1")
                "unset CLAUDE_CODE_USE_OPENAI CLAUDE_CODE_USE_GEMINI CLAUDE_CODE_OAUTH_TOKEN ANTHROPIC_API_KEY; " +
                    "export ANTHROPIC_BASE_URL='$antBase' ANTHROPIC_AUTH_TOKEN='$k' ANTHROPIC_MODEL='$m' " +
                    "ANTHROPIC_SMALL_FAST_MODEL='$m' ANTHROPIC_DEFAULT_OPUS_MODEL='$m' ANTHROPIC_DEFAULT_SONNET_MODEL='$m' " +
                    "ANTHROPIC_DEFAULT_HAIKU_MODEL='$m' CLAUDE_CODE_SUBAGENT_MODEL='$m' $quiet; "
            }
            else -> {
                "unset CLAUDE_CODE_USE_OPENAI CLAUDE_CODE_USE_GEMINI ANTHROPIC_API_KEY ANTHROPIC_BASE_URL ANTHROPIC_AUTH_TOKEN ANTHROPIC_MODEL; " +
                    "export CLAUDE_CODE_OAUTH_TOKEN=\$(cat $tokenFile 2>/dev/null) $quiet; "
            }
        }
    }

    /** Plain-English live explanation for every OpenClaude, Bash, and Arin MCP tool call. */
    fun describeTool(name: String, input: JSONObject?): String {
        fun arg(k: String) = input?.optString(k).orEmpty().trim()
        val clean = name.removePrefix("mcp__arin__").removePrefix("mcp__")
        return when (name) {
            "Bash" -> {
                val explicit = arg("description")
                if (explicit.isNotBlank()) explicit.take(90)
                else explainBash(arg("command"))
            }
            "Read" -> "Reading " + arg("file_path").substringAfterLast('/').ifBlank { "file" }
            "Edit", "MultiEdit" -> "Editing " + arg("file_path").substringAfterLast('/').ifBlank { "file" }
            "Write" -> "Writing " + arg("file_path").substringAfterLast('/').ifBlank { "file" }
            "NotebookEdit" -> "Editing notebook " + arg("notebook_path").substringAfterLast('/')
            "Glob" -> "Finding files matching " + arg("pattern").take(60)
            "Grep" -> "Searching code for " + arg("pattern").take(60)
            "WebFetch" -> "Reading webpage " + arg("url").removePrefix("https://").removePrefix("http://").take(60)
            "WebSearch" -> "Searching the web for " + arg("query").take(60)
            "TodoWrite" -> "Updating the task checklist"
            "Agent" -> "Running subagent: " + arg("description").ifBlank { arg("prompt") }.take(75)
            "TaskCreate" -> "Adding task: " + arg("subject").take(75)
            "TaskUpdate" -> "Updating task #${arg("taskId")} (${arg("status").ifBlank { "in progress" }})"
            "TaskGet" -> "Checking task #${arg("taskId")}"
            "TaskList" -> "Checking the task list"
            "TaskOutput" -> "Reading background task output"
            "TaskStop" -> "Stopping background task"
            "Skill" -> "Running skill: " + arg("skill").take(60)
            "AskUserQuestion" -> "Asking you: " + arg("question").take(75)
            "EnterPlanMode" -> "Planning the approach"
            "ExitPlanMode" -> "Finishing the plan for your review"
            "EnterWorktree" -> "Creating isolated workspace " + arg("name").take(40)
            "ExitWorktree" -> "Closing isolated workspace"
            "SendMessage" -> "Messaging teammate " + arg("to").ifBlank { arg("recipient") }.take(40)
            "TeamCreate" -> "Starting agent team " + arg("team_name").take(40)
            "TeamDelete" -> "Cleaning up agent team"
            "Brief" -> "Summary note: " + arg("message").take(75)
            "ToolSearch" -> "Looking up tools for " + arg("query").take(60)
            "ListMcpResources" -> "Listing connected resources"
            "ReadMcpResource" -> "Reading resource " + arg("uri").take(60)
            "LSP" -> "Inspecting code symbols in " + arg("filePath").substringAfterLast('/').ifBlank { "project" }
            "VerifyPlanExecution" -> "Verifying all steps of the plan"
            else -> if (name.startsWith("mcp__")) {
                val t = name.substringAfterLast("__")
                when (t) {
                    "web_search" -> "Searching the web for " + arg("query").take(60)
                    "read_page" -> "Reading page " + arg("url").removePrefix("https://").take(60)
                    "find_images" -> "Finding pictures of " + arg("query").take(60)
                    "find_videos" -> "Finding videos of " + arg("query").take(60)
                    "deliver_file" -> "Preparing download card for " + arg("path").substringAfterLast('/')
                    "build_app" -> "Building Android app " + arg("name").take(50)
                    "install_build_tools" -> "Getting the Android build tools ready"
                    "make_movie" -> "Starting Movie Maker"
                    "remember" -> "Saving to memory"
                    "recall" -> "Checking memory"
                    else -> t.replace('_', ' ').replaceFirstChar { it.uppercase() }
                }
            } else clean
        }
    }

    private fun explainBash(rawCmd: String): String {
        val line = rawCmd.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (line.isBlank()) return "Running a terminal step"
        var dirHint = ""
        var cmd = line
        val cdMatch = Regex("""^cd\s+([^;&|]+?)\s*(?:&&|;)\s*(.+)$""").find(line)
        if (cdMatch != null) {
            dirHint = " in " + cdMatch.groupValues[1].trim().trimEnd('/').substringAfterLast('/')
            cmd = cdMatch.groupValues[2].trim()
        }
        val first = cmd.split(Regex("""\s+""")).firstOrNull().orEmpty().substringAfterLast('/')
        return when (first) {
            "cat", "head", "tail", "less", "nl" -> "Reading file contents$dirHint"
            "grep", "rg", "egrep", "fgrep" -> "Searching text and code$dirHint"
            "sed", "awk" -> "Editing or inspecting text$dirHint"
            "ls", "find", "tree", "stat", "wc" -> "Checking files and folders$dirHint"
            "diff", "cmp" -> "Comparing file changes$dirHint"
            "mkdir", "cp", "mv", "rm", "touch", "chmod" -> "Updating files and folders$dirHint"
            "python3", "python" -> "Running a Python script$dirHint"
            "node", "npm", "npx", "bun" -> "Running Node.js$dirHint"
            "git" -> "Checking or updating git$dirHint"
            "apktool", "apkeditor", "jadx", "baksmali", "smali", "dex2jar", "apkanalyzer", "aapt2", "bundletool" ->
                "Working on APK with $first$dirHint"
            "apksigner", "uber-apk-signer", "zipalign", "rebuild-sign.sh", "arin-verify-apk" ->
                "Signing and verifying APK$dirHint"
            "gradle", "gradlew", "./gradlew", "arin-build", "javac", "kotlinc" ->
                "Compiling the project$dirHint"
            "adb", "logcat" -> "Communicating with Android device ($first)"
            "zip", "unzip", "tar", "7zz", "zstd", "brotli" -> "Packing or extracting archive$dirHint"
            "curl", "wget", "arin-fetch" -> "Downloading from the internet"
            "apt-get", "apt", "pip", "pip3" -> "Installing packages"
            else -> "Running " + cmd.take(65)
        }
    }
}
