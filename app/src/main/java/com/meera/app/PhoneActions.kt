package com.meera.app

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import org.json.JSONObject
import java.net.URLEncoder

/** Everything Meera can do on the phone. Each action returns a short note of what happened. */
object PhoneActions {
    private val main = Handler(Looper.getMainLooper())

    fun run(c: Context, a: JSONObject): String = try {
        when (a.optString("type")) {
            "play_youtube" -> playYouTube(c, a.optString("query"), a.optString("app"))
            "media" -> media(c, a.optString("cmd"))
            "volume" -> volume(c, a)
            "brightness" -> brightness(c, a.optInt("level", 50))
            "flashlight" -> flashlight(c, a.optBoolean("on", true))
            "alarm" -> alarm(c, a)
            "timer" -> timer(c, a)
            "call" -> call(c, a.optString("to"))
            "message" -> message(c, a.optString("to"), a.optString("text"))
            "whatsapp" -> whatsapp(c, a.optString("to"), a.optString("text"))
            "open_app" -> openApp(c, a.optString("name"))
            "open_url" -> start(c, Intent(Intent.ACTION_VIEW, Uri.parse(a.optString("url"))), "opened link")
            "web_search" -> start(c, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + enc(a.optString("query")))), "searched")
            "navigate" -> start(c, Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + enc(a.optString("place")))), "navigating")
            "map" -> start(c, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + enc(a.optString("place")))), "showing map")
            "camera" -> start(c, Intent(if (a.optBoolean("video")) MediaStore.INTENT_ACTION_VIDEO_CAMERA else MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), "camera open")
            "wifi", "bluetooth", "mobile_data", "airplane", "hotspot", "location", "nfc" -> toggle(c, a.optString("type"), a.optBoolean("on", true))
            "dnd" -> dnd(c, a.optBoolean("on", true))
            "ringer" -> ringer(c, a.optString("mode", "normal"))
            "rotation" -> rotation(c, a.optBoolean("on", true))
            "settings" -> openSettings(c, a.optString("page"))
            "global" -> global(a.optString("action"))
            else -> "unknown action"
        }
    } catch (e: Exception) { "failed: ${e.message}" }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun start(c: Context, i: Intent, note: String): String {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try { c.startActivity(i); note } catch (e: ActivityNotFoundException) { "no app for that" }
    }

    fun canOpenFromBackground(c: Context) = Settings.canDrawOverlays(c)

    // ---------- music ----------
    private fun playYouTube(c: Context, query: String, app: String): String {
        if (query.isBlank()) return "no song name"
        val id = YouTube.firstVideoId(query)
        val music = app.contains("music", true)
        Bus.lastSong = query
        if (id == null) {
            val i = Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra("query", query)
            return start(c, i, "opened YouTube search for $query")
        }
        val i = if (music) Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/watch?v=$id")).setPackage("com.google.android.apps.youtube.music")
        else Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$id")).setPackage("com.google.android.youtube")
        var r = start(c, i, "playing $query")
        if (r == "no app for that") r = start(c, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$id")), "playing $query")
        Bus.music(true)
        if (!Bus.visible && !canOpenFromBackground(c)) Bus.toast("Allow 'Display over other apps' so I can open YouTube while I'm in the background")
        return r
    }

    private fun media(c: Context, cmd: String): String {
        val code = when (cmd) {
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE; "resume", "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT; "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP; else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
        if (cmd == "pause" || cmd == "stop") Bus.music(false) else if (cmd == "resume" || cmd == "play") Bus.music(true)
        return "media $cmd"
    }

    private fun volume(c: Context, a: JSONObject): String {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        when {
            a.has("level") -> am.setStreamVolume(AudioManager.STREAM_MUSIC, (a.optInt("level").coerceIn(0, 100) * max / 100.0).toInt(), AudioManager.FLAG_SHOW_UI)
            a.optString("change") == "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            a.optString("change") == "unmute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            else -> {
                val up = a.optString("change", "up") != "down"
                repeat(a.optInt("steps", 2).coerceIn(1, 15)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                }
            }
        }
        return "volume now ${am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max}%"
    }

    // ---------- screen & device ----------
    private fun brightness(c: Context, level: Int): String {
        if (!Settings.System.canWrite(c)) {
            start(c, Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${c.packageName}")), "")
            return "needs 'Modify system settings' permission"
        }
        Settings.System.putInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS, (level.coerceIn(1, 100) * 255 / 100))
        return "brightness $level%"
    }

    private fun rotation(c: Context, on: Boolean): String {
        if (!Settings.System.canWrite(c)) return "needs 'Modify system settings' permission"
        Settings.System.putInt(c.contentResolver, Settings.System.ACCELEROMETER_ROTATION, if (on) 1 else 0)
        return "auto-rotate ${if (on) "on" else "off"}"
    }

    private fun flashlight(c: Context, on: Boolean): String {
        val cm = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            ?: return "no flashlight"
        cm.setTorchMode(id, on)
        return "flashlight ${if (on) "on" else "off"}"
    }

    private fun alarm(c: Context, a: JSONObject): String {
        val i = Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, a.optInt("hour"))
            .putExtra(AlarmClock.EXTRA_MINUTES, a.optInt("minute")).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (a.optString("label").isNotBlank()) i.putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label"))
        return start(c, i, "alarm set for %02d:%02d".format(a.optInt("hour"), a.optInt("minute")))
    }

    private fun timer(c: Context, a: JSONObject): String {
        val i = Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, a.optInt("seconds", 60))
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (a.optString("label").isNotBlank()) i.putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label"))
        return start(c, i, "timer set")
    }

    private fun dnd(c: Context, on: Boolean): String {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            start(c, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS), "")
            return "needs Do Not Disturb access"
        }
        nm.setInterruptionFilter(if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)
        return "do not disturb ${if (on) "on" else "off"}"
    }

    private fun ringer(c: Context, mode: String): String {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val m = when (mode) { "silent" -> AudioManager.RINGER_MODE_SILENT; "vibrate" -> AudioManager.RINGER_MODE_VIBRATE; else -> AudioManager.RINGER_MODE_NORMAL }
        if (m == AudioManager.RINGER_MODE_SILENT && !nm.isNotificationPolicyAccessGranted) {
            am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
            return "set to vibrate (silent needs Do Not Disturb access)"
        }
        am.ringerMode = m
        return "ringer $mode"
    }

    /** Android doesn't let apps flip these switches directly: open the panel and tap it with the accessibility helper. */
    private fun toggle(c: Context, what: String, on: Boolean): String {
        val (intent, labels) = when (what) {
            "wifi" -> (if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS)) to listOf("Wi-Fi", "Wi‑Fi", "WLAN")
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS) to listOf("Bluetooth")
            "mobile_data" -> (if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)) to listOf("Mobile data", "Mobile Data", "Data")
            "airplane" -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS) to listOf("Airplane mode", "Flight mode", "Aeroplane mode")
            "hotspot" -> Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings") to listOf("Mobile Hotspot", "Hotspot", "Portable hotspot")
            "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS) to listOf("Location", "Use location")
            else -> Intent(Settings.ACTION_NFC_SETTINGS) to listOf("NFC", "NFC and contactless payments")
        }
        var r = start(c, intent, "opened $what settings")
        if (r == "no app for that") r = start(c, Intent(Settings.ACTION_WIRELESS_SETTINGS), "opened connection settings")
        val svc = MeeraAccessibility.instance
        if (svc != null) {
            main.postDelayed({ svc.setSwitch(labels, on, then = { ok -> if (ok) main.postDelayed({ svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) }, 600) }) }, 1300)
            return "turning $what ${if (on) "on" else "off"}"
        }
        return "$r — turn on 'Meera phone control' in Accessibility so I can tap the switch for you"
    }

    private fun openSettings(c: Context, page: String): String {
        val action = when (page.lowercase()) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS; "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS; "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY; "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS; "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "notifications" -> Settings.ACTION_APP_NOTIFICATION_SETTINGS; "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "date" -> Settings.ACTION_DATE_SETTINGS; "language" -> Settings.ACTION_LOCALE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val i = Intent(action)
        if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) i.putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)
        return start(c, i, "opened ${page.ifBlank { "settings" }}")
    }

    private fun global(action: String): String {
        val svc = MeeraAccessibility.instance ?: return "turn on 'Meera phone control' in Accessibility first"
        val a = when (action) {
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME; "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS; "notifications" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS; "lock" -> AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            "screenshot" -> AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT; "power" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            else -> return "unknown"
        }
        main.postDelayed({ svc.performGlobalAction(a) }, if (action == "screenshot") 900 else 100)
        return "done: $action"
    }

    // ---------- people & apps ----------
    private fun findNumber(c: Context, who: String): String? {
        if (who.any { it.isDigit() } && who.count { it.isDigit() } >= 5) return who.filter { it.isDigit() || it == '+' }
        if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val cur = c.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null) ?: return null
        var best: String? = null; var bestScore = 0
        cur.use {
            while (it.moveToNext()) {
                val name = it.getString(0) ?: continue
                val score = when {
                    name.equals(who, true) -> 3
                    name.startsWith(who, true) -> 2
                    name.contains(who, true) -> 1
                    else -> 0
                }
                if (score > bestScore) { bestScore = score; best = it.getString(1) }
            }
        }
        return best
    }

    private fun call(c: Context, who: String): String {
        val num = findNumber(c, who) ?: return "couldn't find $who in contacts"
        val canCall = c.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        return start(c, Intent(if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:$num")), "calling $who")
    }

    private fun message(c: Context, who: String, text: String): String {
        val num = findNumber(c, who) ?: return "couldn't find $who in contacts"
        return start(c, Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$num")).putExtra("sms_body", text), "message ready — tap send")
    }

    private fun whatsapp(c: Context, who: String, text: String): String {
        val num = findNumber(c, who)?.filter { it.isDigit() } ?: return "couldn't find $who in contacts"
        val full = if (num.length == 10) "91$num" else num
        return start(c, Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$full?text=" + enc(text))), "WhatsApp message ready — tap send")
    }

    private fun openApp(c: Context, name: String): String {
        val pm = c.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val want = name.lowercase().trim()
        val hit = apps.maxByOrNull {
            val label = it.loadLabel(pm).toString().lowercase()
            when { label == want -> 3; label.startsWith(want) -> 2; label.contains(want) || want.contains(label) -> 1; else -> 0 }
        }?.takeIf {
            val label = it.loadLabel(pm).toString().lowercase()
            label == want || label.startsWith(want) || label.contains(want) || want.contains(label)
        } ?: return "couldn't find an app called $name"
        val i = pm.getLaunchIntentForPackage(hit.activityInfo.packageName) ?: return "can't open $name"
        return start(c, i, "opened ${hit.loadLabel(pm)}")
    }

    // ---------- context for the AI ----------
    fun context(c: Context): String {
        val bm = c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val now = java.text.SimpleDateFormat("EEEE d MMMM yyyy, h:mm a", java.util.Locale.ENGLISH).format(java.util.Date())
        val playing = am.isMusicActive
        return "Now: $now. Battery: $pct%${if (charging) " (charging)" else ""}. Media volume: $vol%. " +
            "Music playing: ${if (playing) "yes" else "no"}${if (Bus.lastSong.isNotBlank()) ", last song you played: ${Bus.lastSong}" else ""}."
    }
}

object YouTube {
    /** Finds the first video for a search, like typing it into YouTube. */
    fun firstVideoId(query: String): String? = try {
        val r = Http.get("https://www.youtube.com/results?search_query=" + URLEncoder.encode(query, "UTF-8") + "&hl=en&gl=IN",
            mapOf("Accept-Language" to "en-IN,en;q=0.9"))
        Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(r.text)?.groupValues?.get(1)
    } catch (e: Exception) { null }
}
