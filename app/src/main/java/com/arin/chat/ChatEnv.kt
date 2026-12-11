package com.arin.chat

import android.content.Context

/**
 * Each chat's own switches (owner's strict rule, 2026-12-05: every chat is its own environment). Turning Helper Mode,
 * the AI helper, Ask web, Web search or Deep research on or off in one chat changes only that chat. A reply (and a build
 * started from it) runs with its own chat's switches, read through [active], even while another chat is open.
 * Settings keeps the defaults a new chat starts with (and the other tabs' own switches).
 */
object ChatEnv {
    data class Env(
        val helperMode: Boolean,
        val aiHelper: Boolean,
        val askWeb: Boolean,
        val webSearch: Boolean,
        val deepResearch: Boolean,
    )

    /** The switches of the chat whose work runs on this thread (a reply, or a build it started); null elsewhere. */
    val active = ThreadLocal<Env?>()

    /**
     * Owner's strict rule (2026-12-10): the Web AI is asked ONLY while Ask web is switched on. [own] = the switches the
     * work carries itself (a build's chatEnv). Work with no chat switch at all (Build tab, Claude Code) never asks —
     * never the app-wide default, which starts on.
     */
    fun askWebOn(own: Env? = null): Boolean = (own ?: active.get())?.askWeb == true

    private fun prefs(c: Context) = c.getSharedPreferences("chat_env", Context.MODE_PRIVATE)

    fun get(c: Context, chat: String): Env? = prefs(c).getString(chat, null)?.let { s ->
        runCatching {
            val o = org.json.JSONObject(s)
            Env(o.optBoolean("helperMode"), o.optBoolean("aiHelper", true), o.optBoolean("askWeb"), o.optBoolean("webSearch"),
                o.optBoolean("deepResearch"))
        }.getOrNull()
    }

    fun put(c: Context, chat: String, e: Env) {
        val o = org.json.JSONObject().put("helperMode", e.helperMode).put("aiHelper", e.aiHelper).put("askWeb", e.askWeb)
            .put("webSearch", e.webSearch).put("deepResearch", e.deepResearch)
        prefs(c).edit().putString(chat, o.toString()).apply()
    }

    fun remove(c: Context, chat: String) = prefs(c).edit().remove(chat).apply()

    /** True when any chat other than [except] has Helper Mode on. */
    fun anyHelperMode(c: Context, except: String): Boolean =
        prefs(c).all.keys.any { it != except && get(c, it)?.helperMode == true }
}
