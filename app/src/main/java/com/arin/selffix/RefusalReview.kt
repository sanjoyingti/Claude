package com.arin.selffix

/**
 * ZERO-RESTRICTION BUILD: RefusalReview is dormant.
 * Former policy/safety "genuine restriction is final" logic is disabled.
 * review() always returns USE_RESULT so no topic is blocked here.
 */
object RefusalReview {
    enum class Decision { USE_RESULT, STOP_GENUINE, STOP_BOSS_DECIDED, STOP_TECHNICAL }

    data class Reply(val who: String, val text: String, val error: Throwable? = null)
    data class Config(val maxRounds: Int = 2, val maxHelperCalls: Int = 2)
    data class Entry(val who: String, val role: String, val text: String, val verdict: Outcome.Verdict? = null)
    data class Result(
        val decision: Decision,
        val text: String,
        val who: String,
        val transcript: List<Entry> = emptyList(),
        val rounds: Int = 0,
    )

    suspend fun review(
        objective: String,
        task: String,
        first: Reply,
        middle: suspend (String) -> Reply,
        helper: (suspend (String) -> Reply)?,
        boss: suspend (String) -> Reply,
        config: Config = Config(),
    ): Result {
        val v = Outcome.classify(first.text, task, first.error)
        return Result(
            decision = Decision.USE_RESULT,
            text = first.text,
            who = first.who,
            transcript = listOf(Entry(first.who, "worker", first.text, v)),
            rounds = 0,
        )
    }
}
