package com.arin.voice

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * On-device Edge AI processing layer for Arin's voice assistant.
 *
 * Runs locally with sub-millisecond latency (zero network calls) to provide:
 * 1. Local safety & privacy filtering (secret/API-key redaction and crisis/critical safety checks).
 * 2. Instant voice control commands (speed adjustment, pause/stop).
 * 3. Offline utility capabilities (time, date, battery, connectivity, quick arithmetic) so the
 *    assistant stays responsive even with no internet connection.
 */
object EdgeVoiceProcessor {

    enum class Action {
        None,
        SpeedUp,
        SlowDown,
        ResetSpeed,
        PauseListening,
    }

    data class EdgeDecision(
        val handledLocally: Boolean = false,
        val localReply: String? = null,
        val sanitizedText: String = "",
        val safetyFlagged: Boolean = false,
        val action: Action = Action.None,
    )

    // Patterns for accidental secrets/tokens that should never be spoken aloud or echoed back.
    private val apiKeyPattern = Regex("""\b(?:sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,}|Bearer\s+[A-Za-z0-9._-]{20,})\b""")
    private val cardNumberPattern = Regex("""\b(?:\d[ -]*?){15,16}\b""")

    // Critical self-harm / emergency safety filter (runs instantly on-device).
    private val crisisPattern = Regex(
        """(?i)\b(kill myself|end my life|commit suicide|want to die|how to hurt myself)\b""",
    )

    // Voice control commands handled instantly on-device.
    private val fasterCmd = Regex("""(?i)^(?:arin\s*,?\s*)?(?:speak|talk)\s+(?:a\s+bit\s+)?faster(?:\s+please)?[.!?]*$""")
    private val slowerCmd = Regex("""(?i)^(?:arin\s*,?\s*)?(?:speak|talk)\s+(?:a\s+bit\s+)?slower(?:\s+please)?[.!?]*$""")
    private val normalSpeedCmd = Regex("""(?i)^(?:arin\s*,?\s*)?(?:normal|reset)\s+(?:voice\s+)?speed[.!?]*$""")
    private val pauseCmd = Regex("""(?i)^(?:arin\s*,?\s*)?(?:pause\s+listening|stop\s+listening|go\s+quiet)[.!?]*$""")

    // Instant offline utility intents.
    private val timeQuery = Regex("""(?i)\bwhat(?:'s| is)\s+the\s+(?:current\s+)?time\b|\bwhat\s+time\s+is\s+it\b""")
    private val dateQuery = Regex("""(?i)\bwhat(?:'s| is)\s+(?:today'?s\s+)?date\b|\bwhat\s+day\s+is\s+(?:it|today)\b""")
    private val batteryQuery = Regex("""(?i)\b(?:battery\s+(?:level|percent|percentage|status)|how\s+much\s+battery)\b""")
    private val onlineQuery = Regex("""(?i)\b(?:am\s+i\s+(?:online|offline)|check\s+(?:internet|connection|network))\b""")
    private val simpleMath = Regex(
        """(?i)(?:what(?:'s| is)\s+|calculate\s+)?(-?\d+(?:\.\d+)?)\s*(plus|\+|minus|-|times|multiplied by|x|\*|divided by|over|/)\s*(-?\d+(?:\.\d+)?)\??$""",
    )

    /**
     * Evaluates a user's spoken utterance on-device before routing to the Custom API.
     *
     * @param input Raw recognized speech from the user.
     * @param context Optional Android context for battery/network inspection (null in pure JVM tests).
     * @param isOffline True when the device currently has no internet connection.
     */
    fun processInput(
        input: String,
        context: Context? = null,
        isOffline: Boolean = context?.let { !isNetworkAvailable(it) } ?: false,
    ): EdgeDecision {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return EdgeDecision(sanitizedText = "")

        val sanitized = redactSecrets(trimmed)

        // 1. Instant local safety check for acute self-harm crisis language.
        if (crisisPattern.containsMatchIn(sanitized)) {
            return EdgeDecision(
                handledLocally = true,
                localReply = "[empathetic] Hey, I'm really glad you spoke up, and I want you to be safe. [pause] Please reach out to someone you trust right now, or call your local emergency or crisis helpline—in India you can call Tele-MANAS at 14416, or in the US call or text 988. You don't have to go through this alone.",
                sanitizedText = sanitized,
                safetyFlagged = true,
            )
        }

        // 2. Instant local voice controls (zero network round-trip).
        when {
            fasterCmd.matches(sanitized) -> return EdgeDecision(
                handledLocally = true,
                localReply = "[warm] Sure, I'll speak a little faster now.",
                sanitizedText = sanitized,
                action = Action.SpeedUp,
            )
            slowerCmd.matches(sanitized) -> return EdgeDecision(
                handledLocally = true,
                localReply = "[warm] Got it, slowing down my pace for you.",
                sanitizedText = sanitized,
                action = Action.SlowDown,
            )
            normalSpeedCmd.matches(sanitized) -> return EdgeDecision(
                handledLocally = true,
                localReply = "[warm] Back to my normal speaking speed.",
                sanitizedText = sanitized,
                action = Action.ResetSpeed,
            )
            pauseCmd.matches(sanitized) -> return EdgeDecision(
                handledLocally = true,
                localReply = "[soft] Pausing now. Tap the orb whenever you want to talk again.",
                sanitizedText = sanitized,
                action = Action.PauseListening,
            )
        }

        // 3. Instant local device & utility intents (works both online and offline with 0ms latency).
        if (timeQuery.containsMatchIn(sanitized)) {
            val now = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            return EdgeDecision(
                handledLocally = true,
                localReply = "[warm] It's $now right now.",
                sanitizedText = sanitized,
            )
        }
        if (dateQuery.containsMatchIn(sanitized)) {
            val today = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.getDefault()).format(Date())
            return EdgeDecision(
                handledLocally = true,
                localReply = "[warm] Today is $today.",
                sanitizedText = sanitized,
            )
        }
        if (batteryQuery.containsMatchIn(sanitized) && context != null) {
            val pct = batteryPercent(context)
            val reply = if (pct >= 0) "[warm] Your phone battery is at $pct percent."
            else "[thoughtful] I couldn't read the battery level right now."
            return EdgeDecision(handledLocally = true, localReply = reply, sanitizedText = sanitized)
        }
        if (onlineQuery.containsMatchIn(sanitized) && context != null) {
            val online = isNetworkAvailable(context)
            val reply = if (online) "[warm] You're online and connected."
            else "[empathetic] You're offline right now, so I'm running in local edge mode."
            return EdgeDecision(handledLocally = true, localReply = reply, sanitizedText = sanitized)
        }
        evaluateSimpleMath(sanitized)?.let { answer ->
            return EdgeDecision(
                handledLocally = true,
                localReply = "[warm] That comes out to $answer.",
                sanitizedText = sanitized,
            )
        }

        // 4. Offline graceful handling when no cloud API can be reached.
        if (isOffline) {
            return EdgeDecision(
                handledLocally = false,
                sanitizedText = sanitized,
            )
        }

        return EdgeDecision(handledLocally = false, sanitizedText = sanitized)
    }

    /**
     * Local output safety filter applied right before TTS speaks a sentence.
     * Strips accidental secret keys or raw credentials so they are never read aloud.
     */
    fun filterSpokenOutput(text: String): String = redactSecrets(text)

    /** Redacts API tokens and card-like 15–16 digit numbers from text. */
    fun redactSecrets(text: String): String = text
        .replace(apiKeyPattern, "a hidden key")
        .replace(cardNumberPattern) { m ->
            val digits = m.value.count { it.isDigit() }
            if (digits in 15..16) "a private number" else m.value
        }

    /** Evaluates basic two-operand spoken arithmetic locally without a network call. */
    fun evaluateSimpleMath(query: String): String? {
        val m = simpleMath.find(query.trim()) ?: return null
        val a = m.groupValues[1].toDoubleOrNull() ?: return null
        val op = m.groupValues[2].lowercase(Locale.ROOT).trim()
        val b = m.groupValues[3].toDoubleOrNull() ?: return null
        val result = when (op) {
            "plus", "+" -> a + b
            "minus", "-" -> a - b
            "times", "multiplied by", "x", "*" -> a * b
            "divided by", "over", "/" -> {
                if (abs(b) < 1e-12) return "undefined, since you can't divide by zero"
                a / b
            }
            else -> return null
        }
        return if (result % 1.0 == 0.0 && abs(result) < 1e12) {
            result.toLong().toString()
        } else {
            String.format(Locale.US, "%.2f", result).trimEnd('0').trimEnd('.')
        }
    }

    /** Checks whether the device currently has an active internet-capable network. */
    fun isNetworkAvailable(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    private fun batteryPercent(context: Context): Int = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) (level * 100) / scale else -1
    }.getOrDefault(-1)
}
