package com.arin.selffix

import android.content.Context

/**
 * The boss → worker/helper orchestration is off by default: every tab uses only the one model the person picked in
 * Settings, directly. It is woken ONLY by the owner's Helper Mode switch ([HelperMode]): when that is on, [on] is true,
 * so the main model (boss) delegates the heavy work to the chosen second model through the delegation firewall. When
 * Helper Mode is off, [on] is false and the app works exactly as before. [godmode] (the stricter G0DM0D3 gateway) stays
 * off — Helper Mode uses the ordinary worker path, which already enforces owner-words-only-to-main.
 */
object Team {
    fun on(c: Context?): Boolean = HelperMode.on(c)

    fun godmode(c: Context): Boolean = false
}

/**
 * The phone runs one offline model at a time. Runs [block] and then loads back the offline model that was running
 * before, so the main model keeps talking to its own model.
 */
suspend fun <T> keepOfflineModel(c: Context, block: suspend () -> T): T {
    val before = runCatching { if (com.arin.llm.LocalModel.isUp()) com.arin.llm.LocalModel.lastModel(c) else null }.getOrNull()
    try {
        return block()
    } finally {
        if (before != null && before.exists()) runCatching {
            if (com.arin.llm.LocalModel.lastModel(c)?.name != before.name || !com.arin.llm.LocalModel.isUp())
                com.arin.llm.LocalModel.start(c, before) { }
        }
    }
}
