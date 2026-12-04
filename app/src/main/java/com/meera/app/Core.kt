package com.meera.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MeeraApp : Application() {
    override fun onCreate() {
        super.onCreate()
        app = this
        Prefs.init(this)
    }

    companion object {
        lateinit var app: MeeraApp
    }
}

/** Settings, API keys and appearance, stored encrypted on the phone only. */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(c: Context) {
        sp = try {
            val key = MasterKey.Builder(c).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                c, "meera_secure", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Log.w("Meera", "encrypted prefs unavailable, using normal prefs", e)
            c.getSharedPreferences("meera_plain", Context.MODE_PRIVATE)
        }
    }

    fun get(name: String, def: String = ""): String = sp.getString(name, def) ?: def
    fun put(name: String, value: String) = sp.edit().putString(name, value).apply()

    var settingsJson: String
        get() = get("settings", "{}")
        set(v) = put("settings", v)

    val settings: JSONObject get() = try { JSONObject(settingsJson) } catch (e: Exception) { JSONObject() }

    fun obj(vararg path: String): JSONObject {
        var o = settings
        for (p in path) o = o.optJSONObject(p) ?: JSONObject()
        return o
    }

    val wakeEnabled: Boolean get() = obj("listen").optBoolean("wake", true)
    val language: String get() = obj("listen").optString("lang", "en-IN").ifBlank { "en-IN" }
    val userName: String get() = obj("persona").optString("userName", "")
    val extra: String get() = obj("persona").optString("extra", "")
}

/** Sends events to the 3D page (when the app is on screen). */
object Bus {
    private val main = Handler(Looper.getMainLooper())
    @Volatile var sink: ((String) -> Unit)? = null
    @Volatile var visible = false
    var musicPlaying = false
    var lastSong = ""

    private fun q(s: String) = JSONObject.quote(s)
    fun js(code: String) { val s = sink ?: return; main.post { s(code) } }

    fun say(text: String) = js("Meera.say(${q(text)})")
    fun userSaid(text: String) = js("Meera.userSaid(${q(text)})")
    fun state(s: String) = js("Meera.state(${q(s)})")
    fun motion(name: String, loop: Boolean = false) = js("Meera.motion(${q(name)}, $loop)")
    fun emote(name: String, sec: Double = 4.0) = js("Meera.emote(${q(name)}, $sec)")
    fun mouth(level: Float) = js("Meera.mouth($level)")
    fun speaking(on: Boolean) = js("Meera.speaking($on)")
    fun beat(bpm: Double, onBeat: Boolean) = js("Meera.beat($bpm, $onBeat)")
    fun music(on: Boolean) { musicPlaying = on; js("Meera.music($on)") }
    fun outfit(json: String) = js("Meera.outfit(${q(json)})")
    fun figure(json: String) = js("Meera.figure(${q(json)})")
    fun toast(text: String) = js("Meera.toast(${q(text)})")
    fun loadModel(url: String, kind: String) = js("Meera.loadModel(${q(url)}, ${q(kind)})")
}

/** Small HTTP helper (runs on a background thread). */
object Http {
    class Resp(val code: Int, val bytes: ByteArray) {
        val text: String get() = String(bytes, Charsets.UTF_8)
        val ok: Boolean get() = code in 200..299
    }

    fun request(
        url: String, method: String = "POST", body: String? = null,
        headers: Map<String, String> = emptyMap(), timeoutMs: Int = 60000
    ): Resp {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 20000
        c.readTimeout = timeoutMs
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) Meera/1.0")
        if (body != null) c.setRequestProperty("Content-Type", "application/json")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
        val out = ByteArrayOutputStream()
        stream?.use { it.copyTo(out) }
        c.disconnect()
        return Resp(code, out.toByteArray())
    }

    fun get(url: String, headers: Map<String, String> = emptyMap()) = request(url, "GET", null, headers, 20000)
}

fun errorText(r: Http.Resp): String {
    val t = r.text
    return try {
        val j = JSONObject(t)
        j.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: j.optString("message").takeIf { it.isNotBlank() }
            ?: j.optJSONObject("detail")?.optString("message")
            ?: t.take(200)
    } catch (e: Exception) { "HTTP ${r.code}: ${t.take(200)}" }
}
