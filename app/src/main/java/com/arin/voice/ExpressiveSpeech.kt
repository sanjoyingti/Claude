package com.arin.voice

import java.util.Locale

/**
 * Emotional & conversational tone inferred from an assistant reply (or explicit inline cues).
 * Drives both neural TTS style instructions and Android TextToSpeech pitch/rate/pause prosody.
 */
enum class VoiceMood(
    val label: String,
    val pitch: Float,
    val rate: Float,
    val styleHint: String,
) {
    Neutral(
        label = "Natural",
        pitch = 1.00f,
        rate = 1.00f,
        styleHint = "Warm, natural, expressive female conversational pacing like a real human on a voice call.",
    ),
    Warm(
        label = "Warm",
        pitch = 1.03f,
        rate = 0.98f,
        styleHint = "Warm, friendly, smiling female voice with gentle, welcoming intonation.",
    ),
    Thoughtful(
        label = "Thoughtful",
        pitch = 0.97f,
        rate = 0.91f,
        styleHint = "Thoughtful, unhurried, reflective female tone as if genuinely thinking through the answer aloud.",
    ),
    Excited(
        label = "Upbeat",
        pitch = 1.09f,
        rate = 1.06f,
        styleHint = "Lively, enthusiastic, upbeat female voice with bright energy and natural emphasis.",
    ),
    Amused(
        label = "Playful",
        pitch = 1.06f,
        rate = 1.03f,
        styleHint = "Lighthearted, amused, gently laughing or chuckling female tone like sharing a joke with a close friend.",
    ),
    Curious(
        label = "Curious",
        pitch = 1.05f,
        rate = 1.00f,
        styleHint = "Engaged, curious female tone with natural rising inflection.",
    ),
    Empathetic(
        label = "Empathetic",
        pitch = 0.95f,
        rate = 0.92f,
        styleHint = "Soft, calm, empathetic, reassuring female voice with gentle pauses.",
    ),
    Serious(
        label = "Focused",
        pitch = 0.96f,
        rate = 0.96f,
        styleHint = "Clear, steady, focused female tone—calm and direct without sounding robotic.",
    ),
    Melodic(
        label = "Melodic",
        pitch = 1.08f,
        rate = 0.94f,
        styleHint = "Playful, musical, rhythmic female cadence with light sing-song inflection.",
    ),
    Whisper(
        label = "Soft",
        pitch = 0.93f,
        rate = 0.89f,
        styleHint = "Quiet, close, gentle whispered female tone with intimate softness.",
    ),
    // Owner's request (2026-12-08): talk about dating and romance gets a sweeter, playful tone.
    Affectionate(
        label = "Sweet",
        pitch = 1.02f,
        rate = 0.94f,
        styleHint = "Sweet, warm, playful and lightly flirty female tone with a smile in the voice, like chatting about romance with someone you like.",
    ),
}

/** One prosodic phrase inside an utterance, with its own pause timing, pitch, and speed. */
data class ProsodySegment(
    val text: String,
    val mood: VoiceMood,
    val pauseBeforeMs: Long = 0L,
    val pauseAfterMs: Long = 0L,
    val pitchScale: Float = mood.pitch,
    val rateScale: Float = mood.rate,
)

/** Fully processed utterance ready for neural TTS, SSML synthesis, or expressive device TTS. */
data class ExpressiveUtterance(
    val spokenText: String,
    val displayText: String,
    val mood: VoiceMood,
    val segments: List<ProsodySegment>,
    val styleInstruction: String,
    val speedMultiplier: Float,
)

/**
 * Turns raw LLM text (from any Custom API, OpenAI, Claude, or local model) into expressive,
 * human-sounding female speech instructions, SSML, adaptive prosody segments, and context-aware
 * thinking fillers.
 */
object ExpressiveSpeech {

    private val moodTagRegex = Regex(
        """\[(warm|thoughtful|thinking|excited|amused|laugh|laughs|chuckle|giggle|curious|empathetic|soft|calm|serious|focused|sigh|gasp|hum|sing|whisper|hmm|flirty|sweet)\]""",
        RegexOption.IGNORE_CASE,
    )
    private val anyCueTagRegex = Regex(
        """\[(?:warm|thoughtful|thinking|excited|amused|laugh|laughs|chuckle|giggle|curious|empathetic|soft|calm|serious|focused|sigh|gasp|hum|sing|whisper|hmm|flirty|sweet|short\s+pause|pause|long\s+pause|beat|breath)\]""",
        RegexOption.IGNORE_CASE,
    )

    private val thoughtfulCue = Regex("""(?i)\b(hmm+|let me think|wait a moment|give me a second|hang on|actually|well,|interesting question|let's see|good question)\b""")
    private val amusedCue = Regex("""(?i)\b(haha+|hehe+|lol|that's hilarious|funny|classic|kidding|giggle)\b""")
    private val empatheticCue = Regex("""(?i)\b(sorry to hear|i'm sorry|that sounds tough|i understand|take your time|don't worry|totally makes sense|rough day|here for you)\b""")
    private val excitedCue = Regex("""(?i)\b(awesome|amazing|fantastic|love that|brilliant|nailed it|woohoo|great news|nice!|yay)\b""")

    // Adaptive prosody: cues in the *user's* spoken message to dynamically tune assistant tone/pacing.
    private val userStressedCue = Regex("""(?i)\b(stressed|tired|exhausted|sad|upset|frustrated|worried|anxious|bad day|overwhelmed|hurts|failed again)\b""")
    private val userPlayfulCue = Regex("""(?i)\b(joke|funny|laugh|haha|sing|roast|riddle|playful|fun fact)\b""")
    private val userRomanticCue = Regex("""(?i)\b(date|dating|crush|girlfriend|boyfriend|romance|romantic|flirt|flirting|love life|in love|kiss|valentine|relationship|partner)\b""")
    private val userUrgentCue = Regex("""(?i)\b(quick|quickly|hurry|fast|urgent|asap|short answer|briefly|in one sentence)\b""")

    private val complexQuery = Regex(
        """(?i)\b(why|how|explain|compare|difference|design|architect|plan|debug|fix|code|program|script|algorithm|math|calculate|solve|analyze|analyse|strategy|pros and cons|step by step|opinion|think about)\b""",
    )
    private val lookupQuery = Regex(
        """(?i)\b(search|look up|lookup|find|latest|today|news|weather|price|cost|score|current|who is|when is|where is|check)\b""",
    )

    private val complexFillers = listOf(
        "Wait a moment, let me think about that.",
        "Hmm, good question… give me just a second.",
        "Let me think through that for a moment.",
        "Ooh, let me think about the best way to explain this.",
        "Give me a second to think that through.",
    )

    private val lookupFillers = listOf(
        "Hang on a second, let me check that for you.",
        "Let me look that up real quick.",
        "Give me just a moment while I check.",
    )

    private val generalFillers = listOf(
        "Hmm, let me see.",
        "One second, let me think.",
        "Okay, let me see…",
        "Give me a quick second.",
        "Hmm, right… let me think.",
    )

    /** Every filler phrase, used to warm up the neural audio cache at session start. */
    fun allFillers(): List<String> = complexFillers + lookupFillers + generalFillers

    /** Choose a context-aware natural thinking filler based on what the user just asked. */
    fun pickFiller(userQuery: String, lastFiller: String? = null): String {
        val pool = when {
            lookupQuery.containsMatchIn(userQuery) -> lookupFillers
            complexQuery.containsMatchIn(userQuery) || userQuery.length >= 65 -> complexFillers
            else -> generalFillers
        }
        val candidates = pool.filter { it != lastFiller }.ifEmpty { pool }
        return candidates.random()
    }

    /**
     * Complex or lookup questions benefit from an earlier human "let me think" cue so there's
     * no awkward dead air; short casual exchanges wait a little longer so fast replies speak directly.
     */
    fun fillerDelayMs(userQuery: String): Long = when {
        lookupQuery.containsMatchIn(userQuery) -> 1050L
        complexQuery.containsMatchIn(userQuery) || userQuery.length >= 65 -> 1250L
        else -> 1750L
    }

    /**
     * Adaptive prosody tuning: adjusts the inferred reply mood and pacing based on the emotional
     * context of the user's preceding utterance (e.g., softer/slower if stressed, brisk if urgent).
     */
    fun adaptToUserTone(userQuery: String, inferredMood: VoiceMood): VoiceMood {
        if (userQuery.isBlank()) return inferredMood
        if (inferredMood != VoiceMood.Warm && inferredMood != VoiceMood.Neutral) return inferredMood
        return when {
            userStressedCue.containsMatchIn(userQuery) -> VoiceMood.Empathetic
            userRomanticCue.containsMatchIn(userQuery) -> VoiceMood.Affectionate
            userPlayfulCue.containsMatchIn(userQuery) -> VoiceMood.Amused
            userUrgentCue.containsMatchIn(userQuery) -> VoiceMood.Serious
            else -> inferredMood
        }
    }

    /** Remove internal prosody/emotion tags so chat bubbles and captions stay clean. */
    fun stripVoiceTags(text: String): String = text
        .replace(anyCueTagRegex, " ")
        .replace(Regex("""[ \t]{2,}"""), " ")
        .replace(Regex(""" *\n *"""), "\n")
        .trim()

    /** Parse raw model text into an expressive utterance with mood, pauses, and style steering. */
    fun parse(raw: String, expressive: Boolean = true, userContext: String = ""): ExpressiveUtterance {
        val explicitMood = extractExplicitMood(raw)
        val withPauseMarkers = raw
            .replace(Regex("""\[long\s+pause\]""", RegexOption.IGNORE_CASE), " §§LONG§§ ")
            .replace(Regex("""\[(?:pause|breath)\]""", RegexOption.IGNORE_CASE), " §§MED§§ ")
            .replace(Regex("""\[(?:short\s+pause|beat)\]""", RegexOption.IGNORE_CASE), " §§SHORT§§ ")
            .replace(Regex("""\[(?:laugh|laughs|chuckle)\]""", RegexOption.IGNORE_CASE), " haha, ")
            .replace(Regex("""\[giggle\]""", RegexOption.IGNORE_CASE), " hehe, ")
            .replace(Regex("""\[hmm\]""", RegexOption.IGNORE_CASE), " hmm, §§SHORT§§ ")
            .replace(Regex("""\[gasp\]""", RegexOption.IGNORE_CASE), " oh! §§SHORT§§ ")
            .replace(Regex("""\[sigh\]""", RegexOption.IGNORE_CASE), " §§SHORT§§ ")
            .replace(Regex("""\[hum\]""", RegexOption.IGNORE_CASE), " mmm, §§SHORT§§ ")
            .replace(moodTagRegex, " ")

        val display = stripVoiceTags(raw)
        val cleanWithMarkers = VoiceController.speakable(withPauseMarkers)
        val spoken = cleanWithMarkers
            .replace("§§LONG§§", "… ")
            .replace("§§MED§§", ", ")
            .replace("§§SHORT§§", " ")
            .replace(Regex("""\s+([,.!?…])"""), "$1")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()

        val baseMood = if (!expressive) VoiceMood.Neutral else explicitMood ?: inferMood(spoken)
        val mood = if (!expressive || explicitMood != null) baseMood else adaptToUserTone(userContext, baseMood)
        val segments = if (!expressive) {
            if (spoken.isBlank()) emptyList() else listOf(ProsodySegment(spoken, VoiceMood.Neutral))
        } else {
            buildSegments(cleanWithMarkers, mood)
        }

        val urgentBoost = if (expressive && userUrgentCue.containsMatchIn(userContext)) 1.07f else 1.0f
        val instruction = if (expressive) buildStyleInstruction(mood, spoken) else NeuralVoice.OPENAI_STYLE
        val speed = if (expressive) (mood.rate * urgentBoost).coerceIn(0.80f, 1.25f) else 1.0f
        return ExpressiveUtterance(
            spokenText = spoken,
            displayText = display,
            mood = mood,
            segments = segments,
            styleInstruction = instruction,
            speedMultiplier = speed,
        )
    }

    /** Generate W3C SSML for SSML-aware synthesis engines or custom TTS gateways. */
    fun toSsml(utterance: ExpressiveUtterance, baseRate: Float = 1.0f): String {
        val body = buildString {
            for (seg in utterance.segments) {
                if (seg.pauseBeforeMs > 0L) append("<break time=\"").append(seg.pauseBeforeMs).append("ms\"/>")
                val pctRate = ((baseRate * seg.rateScale) * 100f).toInt().coerceIn(60, 180)
                val pctPitch = (((seg.pitchScale - 1.0f) * 100f)).toInt().coerceIn(-25, 25)
                val pitchAttr = if (pctPitch >= 0) "+${pctPitch}%" else "${pctPitch}%"
                append("<prosody rate=\"").append(pctRate).append("%\" pitch=\"").append(pitchAttr).append("\">")
                append(escapeXml(seg.text))
                append("</prosody>")
                if (seg.pauseAfterMs > 0L) append("<break time=\"").append(seg.pauseAfterMs).append("ms\"/>")
            }
        }
        return "<speak>$body</speak>"
    }

    private fun extractExplicitMood(raw: String): VoiceMood? {
        val m = moodTagRegex.find(raw)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return null
        return when (m) {
            "warm" -> VoiceMood.Warm
            "thoughtful", "thinking", "hmm" -> VoiceMood.Thoughtful
            "excited", "gasp" -> VoiceMood.Excited
            "amused", "laugh", "laughs", "chuckle", "giggle" -> VoiceMood.Amused
            "curious" -> VoiceMood.Curious
            "empathetic", "soft", "calm", "sigh" -> VoiceMood.Empathetic
            "serious", "focused" -> VoiceMood.Serious
            "sing", "hum" -> VoiceMood.Melodic
            "whisper" -> VoiceMood.Whisper
            "flirty", "sweet" -> VoiceMood.Affectionate
            else -> null
        }
    }

    private fun inferMood(text: String): VoiceMood = when {
        amusedCue.containsMatchIn(text) -> VoiceMood.Amused
        empatheticCue.containsMatchIn(text) -> VoiceMood.Empathetic
        thoughtfulCue.containsMatchIn(text) -> VoiceMood.Thoughtful
        excitedCue.containsMatchIn(text) || text.endsWith("!") -> VoiceMood.Excited
        text.endsWith("?") -> VoiceMood.Curious
        text.contains("…") || text.contains("...") -> VoiceMood.Thoughtful
        else -> VoiceMood.Warm
    }

    private fun buildSegments(markedText: String, baseMood: VoiceMood): List<ProsodySegment> {
        if (markedText.isBlank()) return emptyList()
        val tokenRegex = Regex("""(§§LONG§§|§§MED§§|§§SHORT§§|—|…|\.\.\.)""")
        val out = mutableListOf<ProsodySegment>()
        var cursor = 0
        var pendingPauseBefore = 0L

        for (match in tokenRegex.findAll(markedText)) {
            val chunk = markedText.substring(cursor, match.range.first).trim()
            val pauseMs = when (match.value) {
                "§§LONG§§" -> 400L
                "§§MED§§", "…", "..." -> 260L
                "§§SHORT§§", "—" -> 160L
                else -> 170L
            }
            if (chunk.isNotEmpty()) {
                val segMood = adjustSegmentMood(chunk, baseMood)
                out += ProsodySegment(
                    text = chunk,
                    mood = segMood,
                    pauseBeforeMs = pendingPauseBefore,
                    pauseAfterMs = pauseMs,
                    pitchScale = segMood.pitch,
                    rateScale = segMood.rate,
                )
                pendingPauseBefore = 0L
            } else {
                pendingPauseBefore = maxOf(pendingPauseBefore, pauseMs)
            }
            cursor = match.range.last + 1
        }

        val tail = markedText.substring(cursor).trim()
        if (tail.isNotEmpty()) {
            val segMood = adjustSegmentMood(tail, baseMood)
            out += ProsodySegment(
                text = tail,
                mood = segMood,
                pauseBeforeMs = pendingPauseBefore,
                pauseAfterMs = 0L,
                pitchScale = segMood.pitch,
                rateScale = segMood.rate,
            )
        }
        return out
    }

    private fun adjustSegmentMood(chunk: String, base: VoiceMood): VoiceMood = when {
        chunk.endsWith("?") -> VoiceMood.Curious
        chunk.endsWith("!") && base == VoiceMood.Warm -> VoiceMood.Excited
        amusedCue.containsMatchIn(chunk) -> VoiceMood.Amused
        else -> base
    }

    private fun buildStyleInstruction(mood: VoiceMood, text: String): String = buildString {
        append(NeuralVoice.OPENAI_STYLE)
        append(" Current delivery: ")
        append(mood.styleHint)
        if (text.endsWith("?")) append(" End with a natural, genuinely curious upward inflection.")
        if (text.contains("…") || text.contains("—")) append(" Honour the brief reflective pauses naturally.")
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
