package com.arin.brain

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import org.json.JSONArray
import org.json.JSONObject
import kotlin.reflect.KProperty

/**
 * Every choice of the new pages, kept on the phone. Nothing here is a limit: each safety question and each switch that could
 * hold Arin back starts off, and only the owner turns it on.
 */
object Prefs {
    private lateinit var sp: SharedPreferences
    lateinit var app: Context
        private set

    /** Every choice is read here, once and before the first page is drawn, so no page can meet one that is made while it is being drawn. */
    fun load(c: Context) { app = c.applicationContext; sp = app.getSharedPreferences("arin_brain", Context.MODE_PRIVATE); if (!sp.getBoolean("chat417", false)) sp.edit().putBoolean("chat417", true).remove("way").apply(); all.forEach { it.st() } }
    private val all = ArrayList<Pref<*>>()

    class Pref<T>(private val key: String, private val normal: T) {
        init { all += this }
        private var state: MutableState<T>? = null
        internal fun st(): MutableState<T> = state ?: mutableStateOf(read()).also { state = it }
        @Suppress("UNCHECKED_CAST")
        private fun read(): T = when (normal) {
            is String -> (sp.getString(key, normal) ?: normal) as T
            is Boolean -> sp.getBoolean(key, normal) as T
            is Int -> sp.getInt(key, normal) as T
            is Float -> sp.getFloat(key, normal) as T
            else -> normal
        }
        internal val name get() = key
        internal fun back() { st().value = normal; sp.edit().remove(key).apply() }
        operator fun getValue(o: Any?, p: KProperty<*>): T = st().value
        operator fun setValue(o: Any?, p: KProperty<*>, v: T) {
            st().value = v
            sp.edit().apply {
                when (v) { is String -> putString(key, v); is Boolean -> putBoolean(key, v); is Int -> putInt(key, v); is Float -> putFloat(key, v) }
            }.apply()
        }
    }

    /** Everything that is only about looks and habits. What the owner chose for the AI itself stays. */
    fun reset() { val stay = setOf("look", "seen_version", "brain_api", "brain_model", "brain_login", "hands_off", "standing", "skills_on", "voice_url", "hand", "way"); all.filter { it.name !in stay }.forEach { it.back() } }

    fun raw(key: String): String = sp.getString(key, "") ?: ""
    fun raw(key: String, v: String) = sp.edit().putString(key, v).apply()

    // ---- the new look
    var look by Pref("look", "new")                 // new | classic
    var seen by Pref("seen_version", 0)
    var theme by Pref("theme", "Night Peak")
    var lightTheme by Pref("theme_light", "First Light")
    var followPhone by Pref("follow_phone", false)
    var wallpaper by Pref("wallpaper", "none")
    var wallpaperDim by Pref("wallpaper_dim", 0.35f)
    var glass by Pref("glass", 0f)                   // 0 = solid panels, up to 0.8 = see-through
    var fontApp by Pref("font_app", "Roboto")
    var fontHead by Pref("font_head", "Lexend")
    var fontCode by Pref("font_code", "JetBrains Mono")
    var sizeApp by Pref("size_app", 1f)
    var sizeChat by Pref("size_chat", 1f)
    var sizeCode by Pref("size_code", 13f)
    var sizeTerm by Pref("size_term", 13f)
    var bottomBar by Pref("bottom_bar", true)
    var showUse by Pref("show_use", true)
    var foldSteps by Pref("fold_steps", true)
    var enterSends by Pref("enter_sends", false)
    var pet by Pref("pet", "none")
    var petOver by Pref("pet_over", false)
    var floating by Pref("floating", false)
    var language by Pref("language", "")

    // ---- the settings in AntiGem's order
    var home by Pref("home_style", "ask")            // ask = "How can I help you today?" | peaks = Arin's mountains
    var motion by Pref("motion", true)
    var links by Pref("links", "arin")               // arin = Arin's browser | phone = the phone's own
    var subtitle by Pref("chat_subtitle", true)
    var sideOld by Pref("side_old", true)            // Arin's own chats in the list of chats
    var jump by Pref("jump", true)
    var pill by Pref("pill", true)
    var pillLeft by Pref("pill_left", false)
    var pillPages by Pref("pill_pages", "chat,code,term,files,browser,notes,harnesses,settings")
    var petSize by Pref("pet_size", 62)
    var petMoves by Pref("pet_moves", true)
    var petRest by Pref("pet_rest", true)            // it sits still while the phone saves battery
    var maths by Pref("maths", true)
    var diagrams by Pref("diagrams", true)
    var stemHint by Pref("stem_hint", false)         // tells the AI that Arin shows formulas and diagrams
    var steer by Pref("steer", true)                 // a message during work: true = to the harness now, false = in the row
    var termKeys by Pref("term_keys", true)
    var termRow by Pref("term_row", "")              // the owner's own row of keys
    var uiLang by Pref("ui_lang", "")                // "" = English
    var classicTools by Pref("classic_tools", true)

    // ---- who does the work
    var way by Pref("way", "one")                    // brain | all | one | mission | review
    var hand by Pref("hand", "claude")
    var share by Pref("share", "same")               // same | split
    var second by Pref("second_look", "big")         // never | big | always
    var saver by Pref("saver", "auto")               // auto | shared | lean | own | full
    var firstWins by Pref("first_wins", true)
    var ask by Pref("ask", "never")                  // never | risky | always
    var apply by Pref("apply", "auto")               // auto | ask
    var effort by Pref("effort", "")
    var brainApi by Pref("brain_api", "")
    var brainModel by Pref("brain_model", "")
    var brainLogin by Pref("brain_login", "")        // "" = Custom API | claude | codex
    var off by Pref("hands_off", "")                 // harnesses switched off, separated by commas
    var timeout by Pref("api_timeout_min", 15)
    var context by Pref("standing", "")
    var contextOn by Pref("standing_on", true)
    var useFacts by Pref("use_facts", true)
    var skillsOn by Pref("skills_on", "")

    // ---- voice, reading, background
    var readAloud by Pref("read_aloud", false)
    var readSpeed by Pref("read_speed", 1f)
    var sendWords by Pref("send_words", "send it")
    var cancelWords by Pref("cancel_words", "scratch that")
    var voiceUrl by Pref("voice_url", "")
    var voiceId by Pref("voice_id", "")
    var keepScreen by Pref("keep_screen", false)
    var alerts by Pref("alerts", true)

    fun isOff(h: String) = h in off.split(',')
    fun setOff(h: String, v: Boolean) { off = (off.split(',').filter { it.isNotBlank() && it != h } + if (v) listOf(h) else emptyList()).joinToString(",") }

    /** What the owner chose for one harness: {"login":bool,"api":id,"model":name,"effort":""}. Empty = the same as the brain. */
    private val handState = HashMap<String, MutableState<String>>()
    fun handCfg(h: String): JSONObject = JSONObject(handState.getOrPut(h) { mutableStateOf(raw("hand_$h").ifBlank { "{}" }) }.value)
    fun handCfg(h: String, change: JSONObject.() -> Unit) {
        val j = handCfg(h).apply(change)
        raw("hand_$h", j.toString()); handState.getOrPut(h) { mutableStateOf("{}") }.value = j.toString()
    }
}

// ---- small helpers for JSON

fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }
fun json(vararg p: Pair<String, Any?>): JSONObject = JSONObject().apply { p.forEach { (k, v) -> if (v != null) put(k, v) } }
fun jarr(items: Iterable<Any?>): JSONArray = JSONArray().apply { items.forEach { put(it) } }
