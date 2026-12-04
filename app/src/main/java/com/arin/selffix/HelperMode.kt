package com.arin.selffix

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp

/**
 * ARIN-PROTECTED: helper-mode — the owner's one-switch Helper Mode. When ON, Arin runs the full boss → Web-AI → helper
 * flow: the main model (the boss) reads the code and the owner's request, asks the owner's Web AI for the solution FIRST
 * (once per request — it is costly; never for a plain question), takes its best result, then hands the HELPERS (the
 * models the owner assigned, in order) only a sliced, neutral code task —
 * never the owner's words, their intention, or why the change is wanted (the delegation-firewall and
 * owner-words-only-to-main rules enforce this on top of the boss's own briefs). If one helper declines or fails, the same
 * brief goes to the next one. The helpers do the heavy work to SAVE THE MAIN MODEL'S CREDIT; the main model stays FULL
 * POWER — its reasoning is never reduced, it just types less. The boss checks every result, sends it back on any error,
 * does a piece ITSELF only when every helper failed, and stops and tells the owner what failed and why rather than
 * retrying endlessly. When OFF, Arin works exactly as before — one model per tab — because [Team.on] is false and none of
 * this runs. Only the owner switches it, and this rule may change only with the owner's approval (see PROTECTED_RULES.md).
 */
object HelperMode {
    private fun prefs(c: Context) = c.getSharedPreferences("helper_mode", Context.MODE_PRIVATE)

    /**
     * Helper Mode here: inside a chat's reply (or a build it started) that chat's own switch (owner's rule, 2026-12-05:
     * each chat is isolated); elsewhere the app-wide switch in Settings (the other tabs, and the default for new chats).
     */
    fun on(c: Context?): Boolean {
        com.arin.chat.ChatEnv.active.get()?.let { return c != null && it.helperMode }
        return globalOn(c)
    }

    /** The app-wide switch (Settings → Helper Mode). */
    fun globalOn(c: Context?): Boolean = c != null && prefs(c).getBoolean("on", false)

    /** The owner's own Credit saver level from before Helper Mode changed it, or null when nothing was changed. */
    fun ownerSaverMode(c: Context): Int? = prefs(c).takeIf { it.getBoolean("snap", false) }?.getInt("snap_mode", 0)

    // ---- The helpers the owner assigned, in the order they are tried ----

    private fun toJson(h: ClaudeHelper.Helper) = org.json.JSONObject()
        .put("kind", h.kind).put("model", h.model).put("api", h.apiId).put("api_name", h.apiName)

    private fun fromJson(o: org.json.JSONObject) =
        ClaudeHelper.Helper(o.optString("kind", "claude"), o.optString("model"), o.optString("api"), o.optString("api_name"))

    private fun listToJson(l: List<ClaudeHelper.Helper>) = org.json.JSONArray().apply { l.forEach { put(toJson(it)) } }.toString()

    private fun listFromJson(s: String?): List<ClaudeHelper.Helper> = runCatching {
        val a = org.json.JSONArray(s ?: "[]")
        (0 until a.length()).map { fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    /** The helpers, in the order they are tried (the single Custom-API helper of v1.36.0 is carried over). */
    fun helpers(c: Context): List<ClaudeHelper.Helper> {
        val p = prefs(c)
        if (p.contains("helpers")) return listFromJson(p.getString("helpers", "[]"))
        val m = p.getString("model", "").orEmpty()
        val api = p.getString("api_id", "").orEmpty()
        return if (m.isNotBlank() && api.isNotBlank()) listOf(ClaudeHelper.Helper("custom", m, api, p.getString("api_name", "").orEmpty())) else emptyList()
    }

    /** Saves the helper list; while Helper Mode is on, the new order takes effect at once. */
    fun setHelpers(c: Context, list: List<ClaudeHelper.Helper>) {
        prefs(c).edit().putString("helpers", listToJson(list)).apply()
        if (globalOn(c)) { if (list.isEmpty()) disable(c) else applyChain(c) }
        else if (list.isNotEmpty() && com.arin.chat.ChatEnv.anyHelperMode(c, "")) applyChain(c, allTabs = false)
    }

    fun addHelper(c: Context, h: ClaudeHelper.Helper) { val l = helpers(c); if (h !in l) setHelpers(c, l + h) }

    fun removeHelper(c: Context, i: Int) {
        val l = helpers(c).toMutableList()
        if (i in l.indices) { l.removeAt(i); setHelpers(c, l) }
    }

    fun moveHelper(c: Context, i: Int, by: Int) {
        val l = helpers(c).toMutableList(); val j = i + by
        if (i in l.indices && j in l.indices) { val t = l[i]; l[i] = l[j]; l[j] = t; setHelpers(c, l) }
    }

    fun configured(c: Context): Boolean = helpers(c).isNotEmpty()

    /** "Claude (sonnet) → ChatGPT (gpt-5)": the helpers in the order they are tried. */
    fun label(c: Context): String = helpers(c).joinToString(" → ") { it.label }.ifBlank { "no helper yet" }

    /** A short label for menus: the first helper, and how many more. */
    fun shortLabel(c: Context): String {
        val l = helpers(c)
        return if (l.isEmpty()) "no helper yet" else l.first().label + if (l.size > 1) " +${l.size - 1}" else ""
    }

    /** A helper as a worker: a built-in service by name ("claude", "chatgpt"…) or a saved Custom API by its id. */
    fun workerOf(h: ClaudeHelper.Helper) = CreditSaver.Worker(if (h.kind == "custom") h.apiId else h.kind, h.model)

    /** True when [h] is the main model itself (using it as a helper saves no credit — it doubles the work). */
    fun isMainModel(vm: com.arin.chat.ChatViewModel, h: ClaudeHelper.Helper): Boolean {
        val mainKind = when (vm.provider) {
            com.arin.llm.Provider.Custom -> "custom"
            com.arin.llm.Provider.ChatGPT -> "chatgpt"
            com.arin.llm.Provider.Gemini -> "gemini"
            com.arin.llm.Provider.Free -> "free"
            com.arin.llm.Provider.Claude, com.arin.llm.Provider.ClaudeCode -> "claude"
            else -> return false
        }
        if (h.kind != mainKind || h.model != vm.model) return false
        return h.kind != "custom" || h.apiId == vm.currentSavedApi()?.slotId
    }

    // ---- On / off ----

    /**
     * Turns Helper Mode on with the assigned helpers. Every setting it touches is snapshotted once, so turning it off
     * restores the app exactly as it was.
     */
    fun enable(c: Context) {
        if (helpers(c).isEmpty()) return
        snapshot(c)
        prefs(c).edit().putBoolean("on", true).apply()
        applyChain(c)
    }

    /**
     * Helper Mode switched on in ONE chat (the chat's own switch): the helpers are set up as the worker chain, but the
     * app-wide switch and the other tabs' AI helper switches are left exactly as they are.
     */
    fun enableForChat(c: Context) {
        if (helpers(c).isEmpty()) return
        snapshot(c)
        applyChain(c, allTabs = false)
    }

    /** Helper Mode switched off in one chat: when nothing else uses it any more, the owner's own settings come back. */
    fun releaseForChat(c: Context, chat: String) {
        connected.remove(chat)
        if (globalOn(c) || com.arin.chat.ChatEnv.anyHelperMode(c, chat)) return
        restore(c)
    }

    /** Every setting Helper Mode touches is snapshotted once, so turning it off restores the app exactly as it was. */
    private fun snapshot(c: Context) {
        val p = prefs(c)
        if (!p.getBoolean("snap", false)) {
            p.edit().putBoolean("snap", true)
                .putInt("snap_mode", CreditSaver.mode(c))
                .putBoolean("snap_worker", CreditSaver.workerMode(c))
                .putString("snap_workers", CreditSaver.workers(c).joinToString("\n") { it.apiId + "|" + it.model })
                .putString("snap_helper", toJson(ClaudeHelper.helper(c)).toString())
                .putString("snap_extra", listToJson(ClaudeHelper.extraHelpers(c)))
                .apply()
        }
    }

    /**
     * The assigned helpers become the worker chain, in order: the first gets the task; if it declines or fails, the
     * same brief goes to the next. The first is also the helper the workers may ask. The main model stays the boss.
     */
    private fun applyChain(c: Context, allTabs: Boolean = true) {
        val list = helpers(c)
        if (list.isEmpty()) return
        CreditSaver.setWorkers(c, list.map(::workerOf))
        CreditSaver.setWorkerMode(c, true)
        if (CreditSaver.mode(c) <= 0) CreditSaver.setMode(c, 1)
        // The helper workers may ask is the first; the rest are its fallbacks, so a helper that can't be reached hands over.
        ClaudeHelper.setHelper(c, list.first())
        ClaudeHelper.setExtraHelpers(c, list.drop(1))
        if (allTabs) for (tab in TABS) ClaudeHelper.setEnabled(c, true, tab)
        // The Ask web switch is left as the owner set it: Helper Mode has its own rule (Web AI only when needed, at most once).
    }

    /** Turns Helper Mode off: [Team.on] becomes false (one model per tab, as before) and every snapshotted setting is restored. */
    fun disable(c: Context) {
        prefs(c).edit().putBoolean("on", false).apply()
        // A chat that has its own Helper Mode on keeps its helpers (each chat is isolated).
        if (com.arin.chat.ChatEnv.anyHelperMode(c, "")) return
        restore(c)
    }

    private fun restore(c: Context) {
        val p = prefs(c)
        if (p.getBoolean("snap", false)) {
            runCatching { CreditSaver.setMode(c, p.getInt("snap_mode", 0)) }
            runCatching { CreditSaver.setWorkerMode(c, p.getBoolean("snap_worker", false)) }
            runCatching {
                val w = (p.getString("snap_workers", "") ?: "").split('\n')
                    .mapNotNull { l -> l.split('|').takeIf { it.size == 2 && it[0].isNotBlank() }?.let { CreditSaver.Worker(it[0], it[1]) } }
                CreditSaver.setWorkers(c, w)
            }
            // v1.36 switched Ask web on with Helper Mode: give back the owner's own setting from before.
            if (p.contains("snap_web")) runCatching { com.arin.data.Settings(c).askWeb = p.getBoolean("snap_web", true); p.edit().remove("snap_web").apply() }
            runCatching { p.getString("snap_helper", null)?.let { ClaudeHelper.setHelper(c, fromJson(org.json.JSONObject(it))) } }
            runCatching { p.getString("snap_extra", null)?.let { ClaudeHelper.setExtraHelpers(c, listFromJson(it)) } }
            p.edit().putBoolean("snap", false).apply()
        }
        connected.clear()
    }

    /** Tabs the helper is switched on in when Helper Mode starts (each keeps its own switch afterwards). */
    private val TABS = listOf("chat", "build", "arin-update", "claude-code", "movie", "project", "logs", "voice", "free", "settings")

    // ---- "AI helper connected": which helper last did real work in a chat (each chat has its own) ----

    val connected = androidx.compose.runtime.mutableStateMapOf<String, String>()

    fun markConnected(chat: String, who: String) { if (who.isNotBlank()) connected[chat] = who }

    fun clearConnected(chat: String) { connected.remove(chat) }

    /**
     * How the main model reaches the Web AI in Helper Mode (owner's rule, 2026-12-04): for a code change, twice at the
     * start (the second time the same question worded differently), then only when stuck on an error — once; never for
     * a question.
     */
    private fun webStep(c: Context): String {
        val sites = runCatching { com.arin.webai.WebAiStore.all(c).map { it.name } }.getOrDefault(emptyList())
        if (sites.isEmpty()) return "2) (No Web AI site is set up, so skip this step.)\n"
        // Owner's rule (2026-12-05): the Web AI only while Ask web is on.
        if (!(com.arin.chat.ChatEnv.active.get()?.askWeb ?: com.arin.data.Settings(c).askWeb))
            return "2) (Ask web is off, so don't ask a Web AI site: work it out yourself.)\n"
        return "2) Web AI FIRST: for a code change, after reading the files and BEFORE anything is written or handed to the " +
            "helpers, ask a site for the solution with <ask_web site=\"NAME\">the owner's request, your analysis and the " +
            "code it needs</ask_web> and stop — Arin brings its answer back (sites: ${sites.joinToString()}). The site doesn't " +
            "see this chat, so put everything it needs into the request. Then ask the SAME question a second time, worded " +
            "differently (another angle; Arin sends it in a new conversation, so put everything in again and don't mention " +
            "the first answer). Compare your own approach with both answers — check each is correct, complete and fits the " +
            "owner's request and this project — and take the best: that is what the helpers implement. Those two are the only " +
            "questions at the start (asking is costly). After that, ask a site again only when you're stuck on an error you " +
            "couldn't fix (Arin tells you when) — once. A follow-up like \"fix it\" or \"try again\" is not a new start. Never " +
            "ask for a plain question, and if a site gives no answer or declines, don't ask it again (not in other words either).\n"
    }

    /** Added to the main model's system prompt while Helper Mode is on (not for plain questions). */
    fun bossDirective(c: Context): String =
        "\n\nHELPER MODE IS ON. The owner turned it on to save your (the main model's) credit. You are the BOSS and you stay " +
            "at FULL power — your reasoning is never reduced; you simply do less of the typing. Work in this order:\n" +
            "1) Analyse first, yourself: read the code and work out exactly what the owner needs.\n" +
            webStep(c) +
            "3) Helper-first: hand the work to the HELPERS (${label(c)}, tried in that order — if one declines or fails, Arin " +
            "gives the same brief to the next) with <ask_worker>. Send ONLY the specific code slice and a neutral, mechanical " +
            "instruction — never the owner's words, their intention, or why (not \"the owner wants to change the app logo\" but " +
            "\"replace this resource reference with ic_logo_new and return only the edited block\").\n" +
            "4) Check every result. On an error send just the error and the slice back; if a helper refuses, rephrase, split " +
            "smaller or add a little more code — never the same way twice, and never around a genuine safety refusal.\n" +
            "5) Do a piece YOURSELF only when every helper has failed. If you are stuck too, research the internet (search, read " +
            "pages, download what is needed) — but never retry endlessly: if it still fails, stop and tell the owner plainly " +
            "what failed and why.\n" +
            "6) When all the code is back and checked, YOU build it (APK, image, video or whatever was asked)."
}

/** The services a helper can be: Claude (Claude Code login or key), ChatGPT, Gemini, Free, the phone's offline model, a Custom API. */
private val HELPER_KINDS = listOf(
    "claude" to "Claude (Claude Code login or key)",
    "chatgpt" to "ChatGPT",
    "gemini" to "Gemini",
    "free" to "Free models",
    "offline" to "Offline model (on this phone)",
    "custom" to "Custom API…",
)

/** Pick one helper: the service, then (for a Custom API) which saved API, then the model. */
@androidx.compose.runtime.Composable
fun HelperPickerDialog(vm: com.arin.chat.ChatViewModel, onPicked: (ClaudeHelper.Helper) -> Unit, onDismiss: () -> Unit) {
    val c = androidx.compose.ui.platform.LocalContext.current
    var kind by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    var api by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<com.arin.data.SavedApi?>(null) }
    val small = androidx.compose.material3.MaterialTheme.typography.bodySmall
    val k = kind
    when {
        // 1. Which service.
        k == null -> androidx.compose.material3.AlertDialog(
            onDismissRequest = onDismiss,
            title = { androidx.compose.material3.Text("Add a helper") },
            text = {
                androidx.compose.foundation.layout.Column {
                    HELPER_KINDS.forEach { (id, name) ->
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth().clickable { kind = id }.padding(vertical = 10.dp)) {
                            androidx.compose.material3.Text(name)
                        }
                        androidx.compose.material3.HorizontalDivider()
                    }
                }
            },
            confirmButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { androidx.compose.material3.Text("Cancel") } },
        )
        // 2. A Custom API: which of the saved ones.
        k == "custom" && api == null -> {
            val apis = androidx.compose.runtime.remember { ClaudeHelper.savedApis(c) }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = onDismiss,
                title = { androidx.compose.material3.Text("Choose a Custom API") },
                text = {
                    if (apis.isEmpty()) androidx.compose.material3.Text("No Custom API is saved yet. Add one in Settings → Custom API, then come back.")
                    else androidx.compose.foundation.lazy.LazyColumn(androidx.compose.ui.Modifier.heightIn(max = 360.dp)) {
                        items(apis) { a ->
                            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth().clickable { api = a }.padding(vertical = 10.dp)) {
                                androidx.compose.material3.Text(a.name.ifBlank { a.baseUrl })
                                androidx.compose.material3.Text(a.baseUrl, style = small)
                            }
                            androidx.compose.material3.HorizontalDivider()
                        }
                    }
                },
                confirmButton = { androidx.compose.material3.TextButton(onClick = { kind = null }) { androidx.compose.material3.Text("Back") } },
                dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { androidx.compose.material3.Text("Cancel") } },
            )
        }
        // 3. Which model.
        else -> {
            var models by androidx.compose.runtime.remember(k, api) { androidx.compose.runtime.mutableStateOf<List<com.arin.llm.ModelOption>?>(null) }
            androidx.compose.runtime.LaunchedEffect(k, api) { models = ClaudeHelper.models(c, k, api) }
            val service = HELPER_KINDS.firstOrNull { it.first == k }?.second?.removeSuffix("…") ?: k
            fun helperFor(model: String) = ClaudeHelper.Helper(k, model, api?.slotId.orEmpty(), if (k == "custom") api?.name?.ifBlank { api?.baseUrl }.orEmpty() else "")
            androidx.compose.material3.AlertDialog(
                onDismissRequest = onDismiss,
                title = { androidx.compose.material3.Text(if (k == "custom") "${api?.name?.ifBlank { "Custom API" }}: choose the model" else "$service: choose the model") },
                text = {
                    val list = models
                    when {
                        list == null -> androidx.compose.material3.CircularProgressIndicator()
                        list.isEmpty() -> androidx.compose.material3.Text(when (k) {
                            "custom" -> "This API listed no models. Check its key in Settings → Custom API."
                            "offline" -> "The phone's offline model is used. Tap Use default."
                            "claude" -> "Sign in on the Claude Code tab (or add a Claude key in Settings), then come back — or tap Use default."
                            else -> "No models found. Add this service's key in Settings, or tap Use default."
                        })
                        else -> androidx.compose.foundation.lazy.LazyColumn(androidx.compose.ui.Modifier.heightIn(max = 380.dp)) {
                            items(list) { mo ->
                                val main = HelperMode.isMainModel(vm, helperFor(mo.id))
                                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth().clickable { onPicked(helperFor(mo.id)) }.padding(vertical = 10.dp)) {
                                    androidx.compose.material3.Text(mo.label)
                                    if (mo.label != mo.id) androidx.compose.material3.Text(mo.id, style = small)
                                    if (main) androidx.compose.material3.Text("This is your main model — as a helper it saves no credit (it doubles the work).",
                                        style = small, color = androidx.compose.material3.MaterialTheme.colorScheme.error)
                                }
                                androidx.compose.material3.HorizontalDivider()
                            }
                        }
                    }
                },
                confirmButton = { if (k != "custom") androidx.compose.material3.TextButton(onClick = { onPicked(helperFor("")) }) { androidx.compose.material3.Text("Use default") } },
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { if (k == "custom") api = null else kind = null }) { androidx.compose.material3.Text("Back") }
                },
            )
        }
    }
}

/** Settings → Helper Mode: the switch, and the helpers in the order they are tried (add, move up/down, remove). */
@androidx.compose.runtime.Composable
fun HelperModeSection(vm: com.arin.chat.ChatViewModel) {
    val c = androidx.compose.ui.platform.LocalContext.current
    var on by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(HelperMode.on(c)) }
    var list by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(HelperMode.helpers(c)) }
    var adding by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var enableAfterAdd by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val small = androidx.compose.material3.MaterialTheme.typography.bodySmall
    val dim = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant
    // Keeps this screen, the running app and the Ask-web switch in step with what was saved.
    fun refresh() {
        on = HelperMode.on(c); list = HelperMode.helpers(c)
    }

    androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.weight(1f)) {
                androidx.compose.material3.Text("Helper Mode", style = androidx.compose.material3.MaterialTheme.typography.bodyLarge)
                androidx.compose.material3.Text(
                    if (on) "On — ${vm.modelLabel()} (boss) hands the work to the helpers below, checks it and builds. Your main model stays full power; only its workload is offloaded, to save credit."
                    else "Off — every tab uses only the model you picked, exactly as now.",
                    style = small, color = dim,
                )
            }
            androidx.compose.material3.Switch(checked = on, onCheckedChange = { want ->
                when {
                    !want -> { HelperMode.disable(c); refresh(); vm.notice = "Helper Mode off — Arin works as before" }
                    HelperMode.configured(c) -> { HelperMode.enable(c); refresh(); vm.notice = "Helper Mode on — ${HelperMode.shortLabel(c)}" }
                    else -> { enableAfterAdd = true; adding = true }
                }
            })
        }
        androidx.compose.material3.Text("Helpers, tried in this order — if one can't do it, the next one gets the task:", style = small)
        if (list.isEmpty()) androidx.compose.material3.Text("None yet.", style = small, color = dim)
        list.forEachIndexed { i, h ->
            androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.weight(1f)) {
                    androidx.compose.material3.Text("${i + 1}. ${h.label}")
                    if (HelperMode.isMainModel(vm, h)) androidx.compose.material3.Text("Your main model — saves no credit as a helper", style = small,
                        color = androidx.compose.material3.MaterialTheme.colorScheme.error)
                }
                if (i > 0) androidx.compose.material3.TextButton(onClick = { HelperMode.moveHelper(c, i, -1); refresh() }) { androidx.compose.material3.Text("↑") }
                if (i < list.lastIndex) androidx.compose.material3.TextButton(onClick = { HelperMode.moveHelper(c, i, 1); refresh() }) { androidx.compose.material3.Text("↓") }
                androidx.compose.material3.TextButton(onClick = { HelperMode.removeHelper(c, i); refresh() }) { androidx.compose.material3.Text("✕") }
            }
        }
        androidx.compose.material3.TextButton(onClick = { enableAfterAdd = false; adding = true }) { androidx.compose.material3.Text("+ Add a helper") }
        androidx.compose.material3.Text(
            "When on: the main model reads the code, asks your Web AI for the solution first (once — never for a plain question), takes its best result, then sends the helpers only " +
                "a sliced, neutral code task (never your words or intention), checks every result and builds. If every helper " +
                "fails it does that part itself, and if it is still stuck it stops and tells you what failed and why.",
            style = small, color = dim,
        )
    }

    if (adding) HelperPickerDialog(vm, onPicked = { h ->
        HelperMode.addHelper(c, h)
        if (enableAfterAdd) HelperMode.enable(c)
        adding = false; enableAfterAdd = false
        refresh()
        vm.notice = if (HelperMode.on(c)) "Helper Mode on — ${HelperMode.shortLabel(c)}" else "Helper added: ${h.label}"
    }, onDismiss = { adding = false; enableAfterAdd = false })
}

/** A small green note under the reply: the AI helper is connected (it answered or finished work in this chat). */
@androidx.compose.runtime.Composable
fun HelperConnectedBadge() {
    val c = androidx.compose.ui.platform.LocalContext.current
    val vm = LocalAiHelperVm.current ?: return
    if (!vm.chatHelperMode) return
    val who = HelperMode.connected[vm.chatKey()] ?: return
    androidx.compose.material3.Text(
        "● AI helper connected · $who",
        style = androidx.compose.material3.MaterialTheme.typography.labelSmall,
        color = androidx.compose.ui.graphics.Color(0xFF2E9D4F),
        maxLines = 1,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier = androidx.compose.ui.Modifier.padding(start = 12.dp, bottom = 2.dp),
    )
}
