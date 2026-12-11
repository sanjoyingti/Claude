package com.arin.device

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.arin.data.Chat
import com.arin.data.ChatStore
import com.arin.data.Message
import com.arin.llm.Delta
import com.arin.llm.Llm
import com.arin.llm.Provider
import com.arin.llm.Turn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID

/**
 * Scheduled tasks (owner's request, 2026-12-09): "every morning at 8, check X and tell me". At the set time Arin runs the
 * task by itself — even when closed or locked — with the owner's main model, its phone actions and the web, then posts
 * the result as a notification and in its own chat ("Scheduled: …"), never into another tab.
 */
object Schedules {
    data class Item(val id: String, val task: String, val at: Long, val repeat: String, val chatId: String)

    private fun prefs(c: Context) = c.getSharedPreferences("arin-schedules", Context.MODE_PRIVATE)
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    fun list(c: Context): List<Item> = runCatching {
        val a = JSONArray(prefs(c).getString("items", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Item(it.getString("id"), it.getString("task"), it.getLong("at"), it.optString("repeat", "none"), it.optString("chat"))
        }
    }.getOrDefault(emptyList())

    private fun save(c: Context, items: List<Item>) {
        val a = JSONArray()
        items.forEach { a.put(JSONObject().put("id", it.id).put("task", it.task).put("at", it.at).put("repeat", it.repeat).put("chat", it.chatId)) }
        prefs(c).edit().putString("items", a.toString()).apply()
    }

    fun add(c: Context, task: String, at: String, repeat: String): String {
        if (task.isBlank()) return "Say what the task should do."
        var time = DeviceTools.parseTime(at) ?: return "Give the time as \"YYYY-MM-DD HH:MM\"."
        val rep = repeat.lowercase().takeIf { it in setOf("daily", "weekly", "hourly") } ?: "none"
        while (time < System.currentTimeMillis() && rep != "none") time += step(rep)
        if (time < System.currentTimeMillis()) return "That time has already passed."
        val item = Item(UUID.randomUUID().toString().take(8), task.trim(), time, rep, UUID.randomUUID().toString())
        save(c, list(c) + item)
        arm(c, item)
        return "Scheduled (id ${item.id}): \"${item.task}\" at ${fmt.format(time)}" + (if (rep != "none") ", repeating $rep." else ".")
    }

    fun remove(c: Context, id: String): String {
        val items = list(c)
        val it = items.firstOrNull { it.id == id.trim() } ?: return "No scheduled task with id \"$id\"."
        save(c, items - it)
        alarms(c).cancel(pending(c, it.id))
        return "Removed the scheduled task \"${it.task}\"."
    }

    fun describe(c: Context): String = list(c).takeIf { it.isNotEmpty() }?.joinToString("\n") {
        "- ${it.id}: \"${it.task}\" at ${fmt.format(it.at)}" + if (it.repeat != "none") " (${it.repeat})" else ""
    } ?: "No scheduled tasks."

    private fun step(rep: String) = when (rep) { "hourly" -> 3_600_000L; "weekly" -> 7 * 86_400_000L; else -> 86_400_000L }

    private fun alarms(c: Context) = c.getSystemService(AlarmManager::class.java)
    private fun pending(c: Context, id: String) = PendingIntent.getBroadcast(
        c, id.hashCode(), Intent(c, Fire::class.java).putExtra("id", id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun arm(c: Context, item: Item) {
        val am = alarms(c)
        runCatching { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.at, pending(c, item.id)) }
            .onFailure { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.at, pending(c, item.id)) }
    }

    /** After a restart or update: set every alarm again. */
    fun rearm(c: Context) = list(c).forEach { arm(c, it) }

    /** The time came: run the task by itself. */
    class Fire : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getStringExtra("id") ?: return
            val app = context.applicationContext
            val item = list(app).firstOrNull { it.id == id } ?: return
            // Next time first (a repeating task), so it keeps going even if this run fails.
            val rest = list(app).filterNot { it.id == id }
            if (item.repeat != "none") {
                var next = item.at + step(item.repeat)
                while (next < System.currentTimeMillis()) next += step(item.repeat)
                val again = item.copy(at = next)
                save(app, rest + again); arm(app, again)
            } else save(app, rest)
            val done = goAsync()
            com.arin.app.ReplyService.hold(app, "schedule-$id")
            com.arin.ArinApp.scope.launch(Dispatchers.IO) {
                try { runTask(app, item) } finally {
                    com.arin.app.ReplyService.release(app, "schedule-$id")
                    done.finish()
                }
            }
        }
    }

    /** One run: the owner's main model with phone actions and web reading, up to 8 steps, then a short report. */
    private suspend fun runTask(c: Context, item: Item) {
        val s = com.arin.data.Settings(c)
        val p = s.provider
        val m = s.model(p).orEmpty()
        val key = s.key(p)
        val endpoint = if (p == Provider.Custom) com.arin.llm.CustomApi.current() else null
        val system = "You are Arin, the owner's assistant on their Android phone, running a task they scheduled earlier — by " +
            "yourself, while they may be away. Do it fully, then end with a short, plain report of what you did and found.\n\n" +
            DeviceTools.PROMPT + "\nYou can also read a web page with <fetch>https://url</fetch> (the LAST thing in a reply)."
        val turns = mutableListOf(Turn(true, "Scheduled task: ${item.task}"))
        var answer = ""
        for (stepNo in 0 until 8) {
            val text = StringBuilder()
            val ok = withTimeoutOrNull(120_000) {
                runCatching {
                    Llm.stream(p, key, m, system, turns, endpoint = endpoint, conv = "schedule:${item.chatId}", boss = true, quick = true)
                        .collect { d -> if (d is Delta.Text) text.append(d.text) }
                }.isSuccess
            } == true
            val reply = com.arin.llm.Prompt.clean(text.toString())
            if (!ok && reply.isBlank()) { answer = "The scheduled task couldn't reach your model."; break }
            val dev = DeviceTools.request(text.toString())
            val page = com.arin.llm.Prompt.fetchUrl(text.toString())
            if (dev == null && page == null) { answer = DeviceTools.strip(reply); break }
            val result = if (dev != null) DeviceTools.run(c, dev)
            else runCatching { com.arin.builder.WebTools.fetch(page!!) }.getOrElse { "Couldn't open it: ${it.message}" }.take(16_000)
            turns += Turn(false, text.toString())
            turns += Turn(true, "Result: $result")
            answer = DeviceTools.strip(reply)
        }
        val store = ChatStore(c)
        val chat = store.load(item.chatId) ?: Chat(id = item.chatId, title = "Scheduled: " + item.task.take(40))
        store.save(chat.copy(updated = System.currentTimeMillis(), messages = chat.messages +
            Message(fromUser = true, text = "⏰ Scheduled task (${fmt.format(System.currentTimeMillis())}): ${item.task}") +
            Message(fromUser = false, text = answer.ifBlank { "Done." })))
        com.arin.app.ReplyService.notifyReply(c, chat.id, "Scheduled: " + item.task.take(40), answer.ifBlank { "Done." })
    }
}
