package com.arin.brain

import android.content.Context
import com.arin.data.SavedApi
import com.arin.data.Settings
import com.arin.llm.CustomApi
import com.arin.llm.Provider
import com.arin.terminal.Linux
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Something the owner can read as it is. */
class BrainError(message: String) : Exception(message)

/**
 * The app's side of the engine that runs in Arin's Linux (assets/brain/engine). It is started when it is first needed and
 * answers only on this phone. The owner's API keys are handed to it in memory and never written to a file.
 */
object Engine {
    private const val HOME = "root/.arin/brain"
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(70, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
    private val slow = http.newBuilder().readTimeout(15, TimeUnit.MINUTES).build()
    private val type = "application/json".toMediaType()
    private val lock = Mutex()
    @Volatile private var door: Pair<Int, String>? = null
    /** Port and key of the running engine, for the tools of Arin's own chat. */
    fun address(): Pair<Int, String>? = door ?: readDoor()

    private val c: Context get() = Prefs.app
    fun linuxReady() = Linux.installed(c)
    fun root(): File = Linux.rootfs(c)
    /** A file of Arin's Linux as the app sees it. */
    fun file(path: String) = File(root(), path.removePrefix("/"))

    private fun readDoor(): Pair<Int, String>? = runCatching {
        File(root(), "$HOME/door").readText().split(' ').let { it[0].toInt() to it[1].trim() }
    }.getOrNull()

    private suspend fun post(d: Pair<Int, String>, name: String, body: JSONObject, client: OkHttpClient = http): JSONObject = withContext(Dispatchers.IO) {
        val r = Request.Builder().url("http://127.0.0.1:${d.first}/$name").header("X-Arin", d.second).post(body.toString().toRequestBody(type)).build()
        client.newCall(r).execute().use { resp ->
            val t = resp.body?.string().orEmpty()
            val j = runCatching { JSONObject(t) }.getOrElse { throw IOException("the engine answered ${resp.code}") }
            if (resp.code == 403) throw IOException("the engine was started again")
            if (!resp.isSuccessful) throw BrainError(j.optString("error").ifBlank { "The engine answered ${resp.code}" })
            j
        }
    }

    suspend fun alive(): Boolean = (door ?: readDoor())?.let { d ->
        runCatching { post(d, "health", JSONObject()).optBoolean("ok") }.getOrDefault(false).also { if (it) door = d }
    } ?: false

    /** Starts the engine if it isn't running. Copies its files first when the app was updated. */
    suspend fun up() {
        if (alive()) return
        lock.withLock {
            if (alive()) return
            if (!linuxReady()) throw BrainError("Arin's Linux is not installed yet. Install it once (about 5 minutes), then every harness works.")
            withContext(Dispatchers.IO) { unpack() }
            var r = start()
            // Some kernels refuse PRoot's quick mode. Arin finds that out by itself with a plain command, and remembers it.
            if ("Function not implemented" in r && !Linux.noSeccomp(c)) { Linux.run(c, "echo ready > /dev/null; echo ready | cat", 60_000); r = start() }
            repeat(40) { if (alive()) { AppTools.listen(); return }; delay(250) }
            val log = runCatching { File(root(), "$HOME/engine.log").readText().trim().takeLast(400) }.getOrDefault("")
            throw BrainError("The harness engine did not start. " + log.ifBlank { r.trim().takeLast(300) })
        }
    }

    /** Starts the program and waits until it has written its door. Returns what the start said. */
    private suspend fun start(): String {
        door = null
        withContext(Dispatchers.IO) { File(root(), "$HOME/door").delete() }
        val r = Linux.run(c,
            "command -v python3 >/dev/null || apt-get install -y python3 >/dev/null 2>&1; command -v git >/dev/null || apt-get install -y git >/dev/null 2>&1; " +
                "pkill -f 'brain/engine/[m]ain.py' 2>/dev/null; cd /$HOME && ulimit -c 0; " +
                "setsid nohup python3 /$HOME/engine/main.py > /$HOME/engine.log 2>&1 < /dev/null & P=\$!; " +
                // up to a minute on a busy phone; at once when the program ended with a mistake
                "for i in $(seq 1 240); do [ -s /$HOME/door ] && { echo up; break; }; kill -0 \$P 2>/dev/null || break; sleep 0.25; done", 6 * 60_000)
        return (r.error.orEmpty() + "\n" + r.stderr).trim()
    }

    private fun unpack() {
        val out = File(root(), HOME).apply { mkdirs() }
        val stamp = File(out, "engine.stamp")
        val v = c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime.toString()
        if (stamp.exists() && stamp.readText() == v && File(out, "engine/main.py").exists()) return
        fun copy(from: String, to: File) {
            val inside = c.assets.list(from).orEmpty()
            if (inside.isEmpty()) { to.parentFile?.mkdirs(); c.assets.open(from).use { i -> to.outputStream().use { i.copyTo(it) } } }
            else inside.forEach { copy("$from/$it", File(to, it)) }
        }
        copy("brain/engine", File(out, "engine"))
        // The commands the harnesses and the owner can use in the terminal: arin and arin-edit.
        val cli = File(out, "cli").apply { mkdirs() }
        File(out, "engine/cli").listFiles().orEmpty().forEach { f ->
            f.copyTo(File(cli, f.name), overwrite = true); File(cli, f.name).setExecutable(true, false)
            File(root(), "usr/local/bin").mkdirs()
            File(root(), "usr/local/bin/${f.name}").also { t -> f.copyTo(t, overwrite = true); t.setExecutable(true, false) }
        }
        stamp.writeText(v)
    }

    /** Asks the engine, starting it first if needed. */
    suspend fun call(name: String, body: JSONObject = JSONObject(), long: Boolean = false): JSONObject {
        if (door == null) up()
        return try {
            post(door!!, name, body, if (long) slow else http)
        } catch (e: IOException) {
            door = null
            up()
            post(door!!, name, body, if (long) slow else http)
        }
    }

    suspend fun quit() { door?.let { runCatching { post(it, "quit", JSONObject()) } }; door = null }

    /** Runs one command in Linux through the engine: (exit code, output). */
    suspend fun sh(cmd: String, cwd: String = "/root", timeout: Int = 60): Pair<Int, String> {
        val j = call("sh", json("cmd" to cmd, "cwd" to cwd, "timeout" to timeout), long = true)
        return j.optInt("code") to j.optString("out")
    }

    // ---------------------------------------------------------------- the owner's APIs, as saved in Arin's settings

    class Api(val id: String, val name: String, val base: String, val format: String, val key: String, val model: String) {
        fun json() = json("id" to id, "name" to name, "base" to base, "format" to format, "key" to key, "ips" to jarr(ways[host].orEmpty()))
        val host: String get() = runCatching { java.net.URI(base.trim()).host }.getOrNull().orEmpty()
    }

    /** Where each API lives, as the phone itself finds it. Arin's Linux asks its own name servers, which some networks block. */
    private val ways = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** Looks the addresses up again (they change with the network). Never waits longer than a few seconds. */
    suspend fun find(l: List<Api>) {
        val look = l.map { it.host }.filter { it.isNotEmpty() }.distinct().map { h -> h to finder.submit<List<String>> { java.net.InetAddress.getAllByName(h.trim('[', ']')).mapNotNull { it.hostAddress } } }
        withContext(Dispatchers.IO) { look.forEach { (h, f) -> runCatching { f.get(4, java.util.concurrent.TimeUnit.SECONDS) }.onSuccess { if (it.isNotEmpty()) ways[h] = it }.onFailure { ways.remove(h) } } }
    }
    private val finder = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "arin-find").apply { isDaemon = true } }

    /** Goes up when an API is added, changed or removed here, so every page shows the new list. */
    var saved by androidx.compose.runtime.mutableIntStateOf(0)

    /** Every Custom API saved in Arin: the list from Settings, and the one in use when it isn't in that list. */
    fun apis(): List<Api> {
        val s = Settings(c)
        val list = s.savedApis.filter { !it.free }.map { a: SavedApi ->
            Api(a.slotId, a.name.ifBlank { CustomApi.label(a.baseUrl) }, a.baseUrl, a.format, s.apiKey(a), a.model)
        }.toMutableList()
        val base = s.customBaseUrl
        if (list.none { it.base == base } && (s.key(Provider.Custom).isNotBlank() || s.customModel.isNotBlank()))
            list.add(0, Api("url:$base", CustomApi.label(base), base, s.customFormat.name, s.key(Provider.Custom), s.model(Provider.Custom) ?: s.customModel))
        return list
    }

    /** Adds or changes an API in Arin's own list, so every tab of Arin sees it too. */
    fun saveApi(name: String, base: String, key: String, format: String, model: String, id: String = ""): String {
        val s = Settings(c)
        val f = runCatching { com.arin.llm.ApiFormat.valueOf(format) }.getOrDefault(com.arin.llm.ApiFormat.OpenAI)
        val clean = CustomApi.normalize(base, f)
        val a = SavedApi(name.ifBlank { CustomApi.label(clean) }, clean, f.name, model.trim(), id.ifBlank { java.util.UUID.randomUUID().toString().take(8) })
        s.savedApis = s.savedApis.filter { it.slotId != a.slotId } + a
        if (key.isNotBlank()) s.setApiKey(a, key)
        saved++
        return a.slotId
    }

    fun removeApi(id: String) { val s = Settings(c); s.savedApis = s.savedApis.filter { it.slotId != id }; saved++ }

    /** The API and model the brain uses: what was picked, or the first one that is saved. */
    fun brain(): Pair<Api?, String> {
        val all = apis()
        val a = all.firstOrNull { it.id == Prefs.brainApi } ?: all.firstOrNull { it.key.isNotBlank() } ?: all.firstOrNull()
        val m = if (a != null && a.id == Prefs.brainApi && Prefs.brainModel.isNotBlank()) Prefs.brainModel
            else a?.model?.ifBlank { null } ?: a?.let { Settings(c).run { model(Provider.Custom)?.takeIf { customBaseUrl == a.base } } } ?: ""
        return a to m
    }

    private val lists = HashMap<String, List<String>>()

    /** The models an API lists. */
    suspend fun models(a: Api, fresh: Boolean = false): List<String> {
        if (!fresh) lists[a.id]?.let { return it }
        return withContext(Dispatchers.IO) {
            val b = a.base.trimEnd('/')
            val url = if (a.format == "Anthropic" && !b.endsWith("/v1")) "$b/v1/models" else "$b/models"
            val r = Request.Builder().url(url).header("Authorization", "Bearer ${a.key}").header("x-api-key", a.key).header("anthropic-version", "2023-06-01").build()
            http.newCall(r).execute().use { resp ->
                val t = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw BrainError("${a.name} answered ${resp.code}. " + (runCatching { JSONObject(t).optJSONObject("error")?.optString("message") }.getOrNull() ?: ""))
                val rows = runCatching { JSONObject(t).let { it.optJSONArray("data") ?: it.optJSONArray("models") } }.getOrNull() ?: org.json.JSONArray(t)
                (0 until rows.length()).map { i -> rows.optJSONObject(i)?.let { it.optString("id").ifBlank { it.optString("name") } } ?: rows.optString(i) }.filter { it.isNotBlank() }
            }
        }.also { lists[a.id] = it }
    }

    /** One plain question to the brain's API, for small jobs of the app itself. Works without Linux too. */
    suspend fun think(text: String, system: String = "", max: Int = 1500, onText: ((String) -> Unit)? = null, history: List<Pair<Boolean, String>> = emptyList(), images: List<Pair<String, String>> = emptyList()): String {
        val (a, m) = brain()
        if (a == null || m.isBlank()) throw BrainError("Choose your Custom API and a model first, under “Who does the work”.")
        return withContext(Dispatchers.IO) { Direct.ask(slow, a, m, system, history + (true to text), max, onText, images) }
    }
}

/** A direct answer from the owner's API, streamed. Used when no harness is needed or Linux isn't installed yet. */
object Direct {
    /** The longest answer a model can give, where its API has said so. */
    private val most = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun ask(http: OkHttpClient, a: Engine.Api, model: String, system: String, turns: List<Pair<Boolean, String>>, max: Int, onText: ((String) -> Unit)?, images: List<Pair<String, String>>, turn: Int = 1): String {
        val claude = a.format == "Anthropic"
        val base = a.base.trimEnd('/')
        val msgs = org.json.JSONArray()
        if (!claude && system.isNotBlank()) msgs.put(json("role" to "system", "content" to system))
        turns.forEachIndexed { i, (mine, t) ->
            val last = i == turns.lastIndex && images.isNotEmpty()
            val content: Any = if (!last) t else org.json.JSONArray().apply {
                put(json("type" to "text", "text" to t))
                images.forEach { (mime, b64) ->
                    put(if (claude) json("type" to "image", "source" to json("type" to "base64", "media_type" to mime, "data" to b64))
                        else json("type" to "image_url", "image_url" to json("url" to "data:$mime;base64,$b64")))
                }
            }
            msgs.put(json("role" to if (mine) "user" else "assistant", "content" to content))
        }
        val body = json("model" to model, "messages" to msgs, "stream" to true)
        if (claude) body.put("max_tokens", most[a.base + model]?.let { minOf(it, maxOf(max, 32_000)) } ?: maxOf(max, 32_000)) // the Claude format must name a number; elsewhere an answer has no limit
        if (claude && system.isNotBlank()) body.put("system", system)
        val url = if (claude) (if (base.endsWith("/v1")) base else "$base/v1") + "/messages" else "$base/chat/completions"
        val r = Request.Builder().url(url).header("Authorization", "Bearer ${a.key}").header("Accept", "text/event-stream").apply {
            if (claude) { header("x-api-key", a.key); header("anthropic-version", "2023-06-01") }
        }.post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val out = StringBuilder()
        http.newCall(r).execute().use { resp ->
            if (!resp.isSuccessful) {
                val t = resp.body?.string().orEmpty()
                val now = body.optInt("max_tokens")
                if (claude && resp.code == 400 && "max_tokens" in t && now > 1024) { most[a.base + model] = Regex("\\d{3,6}").findAll(t).map { it.value.toInt() }.filter { it < now }.maxOrNull() ?: (now / 2); return ask(http, a, model, system, turns, max, onText, images) }
                // a fault of the API's server (Cloudflare's codes are 520 to 530) often passes in a moment
                if ((resp.code in listOf(408, 425, 429, 500, 502, 503, 504) || resp.code in 520..530) && turn < 6) { resp.close(); Thread.sleep(1000L shl (turn - 1)); return ask(http, a, model, system, turns, max, onText, images, turn + 1) }
                throw BrainError("${a.name}: " + (runCatching { JSONObject(t).optJSONObject("error")?.optString("message") }.getOrNull()?.ifBlank { null } ?: "HTTP ${resp.code} ${t.take(200)}"))
            }
            fun add(s: String) { if (s.isNotEmpty() && s != "null") { out.append(s); onText?.invoke(s) } }
            val src = resp.body!!.source()
            if (resp.header("Content-Type").orEmpty().contains("event-stream")) while (!src.exhausted()) {
                val line = src.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val d = line.removePrefix("data:").trim()
                if (d == "[DONE]") break
                val j = runCatching { JSONObject(d) }.getOrNull() ?: continue
                if (claude) j.optJSONObject("delta")?.takeIf { it.has("text") }?.let { add(it.optString("text")) }
                else j.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.takeIf { it.has("content") && !it.isNull("content") }?.let { add(it.optString("content")) }
            } else {
                val j = JSONObject(src.readUtf8())
                add(j.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content") ?: j.optJSONArray("content").objects().joinToString("") { it.optString("text") })
            }
        }
        return out.toString()
    }
}
