package com.arin.claudecode

import android.content.Context
import com.arin.terminal.Linux
import com.arin.terminal.Shell
import org.json.JSONObject
import java.io.File

/**
 * Manages ChatGPT / Codex OAuth credentials (~/.codex/auth.json) inside Arin's Linux
 * so OpenClaude's codexShim can authenticate against https://chatgpt.com/backend-api/codex
 * on a ChatGPT Plus/Pro subscription without API billing, synced safely into isolated tab homes.
 */
object CodexAuth {
    private const val MASTER_AUTH = "/root/.codex/auth.json"

    fun authFile(context: Context): File = File(Linux.rootfs(context), MASTER_AUTH.removePrefix("/"))

    fun connectedSync(context: Context): Boolean =
        authFile(context).let { it.exists() && it.length() > 20L }

    /**
     * Save either a full Codex auth.json object or a raw Bearer/access token.
     * Returns null on success, or an error message.
     */
    fun saveCredentials(context: Context, raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "Paste your Codex auth.json or OAuth token first."
        val jsonText = if (trimmed.startsWith("{")) {
            runCatching { JSONObject(trimmed).toString(2) }.getOrNull()
                ?: return "That doesn't look like valid JSON."
        } else {
            JSONObject()
                .put("OPENAI_API_KEY", trimmed)
                .put("tokens", JSONObject().put("access_token", trimmed))
                .toString(2)
        }
        return runCatching {
            val f = authFile(context)
            f.parentFile?.mkdirs()
            f.writeText(jsonText)
            f.setReadable(false, false)
            f.setReadable(true, true)
            null
        }.getOrElse { "Couldn't save Codex credentials: ${it.message}" }
    }

    /** Copy master ~/.codex/auth.json into an isolated tab's $HOME/.codex/auth.json if present. */
    fun syncIntoHome(context: Context, tabHomeLinuxPath: String) {
        val src = authFile(context)
        if (!src.exists() || src.length() < 20L) return
        runCatching {
            val dst = File(Linux.rootfs(context), tabHomeLinuxPath.removePrefix("/") + "/.codex/auth.json")
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
            dst.setReadable(false, false)
            dst.setReadable(true, true)
        }
    }

    fun logout(context: Context) {
        runCatching { authFile(context).delete() }
    }

    /** Launch Codex CLI device/browser login inside Arin's Linux and return any printed URL/instructions. */
    suspend fun startCliLogin(context: Context): String {
        if (!Linux.installed(context)) return "Install Arin's Linux first (Settings → Linux)."
        val r = Shell.run(
            context,
            "mkdir -p /root/.codex; " +
                "if command -v codex >/dev/null 2>&1; then timeout 25 codex login --device-auth 2>&1 || true; " +
                "else timeout 45 npx -y @openai/codex login --device-auth 2>&1 || true; fi",
            60_000,
        )
        return (r.stdout + "\n" + r.stderr).trim().takeLast(800).ifBlank {
            "Paste your ~/.codex/auth.json or Codex access token below."
        }
    }
}
