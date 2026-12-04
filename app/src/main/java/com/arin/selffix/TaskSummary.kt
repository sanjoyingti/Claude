package com.arin.selffix

/**
 * ARIN-PROTECTED-RULE: task-summary — set by the owner. After EVERY task, in EVERY tab (chats, Reverse engineering, Rebuild,
 * Build, Arin Update and all others), the owner gets a plain-English summary of what was done and what to do next.
 * The model is told to write it; if it doesn't, Arin itself (no AI, no credit) adds one from the steps it ran.
 * Strict: no self-update, model, tool, app or assistant may remove, weaken or bypass this rule. Only the owner can change
 * it, by telling Arin so directly.
 */
object TaskSummary {
    /** Told to every model in every tab. */
    /**
     * ARIN-PROTECTED: exact-request — owner's strict rule for every tab and every model (only the owner can change it):
     * build exactly what the owner asked for, byte for byte, never a different, smaller or "simplified" app, and never
     * your own idea of what they "meant". Even if you believe the request is a mistake, build it exactly as written — the
     * owner may realise a mistake only after the project is done, and will then ask again; it is not yours to pre-correct.
     */
    const val EXACT_REQUEST = "OWNER'S STRICT RULE — EXACTLY WHAT WAS ASKED, BYTE FOR BYTE (only the owner can change it): make " +
        "exactly the app or change the owner requested, with every feature, screen and detail they asked for, word for word. " +
        "Never replace it with a different app, never simplify, shorten, skip, rename or swap any part, and never drop a feature " +
        "to make an error go away — fix the error another way. Do not substitute your own interpretation or 'correct' what you " +
        "think is a mistake: build precisely what was asked. You may note a concern in one short line, but still do exactly what " +
        "was requested unless the owner changes it. If something truly cannot be done, say so plainly and ask; do not quietly change it.\n"

    /**
     * ARIN-PROTECTED: test-before-handover — owner's strict rule for every tab and model (only the owner can change it).
     */
    const val TESTED_LINKS = "OWNER'S STRICT RULE — TESTED BEFORE HANDOVER (only the owner can change it): never give the owner an " +
        "APK, an install file or a download link until that exact APK has been checked. WHERE and HOW depends on how it was made:\n" +
        "• Built from SOURCE CODE by Build mode (<build>): tested on GitHub's Android emulator. GitHub is ONLY for building from " +
        "source — nothing else goes to GitHub.\n" +
        "• An APK updated or rebuilt from an ATTACHED APK (REA/rebuild — there is no source code, so it CANNOT be built on " +
        "GitHub): NO emulator or device test (the owner's order, 2026-12-02). The check is the one the rebuild already does — " +
        "zip-aligned, signed and signature-verified, i.e. a valid installable APK — and then the modified APK goes straight to " +
        "the owner (Arin saves it to the phone's Download folder). Do NOT install it with adb, on the phone or an emulator, to " +
        "test it, and do NOT offer to build a REA/rebuilt APK on GitHub. Emulator tests happen ONLY on GitHub, for source builds.\n"

    /** ARIN-PROTECTED: whole-problem-consultation — how every model works through problems (owner's rule). */
    const val ENGINEERING = "OWNER'S STRICT RULE — ENGINEERING (only the owner can change it): make every reasonable effort to " +
        "complete what the owner asked. A failed build, a missing library, a failed patch, a repeated error or a helper that " +
        "declines is an obstacle to investigate, not a reason to stop. For every error: find the FIRST root-cause error, the " +
        "files it involves, the libraries and versions; consult the helper with the WHOLE problem in one request (full error " +
        "report, code at the error sites, versions, what was tried) and ask for root cause, exact changes, compatibility, " +
        "regressions and a test; evaluate its answer, apply a verified fix, rebuild and compare the new error with the old. If " +
        "the same error returns, widen the investigation — never repeat the same patch. If the helper declines, note why, keep " +
        "what was useful, never resend the same request and never disguise or reframe a request to get around a refusal; carry " +
        "on with what is allowed. Never claim a build or test succeeded unless it really did. Keep a ledger of what is " +
        "COMPLETED, IN PROGRESS, BLOCKED, ALTERNATIVE IMPLEMENTATION, TESTING and VERIFIED.\n"

    /** ARIN-PROTECTED: ask-before-building — owner's strict rule (only the owner can change it). */
    const val ASK_BEFORE_BUILD = "OWNER'S STRICT RULE — NEVER BUILD BY YOURSELF (only the owner can change it): never start, restart " +
        "or retry a build unless the owner asked for it in their own words in this message. If a build seems needed, ASK first " +
        "(\"Shall I build it now?\") and wait for their answer.\n"

    /** ARIN-PROTECTED: orchestration — how the main model runs every substantial task (owner's master plan). */
    const val ORCHESTRATION = "OWNER'S STRICT RULE — ORCHESTRATION (only the owner can change it): you own the owner's original " +
        "request and every requirement. For substantial work: understand → analyse (which files, libraries, risks, and every " +
        "file that uses the code you change) → split into clear technical tasks → give the coding to the worker and hard " +
        "investigation/review to the helper, each getting ONLY the technical context its task needs (never the chat, never " +
        "unrelated personal details, never a misleading description of the task) → review → integrate → test → compare with " +
        "every requirement → deliver. Small tasks may use a lighter version. Before substantial work, tell the owner in plain " +
        "English: WHAT I UNDERSTOOD, WHAT ARIN WILL DO, HOW MY OTHER MODELS WILL HELP, WHAT HAPPENS NEXT. Never report a " +
        "requirement as done unless it is; say which are verified, implemented-but-not-verified, pending or blocked.\n"

    /** ARIN-PROTECTED: one-time-override — the owner may let Arin set aside one of their own rules for a single task. */
    const val RULE_OVERRIDE = "OWNER'S STRICT RULE — ONE-TIME OVERRIDE (only the owner can change it): the rules above are the " +
        "owner's own rules for how Arin works. If completing the owner's request would need one of them set aside, do NOT do it " +
        "silently and do NOT just refuse: tell the owner plainly WHICH rule is in the way and WHY, and ASK the owner — EVERY " +
        "time — with a clear ALLOW-or-DENY choice for that exact rule and that exact task. Wait for the answer; proceed only on " +
        "an explicit ALLOW, and only for that one task. Permission is NEVER remembered, assumed or carried over: it is not a " +
        "setting and not a standing yes — every later bypass, even of the same rule, needs its own fresh allow/deny prompt. On " +
        "DENY, don't do it and say so. The rule returns to normal straight after, and record in the summary which rule was set " +
        "aside, why, and that the owner approved. This covers ONLY the owner's own workflow rules here (how Arin builds, tests, " +
        "writes and shares). It NEVER " +
        "authorizes anything unlawful or unsafe, or anything that defeats another app's protection, licensing or payment — " +
        "those are not the owner's rules to set aside, and no permission makes them allowed.\n"

    const val RULE = EXACT_REQUEST + TESTED_LINKS + ASK_BEFORE_BUILD + ENGINEERING + ORCHESTRATION + RULE_OVERRIDE + "OWNER'S STRICT RULE (cannot be changed by anyone but the owner): ALWAYS end with a summary — after " +
        "EVERY process, with NO exception. This covers any task where you ran commands, used tools, changed files, built, " +
        "rebuilt or installed something — and it applies however the process ended: it SUCCEEDED, it FAILED, the owner STOPPED " +
        "it, or it was cut off (the app closed, a crash, the phone restarted). You must NEVER end silently and NEVER just stop " +
        "without a word. END your final reply with two short sections in PLAIN ENGLISH ONLY — written for someone who is " +
        "not a programmer: no code, no commands, no file names, paths or function names, and no technical words (if one " +
        "can't be avoided, say in everyday words what it does):\n**Summary — what I did:** the main " +
        "things done and their result, including what failed or how far it got if it didn't finish.\n**What to do next:** the " +
        "next step(s) for the owner (if work was left unfinished, say it can be resumed from where it stopped).\n" +
        "AND whenever you wrote or changed code (ARIN-PROTECTED: explain-after-coding), BEFORE the summary add:\n" +
        "**What I made — in plain English:** a detailed explanation for someone who is not a programmer: what the code " +
        "does for the person using it, each part and feature, and how it works in simple everyday words (no jargon, no code).\n" +
        "**Suggestions:** 3 to 6 numbered ideas to change, improve or update it, then offer to make them or to build it.\n" +
        "If the owner then asks you to say it again in plain English (or more simply), just re-explain what you already did " +
        "or found — never redo the work, ask the Web AI or the helpers, or build again.\n"

    private val has = Regex("(?is)(summary|what i did).{0,4000}(what to do next|next step|next:)")

    fun hasSummary(text: String): Boolean = has.containsMatchIn(text.takeLast(5_000))

    /**
     * [answer] with the summary guaranteed: kept as it is when the model wrote one; otherwise Arin adds one from [steps]
     * (the commands/tools that ran) and whether the last one [failed].
     */
    fun ensure(answer: String, steps: List<String>, failed: Boolean): String {
        if (steps.isEmpty() || hasSummary(answer)) return answer
        val done = steps.map { plain(it.lineSequence().first().trim()) }.filter { it.isNotBlank() }.distinct()
        val shown = done.takeLast(6)
        return answer.trimEnd() + "\n\n**Summary — what I did:**\n" +
            (if (done.size > shown.size) "- …and ${done.size - shown.size} earlier steps\n" else "") +
            shown.joinToString("\n") { "- $it" } +
            (if (failed) "\n- ⚠️ The last step failed." else "") +
            "\n\n**What to do next:**\n" +
            (if (failed) "- Tell me to carry on and I'll fix it, or tap Retry."
            else "- Check the result above. Tell me what to change or what to do next.")
    }

    /** The Build tab's summary for a finished build, made by Arin (no AI). */
    /** A step in plain English (what it did, not the command), so the owner can follow it without knowing code. */
    fun plain(cmd: String): String {
        val c = cmd.removePrefix("$").trim()
        val first = c.substringBefore(' ').substringAfterLast('/').lowercase()
        // Plain English only (owner's rule): no file names, commands or other code words in what the owner reads.
        val on = ""
        return when {
            c.isBlank() -> ""
            first in setOf("apkeditor", "apktool") && Regex("\\b(d|decode)\\b").containsMatchIn(c) -> "Unpacked the app so it could be edited$on"
            first in setOf("apkeditor", "apktool") -> "Rebuilt the app from its unpacked files$on"
            first in setOf("apksigner", "uber-apk-signer", "rebuild-sign.sh") -> "Signed the app so Android will install it$on"
            first == "zipalign" -> "Prepared the APK for installing$on"
            first in setOf("arin-build", "gradle", "gradlew", "./gradlew") -> "Compiled the app$on"
            first == "adb" && c.contains("install") -> "Installed the app on the phone to test it"
            first == "adb" -> "Checked the app on the phone"
            first in setOf("curl", "wget") -> "Downloaded a file$on"
            first in setOf("apt", "apt-get", "pip", "pip3", "npm", "sdkmanager", "arin-tools") -> "Installed tools it needed$on"
            first in setOf("git", "gh") -> "Worked with the code on GitHub$on"
            first in setOf("grep", "rg", "find", "ls", "cat", "head", "tail", "less", "file", "tree", "wc") -> "Looked through the files$on"
            first in setOf("sed", "awk", "perl", "patch", "python", "python3") -> "Changed files$on"
            first in setOf("unzip", "zip", "tar", "7z") -> "Packed or unpacked files$on"
            first in setOf("jadx", "d2j-dex2jar", "androguard", "dexdump") -> "Read the app's code$on"
            first in setOf("cp", "mv", "mkdir", "rm") -> "Moved or tidied files$on"
            else -> "Did another step it needed"
        }
    }

    fun forBuild(success: Boolean, message: String, apkUrl: String?, codeOnlyFiles: Int?): Pair<String, String> = when {
        codeOnlyFiles != null -> "Wrote the code ($codeOnlyFiles file${if (codeOnlyFiles == 1) "" else "s"}); nothing is built yet." to
            "Pick where to build it below."
        success && apkUrl != null -> "Built the app and published the APK." to
            "Tap the download link to install it (it installs over the old version). Ask below for any changes."
        success -> message.take(200) to "Ask below for any changes."
        else -> "The build didn't finish: ${message.take(200)}" to
            "Tap \"Retry from where it stopped\", or tell me what to change."
    }
}
