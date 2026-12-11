package com.arin.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.LocationManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Phone actions and screen control for the model (owner's request, 2026-12-09), in chat and in voice mode:
 * <device>{"action": "...", ...}</device> as the last thing in a reply; Arin does it and sends back the result.
 */
object DeviceTools {
    private val tag = Regex("""<device>\s*(\{[\s\S]*?\})\s*</device>""")

    /** The JSON of a device step in [reply], or null. */
    fun request(reply: String): JSONObject? = tag.find(reply)?.groupValues?.get(1)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** Takes device steps out of text that is shown or spoken. */
    fun strip(text: String): String = text.replace(tag, "").trim()

    fun label(j: JSONObject): String = when (j.optString("action")) {
        "alarm" -> "Setting an alarm"
        "timer" -> "Starting a timer"
        "calendar_add" -> "Adding to your calendar"
        "calendar_list" -> "Checking your calendar"
        "location" -> "Finding where you are"
        "contacts" -> "Looking in your contacts"
        "call" -> "Calling"
        "sms" -> "Sending a text"
        "whatsapp" -> "Opening WhatsApp"
        "open_app" -> "Opening ${j.optString("name")}"
        "open_url" -> "Opening a link"
        "screen_read" -> "Reading the screen"
        "tap" -> "Tapping ${j.optString("target")}"
        "type" -> "Typing"
        "scroll" -> "Scrolling"
        "press" -> "Pressing ${j.optString("button")}"
        "unlock" -> "Asking you to unlock"
        "schedule_add", "schedule_list", "schedule_remove" -> "Updating scheduled tasks"
        else -> "Using the phone"
    }

    /** What the model is told it can do. */
    val PROMPT: String = """
PHONE ACTIONS (you are running on the owner's Android phone and may act on it when they ask): write ONE
<device>{"action":"…", …}</device> as the LAST thing in a reply; Arin does it and sends you the result, then continue.
Actions (JSON fields):
- alarm: {"action":"alarm","hour":6,"minute":30,"label":"Gym"} (24-hour clock)
- timer: {"action":"timer","seconds":600,"label":"Tea"}
- calendar_add: {"action":"calendar_add","title":"…","start":"2026-12-10 15:00","minutes":60,"location":"…","notes":"…"}
- calendar_list: {"action":"calendar_list","from":"2026-12-10","to":"2026-12-11"}
- location: {"action":"location"} (where the phone is now)
- contacts: {"action":"contacts","name":"Mom"} (numbers)
- call: {"action":"call","to":"Mom or +91…"}
- sms: {"action":"sms","to":"name or number","text":"…"}
- whatsapp: {"action":"whatsapp","to":"name or number with country code","text":"…"} (opens the chat with the text typed; then
  use screen actions to tap Send)
- open_app: {"action":"open_app","name":"YouTube"}; open_url: {"action":"open_url","url":"https://…"}
- Screen control (needs "Arin screen control" turned on): screen_read {"action":"screen_read"} lists what's on screen,
  numbered; tap {"action":"tap","target":"Send or 7 or 540,1200"}; type {"action":"type","text":"…","into":"optional box"};
  scroll {"action":"scroll","direction":"down|up"}; press {"action":"press","button":"back|home|recents|notifications"}.
  To do something in another app: open_app, then screen_read, then tap/type step by step, reading the screen again after
  each step to check it worked.
- Gmail, Google Drive and any other app: open_app it ("Gmail", "Drive"), then screen_read / tap / type / scroll to read
  mail, search, open or share files — like the owner would.
- unlock: {"action":"unlock"} asks the owner to unlock the phone (fingerprint/face/PIN) when a task needs another app's
  screen while the phone is locked.
- Scheduled tasks (run later by themselves, even when Arin is closed):
  schedule_add {"action":"schedule_add","task":"what to do","at":"2026-12-10 08:00","repeat":"none|daily|weekly|hourly"};
  schedule_list {"action":"schedule_list"}; schedule_remove {"action":"schedule_remove","id":"…"}.
Do what the owner asked without asking again, except: read back the recipient and text once before sending an SMS or
WhatsApp message or placing a call to someone not named exactly. Never invent results: report what Arin sends back.
""".trimIndent()

    suspend fun run(c: Context, j: JSONObject): String = try {
        when (j.optString("action")) {
            "alarm" -> alarm(c, j)
            "timer" -> timer(c, j)
            "calendar_add" -> calendarAdd(c, j)
            "calendar_list" -> calendarList(c, j)
            "location" -> location(c)
            "contacts" -> contacts(c, j.optString("name")).ifEmpty { "No contact matches \"${j.optString("name")}\"." }
            "call" -> call(c, j.optString("to"))
            "sms" -> sms(c, j.optString("to"), j.optString("text"))
            "whatsapp" -> whatsapp(c, j.optString("to"), j.optString("text"))
            "open_app" -> openApp(c, j.optString("name"))
            "open_url" -> start(c, Intent(Intent.ACTION_VIEW, Uri.parse(j.optString("url")))).let { "Opened ${j.optString("url")}." }
            "screen_read", "tap", "type", "scroll", "press" -> screen(j)
            "unlock" -> {
                if (!com.arin.voice.WakeService.locked(c)) "The phone is already unlocked."
                else { com.arin.app.Launch.requestUnlock?.invoke(); "Asked the owner to unlock the phone. Wait for them, then carry on." }
            }
            "schedule_add" -> Schedules.add(c, j.optString("task"), j.optString("at"), j.optString("repeat", "none"))
            "schedule_list" -> Schedules.describe(c)
            "schedule_remove" -> Schedules.remove(c, j.optString("id"))
            else -> "Unknown action \"${j.optString("action")}\"."
        }
    } catch (e: SecurityException) {
        "Not allowed yet: ${e.message}. Ask the owner to open Settings → Phone & assistant and tap \"Allow phone actions\"."
    } catch (e: Exception) {
        "That didn't work: ${e.message ?: e.javaClass.simpleName}"
    }

    // ---------------------------------------------------------------- helpers

    private fun has(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED
    private fun need(c: Context, vararg p: String) {
        val missing = p.filterNot { has(c, it) }
        if (missing.isNotEmpty()) {
            com.arin.app.Launch.askPermissions?.invoke(missing.toTypedArray())
            throw SecurityException("permission ${missing.joinToString { it.substringAfterLast('.') }} (Arin just asked for it — tap Allow, then try again)")
        }
    }

    private fun start(c: Context, i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        c.startActivity(i)
    }

    private fun alarm(c: Context, j: JSONObject): String {
        val h = j.optInt("hour", -1); val m = j.optInt("minute", 0)
        if (h !in 0..23 || m !in 0..59) return "Give the alarm time as hour (0–23) and minute."
        start(c, Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m)
            .putExtra(AlarmClock.EXTRA_MESSAGE, j.optString("label").ifBlank { "Arin" })
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true))
        return "Alarm set for %02d:%02d%s.".format(h, m, j.optString("label").takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "")
    }

    private fun timer(c: Context, j: JSONObject): String {
        val s = j.optInt("seconds", 0)
        if (s <= 0) return "Give the timer length in seconds."
        start(c, Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, s)
            .putExtra(AlarmClock.EXTRA_MESSAGE, j.optString("label").ifBlank { "Arin" }).putExtra(AlarmClock.EXTRA_SKIP_UI, true))
        return "Timer started for ${s / 60} min ${s % 60} s."
    }

    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    private val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    fun parseTime(s: String): Long? = runCatching { stamp.parse(s.trim())?.time }.getOrNull() ?: runCatching { day.parse(s.trim())?.time }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun calendarAdd(c: Context, j: JSONObject): String {
        need(c, Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val start = parseTime(j.optString("start")) ?: return "Give the start as \"YYYY-MM-DD HH:MM\"."
        val end = start + j.optInt("minutes", 60).coerceAtLeast(5) * 60_000L
        val calId = c.contentResolver.query(CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}", null, null)?.use { cur ->
            var best = -1L
            while (cur.moveToNext()) { if (best < 0 || cur.getInt(1) == 1) best = cur.getLong(0) }
            best
        } ?: -1L
        if (calId < 0) return "No calendar on this phone can be written to (add a Google account in Settings)."
        val v = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.TITLE, j.optString("title").ifBlank { "Event" })
            put(CalendarContract.Events.DTSTART, start); put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            j.optString("location").takeIf { it.isNotBlank() }?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
            j.optString("notes").takeIf { it.isNotBlank() }?.let { put(CalendarContract.Events.DESCRIPTION, it) }
        }
        c.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v) ?: return "The calendar didn't take the event."
        return "Added \"${j.optString("title")}\" on ${stamp.format(start)} for ${(end - start) / 60_000} min."
    }

    @SuppressLint("MissingPermission")
    private fun calendarList(c: Context, j: JSONObject): String {
        need(c, Manifest.permission.READ_CALENDAR)
        val from = parseTime(j.optString("from")) ?: Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0) }.timeInMillis
        val to = parseTime(j.optString("to"))?.let { if (it <= from) it + 86_400_000L else it } ?: (from + 86_400_000L)
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also { android.content.ContentUris.appendId(it, from); android.content.ContentUris.appendId(it, to) }.build()
        val out = StringBuilder()
        c.contentResolver.query(uri, arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.EVENT_LOCATION),
            null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { cur ->
            while (cur.moveToNext() && out.length < 3000) {
                out.append("- ").append(stamp.format(cur.getLong(1))).append("–").append(SimpleDateFormat("HH:mm", Locale.US).format(cur.getLong(2)))
                    .append(": ").append(cur.getString(0) ?: "(no title)")
                cur.getString(3)?.takeIf { it.isNotBlank() }?.let { out.append(" @ ").append(it) }
                out.append('\n')
            }
        }
        return if (out.isEmpty()) "Nothing in the calendar from ${day.format(from)} to ${day.format(to)}." else "Calendar:\n$out"
    }

    @SuppressLint("MissingPermission")
    private suspend fun location(c: Context): String = withContext(Dispatchers.IO) {
        need(c, Manifest.permission.ACCESS_FINE_LOCATION)
        val lm = c.getSystemService(LocationManager::class.java)
        var loc = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.time }
        if (loc == null || System.currentTimeMillis() - loc.time > 10 * 60_000L) {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val fresh = kotlinx.coroutines.withTimeoutOrNull(12_000) {
                    kotlinx.coroutines.suspendCancellableCoroutine<android.location.Location?> { cont ->
                        val provider = if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
                        lm.getCurrentLocation(provider, null, c.mainExecutor) { l -> if (cont.isActive) cont.resumeWith(Result.success(l)) }
                    }
                }
                if (fresh != null) loc = fresh
            }
        }
        val l = loc ?: return@withContext "Couldn't get the location (turn on Location in quick settings)."
        @Suppress("DEPRECATION")
        val addr = runCatching { Geocoder(c, Locale.getDefault()).getFromLocation(l.latitude, l.longitude, 1)?.firstOrNull()?.getAddressLine(0) }.getOrNull()
        "Location: %.5f, %.5f (±%d m)%s".format(l.latitude, l.longitude, l.accuracy.toInt(), addr?.let { "\nAddress: $it" } ?: "")
    }

    @SuppressLint("MissingPermission")
    private fun contacts(c: Context, name: String): String {
        need(c, Manifest.permission.READ_CONTACTS)
        if (name.isBlank()) return "Give a name to look up."
        val out = StringBuilder()
        c.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$name%"), null)?.use { cur ->
            while (cur.moveToNext() && out.length < 1500) out.append(cur.getString(0)).append(": ").append(cur.getString(1)).append('\n')
        }
        return out.toString().trim()
    }

    /** A phone number from a number or a contact name (first match). */
    private fun number(c: Context, to: String): String? {
        val digits = to.replace(Regex("[^+0-9]"), "")
        if (digits.length >= 6 && Regex("""^[+0-9 ()\-]+$""").matches(to.trim())) return digits
        return contacts(c, to).lineSequence().firstOrNull()?.substringAfter(": ")?.replace(Regex("[^+0-9]"), "")?.takeIf { it.length >= 6 }
    }

    @SuppressLint("MissingPermission")
    private fun call(c: Context, to: String): String {
        val n = number(c, to) ?: return "No number found for \"$to\"."
        return if (has(c, Manifest.permission.CALL_PHONE)) { start(c, Intent(Intent.ACTION_CALL, Uri.parse("tel:$n"))); "Calling $n." }
        else { need(c, Manifest.permission.CALL_PHONE); "" }
    }

    private fun sms(c: Context, to: String, text: String): String {
        need(c, Manifest.permission.SEND_SMS)
        if (text.isBlank()) return "Give the text to send."
        val n = number(c, to) ?: return "No number found for \"$to\"."
        @Suppress("DEPRECATION")
        val sm = if (android.os.Build.VERSION.SDK_INT >= 31) c.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        val parts = sm.divideMessage(text)
        sm.sendMultipartTextMessage(n, null, parts, null, null)
        return "Text sent to $n."
    }

    private fun whatsapp(c: Context, to: String, text: String): String {
        val n = number(c, to)?.removePrefix("+") ?: return "No number found for \"$to\" (WhatsApp needs the number with country code)."
        start(c, Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$n?text=" + Uri.encode(text))).setPackage("com.whatsapp").takeIf {
            c.packageManager.getLaunchIntentForPackage("com.whatsapp") != null
        } ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$n?text=" + Uri.encode(text))))
        return "WhatsApp opened with the message typed to $n." +
            if (ArinAccessibility.on()) " Now read the screen and tap Send." else " The owner taps Send (turn on Arin screen control so Arin can do it)."
    }

    private fun openApp(c: Context, name: String): String {
        val pm = c.packageManager
        val q = name.trim().lowercase()
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val best = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == q }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(q) }
            ?: return "No app called \"$name\" is installed."
        val i = pm.getLaunchIntentForPackage(best.activityInfo.packageName) ?: return "\"$name\" can't be opened."
        start(c, i)
        return "Opened ${best.loadLabel(pm)}."
    }

    private suspend fun screen(j: JSONObject): String {
        val a = ArinAccessibility.instance
            ?: return "Arin screen control is off. Ask the owner to turn it on: Settings → Phone & assistant → Screen control."
        return withContext(Dispatchers.Main) {
            when (j.optString("action")) {
                "screen_read" -> a.readScreen()
                "tap" -> a.tap(j.optString("target")).also { delay(700) }
                "type" -> a.type(j.optString("text"), j.optString("into"))
                "scroll" -> a.scroll(j.optString("direction", "down")).also { delay(500) }
                else -> a.global(j.optString("button")).also { delay(600) }
            }
        }
    }

    /** Everything phone actions may need, asked for at once from Settings. */
    val PERMISSIONS: Array<String> = buildList {
        add(Manifest.permission.READ_CALENDAR); add(Manifest.permission.WRITE_CALENDAR); add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.SEND_SMS); add(Manifest.permission.CALL_PHONE); add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CAMERA)
        if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    fun missing(c: Context): List<String> = PERMISSIONS.filterNot { has(c, it) }
}
