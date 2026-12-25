package com.arin.player.engine

/** Writes voices without words the way they sound: "Ahhhhh!", "Hahaha!", as long as they last. */
object Voices {
    private fun long(start: String, letter: Char, ms: Long, end: String = "") =
        start + letter.toString().repeat((ms / 250).toInt().coerceIn(1, 9)) + end

    private fun again(part: String, ms: Long, eachMs: Int, most: Int, between: String = "", least: Int = 2) =
        List((ms / eachMs).toInt().coerceIn(least, most)) { part }.joinToString(between)

    private fun big(s: String) = s.replaceFirstChar { it.uppercase() }

    /** The text for a kind of voice from sounds.txt, or null for an unknown one. */
    fun text(kind: String, ms: Long): String? = when (kind) {
        "scream", "shout" -> long("Ah", 'h', ms, "!")
        "cheer" -> long("Wo", 'o', ms, "!")
        "laugh" -> big(again("ha", ms, 350, 6)) + "!"
        "giggle" -> big(again("he", ms, 350, 6))
        "cry" -> long("Wa", 'a', ms, "h...")
        "whimper" -> big(again("mmh...", ms, 900, 3, " ", 1))
        "moan" -> long("Ah", 'h', ms, "...")
        "sigh" -> long("Ha", 'a', ms, "h...")
        "groan" -> long("Ugh", 'h', ms, "...")
        "grunt" -> "Ugh!"
        "gasp" -> "Hah!"
        "pant" -> big(again("hah...", ms, 700, 4, " "))
        "cough" -> big(again("koff", ms, 600, 3, ", ", 1)) + "!"
        "sneeze" -> "Achoo!"
        "sniff" -> big(again("sniff...", ms, 900, 3, " ", 1))
        "snore" -> long("Zz", 'z', ms, "...")
        "snort" -> "Hmph!"
        "ahem" -> "Ahem!"
        "hum" -> big(again("hmm", ms, 500, 4, "-"))
        "hiccup" -> "Hic!"
        "burp" -> "Urp!"
        else -> null
    }

    private val GAP = Regex("[\\s、,.。…!！?？~〜「」\"'’“”・-]+")
    private val STRETCH = Regex("[ーっッｰ]+")

    /** A recognised line that is only a sound, like "ああ…" or "Oh": written as it sounds. Null when it has real words. */
    fun spoken(text: String, ms: Long): String? {
        val parts = text.split(GAP).filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > 12) return null
        val kinds = parts.map { kindOf(it) ?: return null }
        if (kinds.distinct().size > 1) {
            return kinds.take(6).joinToString(", ") { (a, _) -> a }.let(::big) + mark(text)
        }
        val (one, letter) = kinds[0]
        if (one == "ha" || one == "he") return big(again(one, ms, 350, 6)) + mark(text)
        if (parts.size > 1) return big(List(minOf(parts.size, 6)) { one }.joinToString(", ")) + mark(text)
        return big(long(one, letter, ms)) + mark(text)
    }

    private fun mark(text: String) = when {
        text.any { it == '!' || it == '！' } -> "!"
        text.any { it == '?' || it == '？' } -> "?"
        else -> "..."
    }

    /** The sound and the letter that gets longer with it. */
    private fun kindOf(part: String): Pair<String, Char>? {
        val raw = part.map { if (it in 'ァ'..'ヶ') it - 0x60 else it }.joinToString("").lowercase()
        val s = raw.replace(STRETCH, "")
        val stretched = s.length < raw.length
        return when {
            // Japanese; うん, ええ, いい and は are words
            Regex("[あぁ]+ん?").matches(s) -> "ah" to 'h'
            Regex("[おぉ]+").matches(s) -> "oh" to 'h'
            Regex("[うぅ]+").matches(s) -> "uh" to 'h'
            Regex("[えぇ]|[えぇ]{3,}").matches(s) || (stretched && Regex("[えぇ]+").matches(s)) -> "eh" to 'h'
            Regex("[いぃ]{3,}").matches(s) || (stretched && Regex("[いぃ]+").matches(s)) -> "ee" to 'e'
            Regex("ん+").matches(s) -> "mm" to 'm'
            stretched && s == "うん" -> "hm" to 'm'
            Regex("あ?は{2,}").matches(s) -> "ha" to 'a'
            Regex("は[あぁ]+").matches(s) || (stretched && s == "は") -> "hah" to 'h'
            Regex("ふ{2,}|へ{2,}").matches(s) -> "he" to 'e'
            Regex("き[ゃや][あぁ]*").matches(s) && (s.length > 2 || stretched) -> "kya" to 'a'
            Regex("ぎゃ[あぁ]*").matches(s) -> "gya" to 'a'
            Regex("う?わ[あぁ]+").matches(s) || (stretched && Regex("う?わ").matches(s)) -> "wa" to 'a'
            // other languages
            Regex("a+h*|[啊呀]+|[아악앗]+|आ+ह?|आह").matches(s) && s != "a" -> "ah" to 'h'
            Regex("o+h+|哦+|오+|ओह?").matches(s) -> "oh" to 'h'
            Regex("u+h+|으+|उह").matches(s) -> "uh" to 'h'
            Regex("m{2,}|h+m{2,}").matches(s) -> "mm" to 'm'
            Regex("(ha){2,}h?|哈{2,}|하{2,}").matches(s) -> "ha" to 'a'
            Regex("(he){2,}h?|嘿{2,}|呵{2,}|헤{2,}").matches(s) -> "he" to 'e'
            else -> null
        }
    }
}
