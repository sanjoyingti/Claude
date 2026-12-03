package com.arin.webai

import android.content.Context
import java.io.File

/**
 * A Web AI site's answer to a code / APK-patch request, kept whole: the complete answer and every code block in it
 * (smali, XML resources, AndroidManifest edits, Kotlin/Java, patches, shell) are saved as files in Arin's Linux, and
 * each block is checked before the model applies it — so nothing the site wrote is cut off or lost.
 */
object WebPatch {
    /** One code block from the answer: its language, the file it's meant for (when the site named one), and the check. */
    data class Block(val index: Int, val lang: String, val target: String?, val code: String, val problem: String?, var savedAt: String = "")

    data class Saved(val answerPath: String, val blocks: List<Block>)

    private val fence = Regex("""(?m)^[ \t]*```([^\n`]*)\n([\s\S]*?)^[ \t]*```[ \t]*$""")
    private val pathHint = Regex("""(?:^|[\s`*"'(:])((?:/|[\w.-]+/)[\w./$@+-]*\.(?:smali|xml|kt|java|json|gradle|kts|properties|txt|sh|py|patch|diff))\b""")

    /** Every fenced code block in [answer], with the file each is for (named in the line before it or its first line). */
    fun blocks(answer: String): List<Block> = fence.findAll(answer).mapIndexed { i, m ->
        val lang = m.groupValues[1].trim().lowercase().substringBefore(' ')
        val code = m.groupValues[2].trimEnd('\n')
        val before = answer.substring(0, m.range.first).takeLast(240).lines().filter { it.isNotBlank() }.takeLast(2).joinToString(" ")
        val target = pathHint.findAll(before).lastOrNull()?.groupValues?.get(1)
            ?: pathHint.find(code.lineSequence().firstOrNull().orEmpty())?.groupValues?.get(1)
        Block(i + 1, lang, target, code, check(lang, target, code))
    }.toList()

    /** null when the block looks complete and well-formed for its kind; otherwise what's wrong. */
    fun check(lang: String, target: String?, code: String): String? {
        if (code.isBlank()) return "empty block"
        val kind = when {
            lang == "smali" || target?.endsWith(".smali") == true || code.trimStart().startsWith(".class") -> "smali"
            lang == "xml" || target?.endsWith(".xml") == true || code.trimStart().startsWith("<?xml") -> "xml"
            lang in setOf("diff", "patch") || code.lineSequence().any { it.startsWith("@@ ") } -> "diff"
            lang in setOf("kotlin", "kt", "java") || target?.endsWith(".kt") == true || target?.endsWith(".java") == true -> "code"
            else -> "other"
        }
        return when (kind) {
            "smali" -> {
                val open = Regex("""(?m)^\s*\.method\b""").findAll(code).count()
                val close = Regex("""(?m)^\s*\.end method\b""").findAll(code).count()
                when {
                    open != close -> "smali: $open .method but $close .end method (the block may be cut off)"
                    code.trimStart().startsWith(".class") && !Regex("""(?m)^\s*\.super\b""").containsMatchIn(code) -> "smali: .class without .super"
                    else -> null
                }
            }
            "xml" -> runCatching {
                // A fragment (several elements) is checked inside a wrapper; a whole file as it is.
                val text = code.trim()
                val doc = if (text.startsWith("<?xml")) text else "<arin-check xmlns:android=\"http://schemas.android.com/apk/res/android\" " +
                    "xmlns:tools=\"http://schemas.android.com/tools\" xmlns:app=\"http://schemas.android.com/apk/res-auto\">$text</arin-check>"
                val f = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
                f.newDocumentBuilder().apply { setErrorHandler(null) }.parse(org.xml.sax.InputSource(java.io.StringReader(doc)))
                null
            }.getOrElse { "xml: not well-formed (${it.message?.take(120)})" }
            "diff" -> if (code.lineSequence().none { it.startsWith("@@") }) "diff: no @@ hunk" else null
            "code" -> {
                val opens = code.count { it == '{' }; val closes = code.count { it == '}' }
                if (opens != closes) "braces don't match ($opens { vs $closes }) — the block may be cut off" else null
            }
            else -> null
        }
    }

    /**
     * Saves the whole [answer] and each code block under /root/files/web-answers/<time>/ in Arin's Linux (when Linux is
     * installed), so the model can apply blocks file by file. Returns where they went.
     */
    fun save(c: Context, site: String, answer: String): Saved? = runCatching {
        if (!com.arin.terminal.Linux.installed(c)) return null
        val dirName = "web-answers/" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) +
            "-" + site.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').take(20).ifEmpty { "site" }
        val linuxDir = "/root/files/$dirName"
        val dir = File(com.arin.terminal.Linux.rootfs(c), linuxDir.removePrefix("/")).apply { mkdirs() }
        File(dir, "answer.md").writeText(answer)
        val list = blocks(answer)
        list.forEach { b ->
            val ext = when {
                b.target != null -> b.target.substringAfterLast('.', "txt")
                b.lang.isNotBlank() -> mapOf("kotlin" to "kt", "bash" to "sh", "shell" to "sh", "python" to "py").getOrElse(b.lang) { b.lang.filter { it.isLetterOrDigit() }.take(8).ifEmpty { "txt" } }
                else -> "txt"
            }
            val base = b.target?.substringAfterLast('/')?.substringBeforeLast('.') ?: "block"
            val name = "%02d-%s.%s".format(b.index, base.replace(Regex("[^A-Za-z0-9._$-]+"), "_").take(60), ext)
            File(dir, name).writeText(b.code + "\n")
            b.savedAt = "$linuxDir/$name"
        }
        Saved("$linuxDir/answer.md", list)
    }.getOrNull()

    /** What the model is told about the saved answer and its blocks. */
    fun describe(s: Saved): String = buildString {
        append("The complete answer is saved at ${s.answerPath}")
        if (s.blocks.isEmpty()) { append(" (it has no code blocks)."); return@buildString }
        append(". Its ${s.blocks.size} code block(s), each saved whole as a file you can copy into place:\n")
        s.blocks.forEach { b ->
            append("- ${b.savedAt}")
            b.target?.let { append(" → meant for $it") }
            append(if (b.problem == null) " — checked OK" else " — ⚠️ ${b.problem}")
            append('\n')
        }
        if (s.blocks.any { it.problem != null }) append("Fix or ask the site again for any block marked ⚠️ before applying it.\n")
    }
}
