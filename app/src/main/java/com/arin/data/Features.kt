package com.arin.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Parts of Arin the owner can remove (hide) or bring back while Arin runs — no rebuild. Arin's AI changes them with the
 * `arin-self` command when the owner asks ("remove REA", "remove reverse engineering from settings"), always after the
 * owner confirms; Settings → Hidden features brings them back with one tap.
 */
object Features {
    /** A removable part: its key (used by `arin-self`), name, and what removing it does. */
    enum class Feature(val key: String, val label: String, val what: String) {
        REA("rea", "REA (Reverse Engineer Anything)",
            "REA is uninstalled, and its chat, ⋮ menu switch, install bar and Settings row are hidden."),
        REVERSE_ENGINEERING("reverse_engineering", "Reverse engineering",
            "Everything for changing APKs is hidden: REA (and it's uninstalled), the Reverse engineering and Rebuild APK " +
                "chats, the Rebuild & install button and the APK toolkit row in Settings."),
    }

    private const val PREFS = "arin-features"
    private const val KEY = "hidden"

    /** The removed parts (by key). Read by the UI, so screens update the moment it changes. */
    var hidden by mutableStateOf<Set<String>>(emptySet())
        private set

    fun load(c: Context) {
        hidden = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY, emptySet()).orEmpty().toSet()
    }

    fun setHidden(c: Context, f: Feature, hide: Boolean) {
        hidden = if (hide) hidden + f.key else hidden - f.key
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY, hidden).apply()
    }

    fun byKey(key: String): Feature? = Feature.entries.firstOrNull { it.key.equals(key.trim().replace('-', '_'), ignoreCase = true) }

    /** REA may be used and shown (neither REA nor all of reverse engineering was removed). */
    val reaAllowed: Boolean get() = Feature.REA.key !in hidden && Feature.REVERSE_ENGINEERING.key !in hidden

    /** The APK-changing tools (Rebuild chat, Rebuild & install, APK toolkit row) may be shown. */
    val reverseEngineeringAllowed: Boolean get() = Feature.REVERSE_ENGINEERING.key !in hidden

    // ---- The owner confirms every change Arin makes to itself ----

    /** A change waiting for the owner's Yes / No (shown over every screen by [SelfChangeDialog]). */
    class Ask(val title: String, val text: String, internal val answer: CompletableDeferred<Boolean>) {
        fun reply(yes: Boolean) { answer.complete(yes) }
    }

    var ask by mutableStateOf<Ask?>(null)
        private set
    private val asking = Mutex()

    /** Asks the owner; false when they say No or don't answer within 10 minutes. */
    suspend fun confirm(title: String, text: String): Boolean = asking.withLock {
        val a = Ask(title, text, CompletableDeferred())
        ask = a
        try {
            kotlinx.coroutines.withTimeoutOrNull(10 * 60_000L) { a.answer.await() } ?: false
        } finally {
            if (ask === a) ask = null
        }
    }
}
