package com.arin.brain

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.BatteryManager
import android.widget.Toast
import com.arin.data.MemoryStore
import com.arin.device.ArinAccessibility
import com.arin.device.DeviceTools
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File

/** Giving things out of Arin: the clipboard, other apps, the Download folder. */
object Out {
    private val c get() = Prefs.app
    fun copy(s: String, say: Boolean = true) { c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Arin", s)); if (say) Nav.say("Copied") }
    fun clip(): String = c.getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(c)?.toString().orEmpty()
    fun mime(f: File) = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: if (f.extension.lowercase() == "apk") "application/vnd.android.package-archive" else if (f.length() < 2_000_000 && looksText(f)) "text/plain" else "application/octet-stream"
    fun looksText(f: File) = runCatching { f.inputStream().use { s -> val b = ByteArray(4096); val n = s.read(b); n <= 0 || (0 until n).none { b[it] == 0.toByte() } } }.getOrDefault(false)
    /** A copy other apps may open. */
    fun uri(f: File): android.net.Uri {
        val d = File(c.cacheDir, "exports").apply { mkdirs() }
        val to = if (f.parentFile == d) f else File(d, f.name).also { if (it.exists()) it.delete(); f.copyTo(it, true) }
        return androidx.core.content.FileProvider.getUriForFile(c, c.packageName + ".files", to)
    }
    fun share(files: List<File>, text: String = "") { bg.launch(Dispatchers.IO) { runCatching {
        val u = ArrayList(files.map(::uri))
        val i = (if (u.size > 1) Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, u) else Intent(Intent.ACTION_SEND).apply { u.firstOrNull()?.let { putExtra(Intent.EXTRA_STREAM, it) } }).setType(if (files.isEmpty()) "text/plain" else if (files.size == 1) mime(files[0]) else "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (text.isNotEmpty()) i.putExtra(Intent.EXTRA_TEXT, text)
        onMain { Nav.open(Intent.createChooser(i, null)) }
    }.onFailure { Nav.say("That could not be shared") } } }
    fun shareText(name: String, s: String) { val f = File(File(c.cacheDir, "exports").apply { mkdirs() }, name.replace(Regex("[^\\p{L}\\d ._-]"), "").ifBlank { "chat.txt" }); f.writeText(s); share(listOf(f)) }
    fun view(f: File) { bg.launch(Dispatchers.IO) { runCatching { val u = uri(f); onMain { Nav.open(Intent(Intent.ACTION_VIEW).setDataAndType(u, mime(f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)) } }.onFailure { Nav.say("That could not be opened") } } }
    /** Saves a copy in the phone's Download folder. */
    fun download(f: File, name: String = f.name): String {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val v = android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name); put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime(f)); put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS) }
            val u = c.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw BrainError("Android didn't let Arin save there")
            c.contentResolver.openOutputStream(u)!!.use { o -> f.inputStream().use { it.copyTo(o, 1 shl 16) } }
        } else f.copyTo(File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), name), true)
        return "Saved in Downloads: $name"
    }
}

/** What the `arin` command does on the phone, for a harness, a script or the owner's own terminal. */
object AppTools {
    private val c get() = Prefs.app
    private var job: Job? = null

    /** Waits for the next request of the engine, for as long as the engine runs. */
    fun listen() {
        if (job?.isActive == true) return
        job = bg.launch(Dispatchers.IO) {
            var misses = 0
            while (misses < 3) {
                val r = runCatching { if (!Engine.alive()) null else Engine.call("app/wait", json("wait" to 40)) }.getOrNull()
                if (r == null) { misses++; delay(1500); continue }
                misses = 0
                r.optJSONArray("do").objects().forEach { d -> launch {
                    val (text, bad) = runCatching { run(d.optJSONArray("args").strings(), d.optString("chat"), d.optString("cwd")) to false }.getOrElse { (it.message ?: "That didn't work") to true }
                    runCatching { Engine.call("app/done", json("id" to d.optString("id"), "text" to text, "bad" to bad)) }
                } }
            }
        }
    }

    private suspend fun device(vararg p: Pair<String, Any?>) = DeviceTools.run(c, json(*p))

    suspend fun run(a: List<String>, chat: String, cwd: String): String {
        val x = a.getOrElse(1) { "" }; val rest = a.drop(1).joinToString(" ")
        return when (a.firstOrNull()) {
            "notes" -> when (x) {
                "add" -> Notes.add(a.drop(2).joinToString(" ")).let { "Saved" }
                "todo" -> Notes.add(a.drop(2).joinToString(" "), todo = true).let { "Added to the list" }
                "done" -> Notes.all().getOrNull((a.getOrNull(2)?.toIntOrNull() ?: 0) - 1)?.let { Notes.save(it.apply { done = true }); "Ticked: ${it.text.take(60)}" } ?: throw BrainError("There is no such number. Run: arin notes list")
                "find" -> Notes.all().filter { it.text.contains(a.drop(2).joinToString(" "), true) }.joinToString("\n\n") { it.text }.ifBlank { "Nothing found" }
                else -> Notes.all().mapIndexed { i, n -> "${i + 1}. ${if (n.todo) if (n.done) "[x] " else "[ ] " else ""}${n.text}" }.joinToString("\n").ifBlank { "There are no notes" }
            }
            "web" -> com.arin.builder.WebTools.search(rest)
            "read" -> com.arin.builder.WebTools.fetch(Web.address(x))
            "open" -> see("opening $x") { Web.go(x) }
            "page" -> see("reading the page") { Web.page() }
            "tap" -> see("pressing item $x") { Web.tap(x.toInt()) }
            "type" -> see("writing") { Web.type(x.toInt(), a.drop(2).joinToString(" ")) }
            "js" -> see("running code in the page") { Web.js(rest) }
            "shot" -> Web.shot().let { f -> val to = Engine.file("$cwd/page.png"); f.copyTo(to, true); "Saved as page.png" }
            "phone" -> phone(rest)
            "screen" -> device("action" to "screen_read")
            "press" -> device("action" to "tap", "target" to rest)
            "write" -> device("action" to "type", "text" to rest)
            "back", "home" -> device("action" to "press", "button" to a[0])
            "clip" -> withContext(Dispatchers.Main) { if (rest.isEmpty()) Out.clip().ifBlank { "The clipboard is empty, or Arin is not on the screen (Android only shows it to the app in front)" } else { Out.copy(rest, false); "On the clipboard" } }
            "battery" -> c.getSystemService(BatteryManager::class.java).let { "${it.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%, ${if (it.isCharging) "charging" else "not charging"}" }
            "toast" -> withContext(Dispatchers.Main) { Toast.makeText(c, rest, Toast.LENGTH_LONG).show(); "Shown" }
            "notify" -> { BrainService.alert(rest.hashCode(), x, a.drop(2).joinToString(" "), "chat", chat); "Shown" }
            "vibrate" -> { @Suppress("DEPRECATION") (c.getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator).vibrate(android.os.VibrationEffect.createOneShot(400, -1)); "Done" }
            "share" -> { Out.share(listOf(find(x, cwd))); "The share list is open" }
            "harness" -> {
                val who = Hands.ids.firstOrNull { it == x || Hands.name(it).equals(x, true) } ?: x; val job = a.drop(2).joinToString(" ")
                if (who !in Hands.ids && who != "brain" && who != "all" || job.isBlank()) throw BrainError("Write: arin harness claude \"job\". Names: " + Hands.ids.joinToString() + ", brain, all")
                val t = withContext(Dispatchers.Main) { Talk.start(job, who, if (cwd.startsWith("/root/.arin") || cwd == "/root") "" else cwd) }
                delay(500); while (t.busy) delay(400)
                t.last?.full.orEmpty().ifBlank { "It ended without an answer" }
            }
            "deliver" -> { val f = find(x, cwd); val m = Talk.find(chat)?.last; if (m != null) withContext(Dispatchers.Main) { m.files += FileIn(f.name, f.path, Out.mime(f), f.length()) }; if (m == null) Out.download(f) else "Given to the owner in the chat" }
            "kit" -> {
                val l = com.arin.terminal.Linux; val m = Talk.find(chat)?.last; val say: (String) -> Unit = { t -> bg.launch(Dispatchers.Main) { m?.lanes?.lastOrNull()?.note = t.take(120) } }
                l.ensureToolsFor(c, "arin-build", say)?.let { throw BrainError(it) }
                if (x == "full" || x == "all") l.installBuildKit(c, l.buildKitReady(c), say)
                if (x == "3d" || x == "all") l.installThreeDKit(c, l.threeDKitReady(c), say)
                "Ready: " + listOfNotNull("tools that build Android apps".takeIf { l.androidBuildReady(c) }, "APK tools".takeIf { l.apkToolkitReady(c) }, "full kit".takeIf { l.buildKitReady(c) }, "3D kit".takeIf { l.threeDKitReady(c) }).joinToString().ifBlank { "nothing yet" } + ". `arin-tools` lists them."
            }
            "pictures" -> {
                val d = File(Engine.file(cwd), "pictures").apply { mkdirs() }; val got = ArrayList<FileIn>()
                for ((i, p) in com.arin.media.MediaSearch.images(rest).withIndex()) { if (got.size >= 4) break; runCatching {
                    val u = java.net.URL(p.url).openConnection().apply { connectTimeout = 12_000; readTimeout = 20_000; setRequestProperty("User-Agent", "Mozilla/5.0") }; val raw = u.getInputStream().use { it.readBytes() }
                    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }; android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, o)
                    if (o.outWidth > 0) { val f = File(d, "picture-${i + 1}." + (o.outMimeType ?: "image/jpeg").substringAfter('/').replace("jpeg", "jpg")); f.writeBytes(raw); got += FileIn(f.name, f.path, o.outMimeType ?: "image/jpeg", f.length()) } } }
                if (got.isEmpty()) throw BrainError("No pictures were found"); val m = Talk.find(chat)?.last; if (m != null) withContext(Dispatchers.Main) { m.files += got }
                "The owner sees ${got.size} pictures under your answer. They are in the folder pictures/: " + got.joinToString { it.name }
            }
            "videos" -> com.arin.media.MediaSearch.videos(rest).joinToString("\n") { "${it.title}: ${it.url}" }.ifBlank { "Nothing was found" }
            "remember" -> { MemoryStore(c).add(rest, chat); "I will remember that in this chat. For every chat, the owner adds it under Memory." }
            "recall" -> MemoryStore(c).list().filter { it.visibleIn(chat) }.joinToString("\n") { "- " + it.text }.ifBlank { "Nothing is remembered yet" }
            "theme" -> { val p = Themes.of(JSONObject(rest)); withContext(Dispatchers.Main) { Themes.keep(p); Themes.trying = p }; "The owner sees the new colours now and can keep them" }
            else -> throw BrainError("Unknown: ${a.firstOrNull()}. Run: arin help")
        }
    }

    private suspend fun see(what: String, f: suspend () -> String): String { withContext(Dispatchers.Main) { Web.doing = what }; try { return f().take(16_000) } finally { withContext(Dispatchers.Main) { Web.doing = "" } } }
    private fun find(x: String, cwd: String): File = listOf(Engine.file(if (x.startsWith("/")) x else "$cwd/$x"), File(x)).firstOrNull { it.isFile } ?: throw BrainError("There is no file $x")

    /** "alarm 07:30", "timer 5m", "open YouTube", "torch on", "volume 40" … */
    suspend fun phone(s: String): String {
        val w = s.trim().split(Regex("\\s+")); val r = w.drop(1).joinToString(" ")
        return when (w.firstOrNull()?.lowercase()) {
            "open" -> device("action" to "open_app", "name" to r)
            "alarm" -> { val m = Regex("(\\d{1,2})[:.](\\d{2})\\s*(am|pm)?", RegexOption.IGNORE_CASE).find(r) ?: throw BrainError("Write the time as 07:30"); var h = m.groupValues[1].toInt(); if (m.groupValues[3].equals("pm", true) && h < 12) h += 12; if (m.groupValues[3].equals("am", true) && h == 12) h = 0; device("action" to "alarm", "hour" to h, "minute" to m.groupValues[2].toInt(), "label" to r.replace(m.value, "").trim()) }
            "timer" -> { val sec = Regex("(\\d+)\\s*([hms]?)").findAll(r.lowercase()).sumOf { it.groupValues[1].toInt() * when (it.groupValues[2]) { "h" -> 3600; "s" -> 1; else -> 60 } }; device("action" to "timer", "seconds" to sec, "label" to "") }
            "call" -> device("action" to "call", "to" to r)
            "torch" -> { val cm = c.getSystemService(CameraManager::class.java); val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: throw BrainError("This phone has no torch"); cm.setTorchMode(id, r != "off"); if (r != "off") "The torch is on" else "The torch is off" }
            "volume" -> { val am = c.getSystemService(AudioManager::class.java); val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC); val v = (r.filter { it.isDigit() }.toIntOrNull() ?: 50).coerceIn(0, 100); am.setStreamVolume(AudioManager.STREAM_MUSIC, max * v / 100, AudioManager.FLAG_SHOW_UI); "The volume is $v%" }
            "location" -> device("action" to "location")
            "contacts" -> device("action" to "contacts", "name" to r)
            "calendar" -> device("action" to "calendar_list", "from" to java.time.LocalDate.now().toString(), "to" to java.time.LocalDate.now().plusDays(7).toString())
            "unlock" -> device("action" to "unlock")
            else -> if (s.trim().startsWith("{")) DeviceTools.run(c, JSONObject(s)) else throw BrainError("Unknown phone action. Run: arin help")
        }
    }
    fun canSee() = ArinAccessibility.on()
}
