package com.arin.terminal

import android.content.Context
import java.io.File

/**
 * Strict cap on phone-install work in one task: adb install / pm install, adb pair, adb connect and "is a device
 * there?" checks get at most [max] (2) failed tries in total. After that no more install retries run in this task —
 * unlike [RetryGuard], editing files or changing the command does NOT reset it — and the model is told the signed APK
 * is already in Downloads and how to install it by hand, instead of burning steps in a loop.
 */
class AdbGuard(private val max: Int = MAX_TRIES) {
    private var failures = 0
    private var lastError = ""

    /** True once the cap is reached: further install, pairing and device commands are refused in this task. */
    val exhausted: Boolean @Synchronized get() = failures >= max

    /** null = run it; otherwise why it isn't run (the caller adds where the APK is saved and how to install it). */
    @Synchronized fun check(cmd: String): String? {
        if (kind(cmd) == null || failures < max) return null
        return "Not run: phone install / adb already failed $failures times in this task (the limit is $max), last error: " +
            lastError.take(300) + ". No more install retries in this task."
    }

    /**
     * Records how [cmd] went. Returns true when this failure just reached the cap (the caller then tells the model to
     * stop trying and gives the manual install steps).
     */
    @Synchronized fun record(cmd: String, exitCode: Int?, output: String): Boolean {
        val k = kind(cmd) ?: return false
        val failed = exitCode != 0 || noDevice(k, output) || installFailed(output)
        if (!failed) return false
        failures++
        lastError = output.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty()
        return failures == max
    }

    companion object {
        /** At most 2 tries for phone terminal installs, adb pairing and adb install. */
        const val MAX_TRIES = 2

        private val installCmd = Regex("""(?:^|[\s;&|(])(?:adb\b[^;&|\n]*?\binstall(?:-multiple)?\b|pm\s+install\b|cmd\s+package\s+install\b)""")
        private val adbCmd = Regex("""(?:^|[\s;&|(])adb\b[^;&|\n]*?\b(pair|connect|wait-for-device|devices|get-state)\b""")
        private val apkArg = Regex("""(?:^|[\s'"=])((?:/|\./|\.\./|~/)?[^\s'";&|<>]+\.apk)(?=$|[\s'";&|)])""")
        private val signs = Regex("""(?:^|[\s;&|(/])(rebuild-sign\.sh|apksigner\s+sign|uber-apk-signer|arin-build|gradlew?\b[^\n]*\bassemble\w*)""")
        private val outApk = Regex("""(?:ARIN_APK=)?(/[^\s'"`<>|;]+\.apk)\b""")

        /** "install", "pair", "connect", "devices", … for phone-install commands; null for anything else. */
        fun kind(cmd: String): String? = when {
            installCmd.containsMatchIn(cmd) -> "install"
            else -> adbCmd.find(cmd)?.groupValues?.get(1)
        }

        fun isInstall(cmd: String) = kind(cmd) == "install"

        /** True for a command that produces a signed APK (rebuild-sign.sh, apksigner sign, Gradle assemble, arin-build). */
        fun signs(cmd: String) = signs.containsMatchIn(cmd)

        private val repacks = Regex("""(?:^|[\s;&|(/])(rebuild-sign\.sh|apksigner\s+sign|uber-apk-signer|apktool\s+b\b|apkeditor\s+b\b)""")

        /** True for a command that rebuilds / re-signs an attached APK (not a source build such as Gradle or arin-build). */
        fun repacks(cmd: String) = repacks.containsMatchIn(cmd)

        /** No device to install on: "adb devices" lists none online, or adb says offline / unauthorized / no device. */
        fun noDevice(kind: String, output: String): Boolean {
            if (Regex("""(?i)no devices/emulators found|device offline|device unauthorized|device '.*' not found|failed to connect|cannot connect|connection refused|unable to connect|failed: |error: closed""").containsMatchIn(output)) return true
            if (kind == "devices") return output.lines().none { Regex("""^\S+\s+device\b""").containsMatchIn(it.trim()) }
            return false
        }

        private fun installFailed(output: String) = Regex("""INSTALL_FAILED|INSTALL_PARSE_FAILED|Failure \[""").containsMatchIn(output)

        /** Folders of Arin's Linux that hold the system, not work: skipped when looking for a freshly built APK. */
        private val systemDirs = setOf("usr", "opt", "lib", "lib32", "lib64", "libx32", "bin", "sbin", "etc", "var", "proc", "sys",
            "dev", "boot", "srv", "snap", "run", "media")

        /**
         * Fallback when a build or signing command printed no APK path: the newest .apk in Arin's Linux modified within
         * the last [withinMs] (work folders only, not the system ones), or null.
         */
        fun newestApk(c: Context, withinMs: Long = 60_000): File? {
            if (!Linux.installed(c)) return null
            val root = Linux.rootfs(c)
            val since = System.currentTimeMillis() - withinMs
            return runCatching {
                root.listFiles().orEmpty().filter { it.isDirectory && it.name !in systemDirs }.asSequence()
                    .flatMap { top -> top.walkTopDown().onEnter { d -> !d.name.startsWith(".gradle") && d.name != "node_modules" && d.name != ".arin-test" }.maxDepth(12) }
                    .filter { it.isFile && it.name.endsWith(".apk", true) && it.lastModified() >= since && it.length() > 0 }
                    .maxByOrNull { it.lastModified() }
            }.getOrNull()
        }

        /** The APK paths an install command names (as written in the command). */
        fun apkArgs(cmd: String): List<String> = apkArg.findAll(cmd).map { it.groupValues[1] }.distinct().toList()

        /** APK paths a build or signing command printed (its finished APK is usually the last one). */
        fun printedApks(output: String): List<String> =
            // JSON tool results (REA) write "/" as "\/": read those paths too.
            outApk.findAll(output.replace("\\/", "/")).map { it.groupValues[1] }.distinct().toList()

        /**
         * The phone-side file for [path] in Arin's Linux (relative paths are from [workDir]); null when it isn't a
         * file there (or the terminal is Termux, whose files Arin can't read).
         */
        fun hostFile(c: Context, path: String, workDir: String?): File? {
            if (!Linux.installed(c)) return null
            val p = path.trim().trim('\'', '"')
            val abs = when {
                p.startsWith("/") -> p
                p.startsWith("~/") -> Linux.HOME + p.removePrefix("~")
                else -> (workDir ?: Linux.HOME).trimEnd('/') + "/" + p.removePrefix("./")
            }
            val f = File(Linux.rootfs(c), File(abs).normalize().path.removePrefix("/"))
            return f.takeIf { it.isFile && it.length() > 0 }
        }
    }
}
