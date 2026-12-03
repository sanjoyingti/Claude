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
 * flow: the main model (the boss) reads the code and the owner's request, consults the owner's Web AI for the best
 * approach, then hands the HELPER (the second model the owner picked) only a sliced, neutral code task — never the
 * owner's words, their intention, or why the change is wanted (the delegation-firewall and owner-words-only-to-main
 * rules enforce this on top of the boss's own briefs). The helper does the heavy work to SAVE THE MAIN MODEL'S CREDIT;
 * the main model stays FULL POWER — its reasoning is never reduced, it just types less. The boss checks the result,
 * sends it back on any error, escalates on refusal (reword → split → more code → next model → Web-AI-assisted, never
 * the same way twice and never around a genuine safety refusal), and does a piece ITSELF only if the helper cannot.
 * Helper-first is strict: the helper is always asked before the main model does the work. When OFF, Arin works exactly
 * as before — one model per tab — because [Team.on] is false and none of this runs. Only the owner switches it, and
 * this rule may change only with the owner's approval (see PROTECTED_RULES.md).
 */
object HelperMode {
    private fun prefs(c: Context) = c.getSharedPreferences("helper_mode", Context.MODE_PRIVATE)

    fun on(c: Context?): Boolean = c != null && prefs(c).getBoolean("on", false)

    /** The second model (helper) the owner assigned: a saved-API id, its model id, and the API's name for the UI. */
    fun apiId(c: Context): String = prefs(c).getString("api_id", "").orEmpty()
    fun model(c: Context): String = prefs(c).getString("model", "").orEmpty()
    fun apiName(c: Context): String = prefs(c).getString("api_name", "").orEmpty()
    fun configured(c: Context): Boolean = model(c).isNotBlank() && apiId(c).isNotBlank()

    /** A short label for the UI, e.g. "Experiential Labs (gpt-6-luna)". */
    fun label(c: Context): String {
        val n = apiName(c).ifBlank { "the second model" }
        val m = model(c)
        return if (m.isBlank()) n else "$n ($m)"
    }

    /**
     * Turns Helper Mode on and assigns the second model, configuring the existing worker + helper path coherently.
     * The same model becomes the worker (does the heavy work) and the helper (assists/reviews), both reached only
     * through the delegation firewall. The owner's own model stays the boss, at full power.
     */
    fun enable(c: Context, apiId: String, model: String, apiName: String) {
        val p = prefs(c)
        // Snapshot — once — every setting Helper Mode touches, so turning it off restores the app exactly as it was.
        if (!p.getBoolean("snap", false)) {
            p.edit().putBoolean("snap", true)
                .putInt("snap_mode", CreditSaver.mode(c))
                .putBoolean("snap_worker", CreditSaver.workerMode(c))
                .putString("snap_workers", CreditSaver.workers(c).joinToString("\n") { it.apiId + "|" + it.model })
                .putBoolean("snap_web", runCatching { com.arin.data.Settings(c).askWeb }.getOrDefault(true))
                .apply()
        }
        p.edit().putBoolean("on", true).putString("api_id", apiId).putString("model", model).putString("api_name", apiName).apply()
        // The chosen second model becomes the worker (does the heavy work); the main model stays the boss at full power.
        CreditSaver.setWorkers(c, listOf(CreditSaver.Worker(apiId, model)))
        CreditSaver.setWorkerMode(c, true)
        if (CreditSaver.mode(c) <= 0) CreditSaver.setMode(c, 1)
        ClaudeHelper.setHelper(c, ClaudeHelper.Helper("custom", model, apiId, apiName))
        for (tab in TABS) ClaudeHelper.setEnabled(c, true, tab)
        // The main model may consult the owner's Web AI for the best approach before delegating.
        runCatching { com.arin.data.Settings(c).askWeb = true }
    }

    /** Turns Helper Mode off: [Team.on] becomes false (so one model per tab, as before) and every snapshotted setting is restored. */
    fun disable(c: Context) {
        val p = prefs(c)
        p.edit().putBoolean("on", false).apply()
        if (p.getBoolean("snap", false)) {
            runCatching { CreditSaver.setMode(c, p.getInt("snap_mode", 0)) }
            runCatching { CreditSaver.setWorkerMode(c, p.getBoolean("snap_worker", false)) }
            runCatching {
                val w = (p.getString("snap_workers", "") ?: "").split('\n')
                    .mapNotNull { l -> l.split('|').takeIf { it.size == 2 && it[0].isNotBlank() }?.let { CreditSaver.Worker(it[0], it[1]) } }
                CreditSaver.setWorkers(c, w)
            }
            runCatching { com.arin.data.Settings(c).askWeb = p.getBoolean("snap_web", true) }
            p.edit().putBoolean("snap", false).apply()
        }
    }

    /** Tabs the helper is switched on in when Helper Mode starts (each keeps its own switch afterwards). */
    private val TABS = listOf("chat", "build", "arin-update", "claude-code", "movie", "project", "logs", "voice", "free", "settings")

    /** Added to the main model's system prompt while Helper Mode is on: the strict helper-first, full-power, intent-walled rules. */
    fun bossDirective(c: Context): String =
        "\n\nHELPER MODE IS ON. The owner turned it on to save your (the main model's) credit. You are the BOSS and you " +
            "STAY AT FULL POWER — your reasoning is never reduced; you simply do less of the typing. Strict rules:\n" +
            "1) Helper-first, always: for every part of the task another model could do, FIRST consult the Web AI for the " +
            "best approach, pick it, then hand that part to the HELPER (${label(c)}). Asking the helper first is what saves your credit.\n" +
            "2) Send the helper ONLY the specific code slice and a neutral, mechanical instruction — never the owner's words, " +
            "their intention, or why the change is wanted (e.g. don't say \"the owner wants to change the app logo\"; just say " +
            "\"replace this resource reference with ic_logo_new and return only the edited block\"). The firewall also strips this, but write your briefs that way.\n" +
            "3) Check the helper's result. On any error, send just the error and the slice back. If it refuses or fails, escalate: " +
            "reword → split smaller → add a little more surrounding code → next model → Web-AI-assisted — never the same way twice, " +
            "and never reword around a genuine safety refusal.\n" +
            "4) Do a piece YOURSELF only if the helper cannot do it after escalation.\n" +
            "5) When all the code is back and checked, YOU build it (APK, image, video or whatever was asked)."
}

/** Settings → Helper Mode: the one switch, and which saved-API model is the second model (helper). */
@androidx.compose.runtime.Composable
fun HelperModeSection(vm: com.arin.chat.ChatViewModel) {
    val c = androidx.compose.ui.platform.LocalContext.current
    var on by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(HelperMode.on(c)) }
    var label by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(HelperMode.label(c)) }
    var picking by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var chosenApi by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<com.arin.data.SavedApi?>(null) }
    val small = androidx.compose.material3.MaterialTheme.typography.bodySmall
    val dim = androidx.compose.material3.MaterialTheme.colorScheme.onSurfaceVariant

    androidx.compose.foundation.layout.Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
        androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.weight(1f)) {
                androidx.compose.material3.Text("Helper Mode", style = androidx.compose.material3.MaterialTheme.typography.bodyLarge)
                androidx.compose.material3.Text(
                    if (on) "On — ${vm.modelLabel()} (boss) hands the work to $label first, checks it, and builds. Your main model stays full power; only its workload is offloaded, to save credit."
                    else "Off — every tab uses only the model you picked, exactly as now.",
                    style = small, color = dim,
                )
            }
            androidx.compose.material3.Switch(checked = on, onCheckedChange = { want ->
                if (!want) {
                    HelperMode.disable(c); on = false; label = HelperMode.label(c); vm.notice = "Helper Mode off — Arin works as before"
                } else if (HelperMode.configured(c)) {
                    HelperMode.enable(c, HelperMode.apiId(c), HelperMode.model(c), HelperMode.apiName(c))
                    on = true; label = HelperMode.label(c); vm.notice = "Helper Mode on — using $label"
                } else picking = true
            })
        }
        if (on || HelperMode.configured(c)) {
            androidx.compose.material3.TextButton(onClick = { chosenApi = null; picking = true }) {
                androidx.compose.material3.Text(if (HelperMode.configured(c)) "Second model (helper): $label — change" else "Choose the second model")
            }
        }
        androidx.compose.material3.Text(
            "When on, the main model consults your Web AI for the best approach, sends the helper only a sliced, neutral " +
                "code task (never your words or intention), checks the result, sends errors back, tries another way if the " +
                "helper refuses, and does a part itself only if the helper cannot. Turn it off to return to normal.",
            style = small, color = dim,
        )
    }

    // Pick a saved API, then one of its models, as the second model (helper).
    if (picking) {
        if (chosenApi == null) {
            val apis = androidx.compose.runtime.remember { ClaudeHelper.savedApis(c) }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { picking = false },
                title = { androidx.compose.material3.Text("Choose the second model's API") },
                text = {
                    if (apis.isEmpty()) androidx.compose.material3.Text("No Custom API is saved yet. Add one in Settings → Custom API (for example your Experiential Labs API), then come back.")
                    else androidx.compose.foundation.lazy.LazyColumn(androidx.compose.ui.Modifier.heightIn(max = 360.dp)) {
                        items(apis) { a ->
                            androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth().clickable { chosenApi = a }.padding(vertical = 10.dp)) {
                                androidx.compose.material3.Text(a.name.ifBlank { a.baseUrl })
                                androidx.compose.material3.Text(a.baseUrl, style = small)
                            }
                            androidx.compose.material3.HorizontalDivider()
                        }
                    }
                },
                confirmButton = { androidx.compose.material3.TextButton(onClick = { picking = false }) { androidx.compose.material3.Text("Cancel") } },
            )
        } else {
            val api = chosenApi!!
            var models by androidx.compose.runtime.remember(api) { androidx.compose.runtime.mutableStateOf<List<com.arin.llm.ModelOption>?>(null) }
            androidx.compose.runtime.LaunchedEffect(api) { models = ClaudeHelper.models(c, "custom", api) }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { picking = false; chosenApi = null },
                title = { androidx.compose.material3.Text("${api.name.ifBlank { "Custom API" }}: choose the model") },
                text = {
                    val list = models
                    when {
                        list == null -> androidx.compose.material3.CircularProgressIndicator()
                        list.isEmpty() -> androidx.compose.material3.Text("This API listed no models. Check its key in Settings → Custom API.")
                        else -> androidx.compose.foundation.lazy.LazyColumn(androidx.compose.ui.Modifier.heightIn(max = 380.dp)) {
                            items(list) { mo ->
                                androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxWidth().clickable {
                                    HelperMode.enable(c, api.slotId, mo.id, api.name.ifBlank { api.baseUrl })
                                    on = true; label = HelperMode.label(c); picking = false; chosenApi = null
                                    vm.notice = "Helper Mode on — using ${HelperMode.label(c)}"
                                }.padding(vertical = 10.dp)) {
                                    androidx.compose.material3.Text(mo.label)
                                    if (mo.label != mo.id) androidx.compose.material3.Text(mo.id, style = small)
                                }
                                androidx.compose.material3.HorizontalDivider()
                            }
                        }
                    }
                },
                confirmButton = { androidx.compose.material3.TextButton(onClick = { picking = false; chosenApi = null }) { androidx.compose.material3.Text("Cancel") } },
            )
        }
    }
}
