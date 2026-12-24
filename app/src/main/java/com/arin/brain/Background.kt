package com.arin.brain

import android.app.*
import android.app.admin.DeviceAdminReceiver
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.*
import android.content.pm.ServiceInfo
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.arin.ArinApp
import com.arin.MainActivity
import com.arin.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** Keeps the harnesses going with the screen off, and shows what they do. Android may pause anything that has no such notice. */
class BrainService : Service() {
    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val n = note()
        runCatching { if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, n) }.onFailure { stopSelf(); return START_NOT_STICKY }
        if (held.isEmpty()) { stopForeground(STOP_FOREGROUND_REMOVE); lock(false); stopSelf(id); return START_NOT_STICKY }
        lock(true)
        return START_NOT_STICKY
    }
    override fun onDestroy() { lock(false); super.onDestroy() }

    private var wake: android.os.PowerManager.WakeLock? = null
    private fun lock(on: Boolean) {
        if (on && wake?.isHeld != true) wake = (getSystemService(POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Arin:brain").apply { setReferenceCounted(false); acquire(6 * 60 * 60 * 1000L) }
        if (!on) runCatching { if (wake?.isHeld == true) wake?.release() }
    }

    companion object {
        private const val ID = 415; private const val CHANNEL = "brain"; private const val ALERTS = "brain-alerts"
        private val held = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        private val c get() = Prefs.app
        private val nm get() = c.getSystemService(NotificationManager::class.java)
        private fun channels() { nm.createNotificationChannel(NotificationChannel(CHANNEL, "Harnesses at work", NotificationManager.IMPORTANCE_LOW)); nm.createNotificationChannel(NotificationChannel(ALERTS, "Arin needs you, or is done", NotificationManager.IMPORTANCE_HIGH)) }

        fun hold(key: String) { held += key; start() }
        fun release(key: String) { held -= key; if (held.isEmpty()) runCatching { c.startService(Intent(c, BrainService::class.java)) }.onFailure { c.stopService(Intent(c, BrainService::class.java)) } else show() }
        private fun start() { runCatching { c.startForegroundService(Intent(c, BrainService::class.java)) } }
        /** Draws the notice again after something changed. */
        fun show() { if (held.isNotEmpty()) runCatching { nm.notify(ID, note()) } }

        private fun note(): Notification {
            channels()
            val work = Talk.working; val chat = work.firstOrNull(); val m = chat?.last
            val rows = m?.lanes?.filter { it.state == "working" }?.map { it.who.ifBlank { Hands.name(it.hand) } + ": " + it.note }.orEmpty()
            val b = NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_notify).setOngoing(true).setSilent(true).setOnlyAlertOnce(true)
                .setContentTitle(when { chat != null -> chat.title; Hands.installing.isNotEmpty() -> "Installing ${Hands.name(Hands.installing)}"; else -> "Arin is working" })
                .setContentText(when { chat?.waiting != null -> "Waiting for your answer"; rows.isNotEmpty() -> rows.first(); Hands.log.isNotEmpty() -> Hands.log; else -> chat?.label ?: "It keeps going in the background" })
                .setContentIntent(door("chat", chat?.id.orEmpty()))
            if (rows.size > 1) b.setStyle(NotificationCompat.BigTextStyle().bigText(rows.joinToString("\n")))
            if (chat != null) { b.addAction(0, "Stop", button("stop", chat.id, "")); b.setUsesChronometer(true).setWhen(chat.since) }
            return b.build()
        }

        /** The pending "open this page" of a notice, a widget or an icon. */
        fun door(what: String, arg: String): PendingIntent = PendingIntent.getActivity(c, (what + arg).hashCode(), DoorActivity.intent(what, arg), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        private fun button(what: String, chat: String, id: String, a: String = "", write: Boolean = false): PendingIntent =
            PendingIntent.getBroadcast(c, (what + chat + id + a).hashCode(), Intent(c, BrainButtons::class.java).setAction(what).putExtra("chat", chat).putExtra("id", id).putExtra("a", a), PendingIntent.FLAG_UPDATE_CURRENT or if (write && Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else if (write) 0 else PendingIntent.FLAG_IMMUTABLE)

        /** A question while Arin is not on the screen: it can be answered from the notice. */
        fun askOutside(chat: Chat, q: Quest) {
            if (ArinApp.inForeground) return
            channels()
            val b = NotificationCompat.Builder(c, ALERTS).setSmallIcon(R.drawable.ic_notify).setContentTitle(if (q.kind == "command") q.wish() else q.title).setContentText(if (q.kind == "command") q.title else chat.title).setStyle(NotificationCompat.BigTextStyle().bigText((if (q.kind == "command") q.title else q.body.ifBlank { chat.title }).take(900))).setAutoCancel(true).setContentIntent(door("chat", chat.id))
            when (q.kind) {
                "command" -> { b.addAction(0, "Allow once", button("yes", chat.id, q.id, "yes")); b.addAction(0, "Always", button("yes", chat.id, q.id, "always")); b.addAction(0, "Don't", button("yes", chat.id, q.id, "no")) }
                "apply" -> { b.addAction(0, "Use it", button("yes", chat.id, q.id, q.options.firstOrNull() ?: "yes")); b.addAction(0, "Don't", button("yes", chat.id, q.id, "no")) }
                else -> { q.options.take(2).forEach { b.addAction(0, it.take(24), button("yes", chat.id, q.id, it)) }; b.addAction(NotificationCompat.Action.Builder(0, "Write", button("write", chat.id, q.id, write = true)).addRemoteInput(RemoteInput.Builder("words").setLabel("Your answer").build()).build()) }
            }
            runCatching { nm.notify(q.id.hashCode(), b.build()) }
        }
        fun gone(id: Int) = nm.cancel(id)

        fun finished(chat: Chat, m: Msg) {
            if (ArinApp.inForeground || m.state == "stopped") return
            alert(chat.id.hashCode(), chat.title, Ending.short(m.full).take(600).ifBlank { "Finished" }, "chat", chat.id)
        }
        fun alert(id: Int, title: String, text: String, what: String = "chat", arg: String = "") {
            channels()
            runCatching { nm.notify(id, NotificationCompat.Builder(c, ALERTS).setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(text.lineSequence().first()).setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(door(what, arg)).build()) }
        }
    }
}

/** The buttons on Arin's notices. */
class BrainButtons : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Talk.load()
        val chat = Talk.find(i.getStringExtra("chat").orEmpty()) ?: return
        val q = chat.last?.quests?.firstOrNull { it.id == i.getStringExtra("id") }
        when (i.action) {
            "stop" -> Talk.stop(chat)
            "yes" -> q?.let { Talk.answer(chat, it, i.getStringExtra("a").orEmpty()) }
            "write" -> q?.let { Talk.answer(chat, it, "note", RemoteInput.getResultsFromIntent(i)?.getCharSequence("words")?.toString().orEmpty()) }
        }
        q?.let { BrainService.gone(it.id.hashCode()) }
    }
}

/** The door from outside: a pinned chat, a mini app, a script, a widget row or a notice. It opens the right page and closes itself. */
class DoorActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val what = intent.getStringExtra("what").orEmpty(); val arg = intent.getStringExtra("arg").orEmpty()
        when (what) {
            "mini" -> MiniApps.open(this, arg)
            "script" -> Scripts.run(arg)
            else -> startActivity(Intent(this, MainActivity::class.java).setAction(OPEN).putExtra("what", what).putExtra("arg", arg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }
    companion object {
        const val OPEN = "com.arin.brain.OPEN"
        fun intent(what: String, arg: String) = Intent(Prefs.app, DoorActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra("what", what).putExtra("arg", arg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        /** Called when the main window got the door's words. */
        fun open(i: Intent) {
            Talk.load(); val arg = i.getStringExtra("arg").orEmpty()
            when (val w = i.getStringExtra("what").orEmpty()) { "chat" -> Talk.find(arg)?.let { Talk.show(it) } ?: Nav.go("chat"); "new" -> { Talk.new(""); Nav.go("chat") }; "" -> {}; else -> Nav.go(w, arg) }
        }
    }
}

/** Icons on the home screen and in the long-press menu of Arin's own icon. */
object Pins {
    private val c get() = Prefs.app
    /** A round picture: a drawn icon on a colour. */
    fun picture(path: String, color: Int, letter: String = ""): Bitmap {
        val s = 192; val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888); val k = Canvas(b)
        k.drawColor(color)
        val fg = if (androidx.core.graphics.ColorUtils.calculateLuminance(color) > .4) 0xFF10151C.toInt() else 0xFFFFFFFF.toInt()
        if (letter.isNotEmpty()) k.drawText(letter, s / 2f, s / 2f + 30, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = fg; textSize = 84f; textAlign = Paint.Align.CENTER; isFakeBoldText = true })
        else { val p = android.graphics.Path(androidx.core.graphics.PathParser.createPathFromPathData(path)); p.transform(android.graphics.Matrix().apply { postScale(4f, 4f); postTranslate(48f, 48f) }); k.drawPath(p, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = fg; style = Paint.Style.STROKE; strokeWidth = 9f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }) }
        return b
    }
    fun pin(id: String, name: String, what: String, arg: String, pic: Bitmap) {
        val sm = c.getSystemService(ShortcutManager::class.java)
        if (sm?.isRequestPinShortcutSupported != true) { Nav.say("Your home screen doesn't take new icons from apps"); return }
        runCatching { sm.requestPinShortcut(ShortcutInfo.Builder(c, id).setShortLabel(name.take(24)).setIcon(Icon.createWithAdaptiveBitmap(pic)).setIntent(DoorActivity.intent(what, arg)).build(), null) }.onFailure { Nav.say("The icon could not be added") }
    }
    /** Hold Arin's icon: new chat, terminal, notes, scripts. */
    fun menu() = runCatching {
        val sm = c.getSystemService(ShortcutManager::class.java) ?: return@runCatching
        fun s(id: String, name: String, what: String, d: String, color: Long) = ShortcutInfo.Builder(c, "menu-$id").setShortLabel(name).setIcon(Icon.createWithAdaptiveBitmap(picture(d, color.toInt()))).setIntent(DoorActivity.intent(what, "")).build()
        sm.dynamicShortcuts = listOf(s("new", "New chat", "new", Ico.edit, 0xFF14524E), s("term", "Terminal", "term", Ico.term, 0xFF1C222B), s("notes", "Notes", "notes", Ico.note, 0xFF7A5A1C), s("mini", "Mini apps", "mini-apps", Ico.mini, 0xFF3A3069))
    }
}

/** Quick Settings tile: a new chat from anywhere. */
class ChatTile : TileService() {
    override fun onClick() {
        super.onClick()
        val i = DoorActivity.intent("new", "")
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 7, i, PendingIntent.FLAG_IMMUTABLE)) else @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") startActivityAndCollapse(i)
    }
}

/** Home-screen widget: ask, the newest chats and three scripts. */
class ChatsWidget : AppWidgetProvider() {
    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) { Talk.load(); ids.forEach { m.updateAppWidget(it, draw(c)) } }
    companion object {
        fun refresh() { val c = Prefs.app; runCatching { val m = AppWidgetManager.getInstance(c); val ids = m.getAppWidgetIds(ComponentName(c, ChatsWidget::class.java)); if (ids.isNotEmpty()) ids.forEach { m.updateAppWidget(it, draw(c)) } } }
        internal fun draw(c: Context) = RemoteViews(c.packageName, R.layout.brain_widget).apply {
            val p = Themes.find(Prefs.theme)
            setOnClickPendingIntent(R.id.brain_new, BrainService.door("new", ""))
            val chats = Talk.chats.filter { !it.archived }.take(3)
            listOf(R.id.brain_r1, R.id.brain_r2, R.id.brain_r3).forEachIndexed { i, v -> val x = chats.getOrNull(i); setTextViewText(v, x?.let { (if (it.busy) "● " else "") + it.title }.orEmpty()); if (x != null) setOnClickPendingIntent(v, BrainService.door("chat", x.id)) }
            val sc = Scripts.all().take(3)
            listOf(R.id.brain_s1, R.id.brain_s2, R.id.brain_s3).forEachIndexed { i, v -> val x = sc.getOrNull(i); setTextViewText(v, x?.name ?: listOf("Terminal", "Notes", "Files")[i]); setOnClickPendingIntent(v, if (x != null) BrainService.door("script", x.id) else BrainService.door(listOf("term", "notes", "files")[i], "")); setTextColor(v, androidx.core.graphics.ColorUtils.setAlphaComponent(android.graphics.Color.parseColor(p.accent.css()), 255)) }
        }
    }
}

/** Work at set times: a team's routine, a script, a reminder of a mini app or a note. */
class Timers : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == Intent.ACTION_BOOT_COMPLETED || i.action == Intent.ACTION_MY_PACKAGE_REPLACED) return rearm()
        val t = all().firstOrNull { it.optString("id") == i.getStringExtra("id") } ?: return
        when (t.optString("kind")) {
            "team" -> { val team = Teams.find(t.optString("arg")); Talk.quick(t.optString("text"), "team", (team?.name ?: "Team") + ": " + t.optString("text").take(30), team?.project.orEmpty(), t.optString("arg")) }
            "ask" -> Talk.quick(t.optString("text"))
            "script" -> Scripts.run(t.optString("arg"))
            else -> BrainService.alert(t.optString("id").hashCode(), t.optString("title", "Reminder"), t.optString("text"), t.optString("what", "notes"), t.optString("arg"))
        }
        if (t.optString("repeat", "none") == "none") remove(t.optString("id")) else { t.put("at", next(t.optLong("at"), t.optString("repeat"))); save(all().map { if (it.optString("id") == t.optString("id")) t else it }); arm(t) }
    }
    companion object {
        private val c get() = Prefs.app
        fun all(): List<JSONObject> = runCatching { JSONArray(Prefs.raw("timers").ifBlank { "[]" }).objects() }.getOrDefault(emptyList())
        private fun save(l: List<JSONObject>) = Prefs.raw("timers", jarr(l).toString())
        fun next(at: Long, repeat: String): Long {
            val k = Calendar.getInstance().apply { timeInMillis = at }
            do { when (repeat) { "hourly" -> k.add(Calendar.HOUR, 1); "weekly" -> k.add(Calendar.DAY_OF_YEAR, 7); "weekdays" -> do k.add(Calendar.DAY_OF_YEAR, 1) while (k.get(Calendar.DAY_OF_WEEK) in setOf(Calendar.SATURDAY, Calendar.SUNDAY)); else -> k.add(Calendar.DAY_OF_YEAR, 1) } } while (k.timeInMillis <= System.currentTimeMillis())
            return k.timeInMillis
        }
        fun set(kind: String, at: Long, repeat: String, text: String, arg: String = "", title: String = "", what: String = "notes"): String {
            val t = json("id" to java.util.UUID.randomUUID().toString().take(8), "kind" to kind, "at" to at, "repeat" to repeat, "text" to text, "arg" to arg, "title" to title, "what" to what)
            save(all() + t); arm(t); return t.optString("id")
        }
        fun remove(id: String) { all().firstOrNull { it.optString("id") == id }?.let { alarms().cancel(pend(it)) }; save(all().filter { it.optString("id") != id }) }
        private fun alarms() = c.getSystemService(AlarmManager::class.java)
        private fun pend(t: JSONObject) = PendingIntent.getBroadcast(c, t.optString("id").hashCode(), Intent(c, Timers::class.java).putExtra("id", t.optString("id")), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun arm(t: JSONObject) { val at = maxOf(t.optLong("at"), System.currentTimeMillis() + 1000); runCatching { if (Build.VERSION.SDK_INT < 31 || alarms().canScheduleExactAlarms()) alarms().setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pend(t)) else alarms().setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pend(t)) } }
        /** After an update or a restart of the phone all of them are set again. */
        fun rearm() = all().forEach(::arm)
    }
}

/** Uninstall protection. Off until the owner switches it on, and the owner can switch it off at any time. */
class KeepArin : DeviceAdminReceiver() {
    override fun onDisableRequested(c: Context, i: Intent): CharSequence = "Arin can be uninstalled again after this."
    companion object {
        private val me get() = ComponentName(Prefs.app, KeepArin::class.java)
        private val dpm get() = Prefs.app.getSystemService(android.app.admin.DevicePolicyManager::class.java)
        fun on() = runCatching { dpm.isAdminActive(me) }.getOrDefault(false)
        fun set(on: Boolean) { if (on) Nav.open(Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, me).putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Android then asks before Arin can be uninstalled. Arin takes no other rights, and you can switch this off at any time.")) else dpm.removeActiveAdmin(me) }
    }
}

/** One-tap scripts: a name, a command, and an icon if the owner wants one. */
object Scripts {
    class Script(val id: String, val name: String, val cmd: String, val cwd: String, val show: Boolean) { fun json() = json("id" to id, "name" to name, "cmd" to cmd, "cwd" to cwd, "show" to show) }
    fun all(): List<Script> = runCatching { JSONArray(Prefs.raw("scripts").ifBlank { "[]" }).objects().map { Script(it.optString("id"), it.optString("name"), it.optString("cmd"), it.optString("cwd", "/root"), it.optBoolean("show")) } }.getOrDefault(emptyList())
    fun save(l: List<Script>) { Prefs.raw("scripts", jarr(l.map { it.json() }).toString()); ChatsWidget.refresh() }
    /** Runs it. With "show" it opens in the terminal, else it works quietly and its last lines come as a notice. */
    fun run(id: String) {
        val s = all().firstOrNull { it.id == id } ?: return
        if (s.show) { Terms.wanted = s.cmd to s.cwd; Prefs.app.startActivity(Intent(Prefs.app, MainActivity::class.java).setAction(DoorActivity.OPEN).putExtra("what", "term").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)); return }
        bg.launch(Dispatchers.IO) {
            BrainService.hold("script-$id")
            val r = runCatching { Engine.sh(s.cmd, s.cwd, 3600) }.getOrElse { 1 to (it.message ?: "") }
            BrainService.alert(id.hashCode(), s.name + if (r.first == 0) " is done" else " stopped with ${r.first}", r.second.trim().lines().takeLast(8).joinToString("\n").ifBlank { "No output" }, "term")
            BrainService.release("script-$id")
        }
    }
}
