package com.arin.player.online

import android.net.Uri
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Small server inside the app that downloads a web video in several 1 MB pieces at once and hands it to the
 * player, so sites that slow down a single connection still play smoothly.
 */
object StreamBooster {
    private const val BLOCK = 1L shl 20
    private const val AHEAD = 8
    private const val MAX_CACHED = 24
    private const val MAX_STREAMS = 12

    private val fetchPool = pool("booster-fetch", 6)
    private val backgroundPool = pool("booster-bg", 2, Thread.MIN_PRIORITY)
    private val servePool = Executors.newCachedThreadPool { Thread(it, "booster-serve").apply { isDaemon = true } }
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
    private val streams = ConcurrentHashMap<String, Upstream>()
    private val order = ArrayDeque<String>()
    private var server: ServerSocket? = null

    private fun pool(name: String, size: Int, prio: Int = Thread.NORM_PRIORITY): ExecutorService =
        Executors.newFixedThreadPool(size) { r ->
            Thread(r, name).apply {
                isDaemon = true
                priority = prio
            }
        }

    private fun canBoost(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false
        val s = uri.toString().lowercase(Locale.ROOT)
        return listOf(".m3u8", ".mpd", "manifest", "/hls").none { it in s }
    }

    /** [background] streams (subtitle making) never take bandwidth from playback. */
    fun boost(src: PlaybackSource, background: Boolean = false): PlaybackSource {
        if (src.isLocal || !canBoost(src.uri)) return src
        return runCatching {
            val audio = src.audioUri
            val audioOk = audio == null || canBoost(audio)
            src.copy(
                uri = Uri.parse(register(src.uri.toString(), src.headers, background)),
                audioUri = if (audio != null && audioOk) Uri.parse(register(audio.toString(), src.headers, background)) else audio,
                headers = if (audioOk) emptyMap() else src.headers,
            )
        }.getOrDefault(src)
    }

    @Synchronized
    private fun register(url: String, headers: Map<String, String>, background: Boolean): String {
        val port = ensureServer()
        val id = UUID.randomUUID().toString().replace("-", "")
        streams[id] = Upstream(url, headers, if (background) backgroundPool else fetchPool)
        order.addLast(id)
        while (order.size > MAX_STREAMS) streams.remove(order.removeFirst())
        return "http://127.0.0.1:$port/s/$id"
    }

    @Synchronized
    private fun ensureServer(): Int {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = s
        thread(isDaemon = true, name = "booster-accept") {
            while (!s.isClosed) {
                val socket = runCatching { s.accept() }.getOrNull() ?: break
                servePool.execute { runCatching { socket.use(::serve) } }
            }
        }
        return s.localPort
    }

    private class Upstream(val url: String, val headers: Map<String, String>, val pool: ExecutorService) {
        @Volatile var length = -1L
        @Volatile var contentType = "application/octet-stream"
        @Volatile var rangeOk = true
        private var probed = false
        private val blocks = object : LinkedHashMap<Int, Future<ByteArray>>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Future<ByteArray>>) = size > MAX_CACHED
        }

        fun request(range: String?): Request = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            if (range != null) header("Range", range)
        }.build()

        @Synchronized
        fun probe() {
            if (probed) return
            client.newCall(request("bytes=0-0")).execute().use { r ->
                r.header("Content-Type")?.let { contentType = it }
                if (r.code == 206) {
                    length = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1
                    if (length < 0) rangeOk = false
                } else {
                    rangeOk = false
                    length = r.body?.contentLength() ?: -1
                }
            }
            probed = true
        }

        fun block(i: Int): Future<ByteArray> = synchronized(blocks) {
            val old = blocks[i]
            if (old != null && (!old.isDone || runCatching { old.get() }.isSuccess)) return old
            pool.submit<ByteArray> { fetch(i) }.also { blocks[i] = it }
        }

        /** After a jump, forget pieces that are no longer needed. */
        fun focus(from: Int, to: Int) = synchronized(blocks) {
            val it = blocks.entries.iterator()
            while (it.hasNext()) {
                val (i, f) = it.next()
                if ((i < from - 1 || i > to) && !f.isDone && f.cancel(false)) it.remove()
            }
        }

        private fun fetch(i: Int): ByteArray {
            val from = i * BLOCK
            val to = minOf(length, from + BLOCK) - 1
            var last: Exception? = null
            for (attempt in 1..3) {
                try {
                    client.newCall(request("bytes=$from-$to")).execute().use { r ->
                        check(r.code == 206) { "HTTP ${r.code}" }
                        val b = r.body!!.bytes()
                        check(b.size.toLong() == to - from + 1) { "short read" }
                        return b
                    }
                } catch (e: Exception) {
                    last = e
                    Thread.sleep(attempt * 400L)
                }
            }
            throw last!!
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 120_000
        val input = BufferedInputStream(socket.getInputStream())
        val request = readLine(input)?.split(' ') ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input)
            if (line.isNullOrEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
        }
        val method = request.getOrElse(0) { "GET" }
        val id = request.getOrNull(1)?.removePrefix("/s/")?.substringBefore('?')
        val out = BufferedOutputStream(socket.getOutputStream(), 65536)
        val up = id?.let { streams[it] }
        if (up == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            return
        }
        up.probe()
        val range = headers["range"]
        val length = up.length
        if (!up.rangeOk || length <= 0) return passThrough(up, range, method, out)

        var from = 0L
        var to = length - 1
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-')
            val b = spec.substringAfter('-', "")
            if (a.isEmpty() && b.isNotEmpty()) {
                from = maxOf(length - b.toLong(), 0)
            } else {
                from = a.toLongOrNull() ?: 0
                if (b.isNotEmpty()) to = minOf(b.toLong(), to)
            }
        }
        if (from >= length) {
            out.write(
                "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$length\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    .toByteArray(),
            )
            out.flush()
            return
        }
        out.write(
            buildString {
                append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                append("Content-Type: ${up.contentType}\r\nAccept-Ranges: bytes\r\nContent-Length: ${to - from + 1}\r\n")
                if (range != null) append("Content-Range: bytes $from-$to/$length\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(),
        )
        if (method != "HEAD") {
            val lastBlock = (to / BLOCK).toInt()
            val first = (from / BLOCK).toInt()
            up.focus(first, minOf(first + AHEAD, lastBlock))
            var pos = from
            while (pos <= to) {
                val i = (pos / BLOCK).toInt()
                for (k in i..minOf(i + AHEAD, lastBlock)) up.block(k)
                val data = try {
                    up.block(i).get(90, TimeUnit.SECONDS)
                } catch (_: ExecutionException) {
                    up.block(i).get(90, TimeUnit.SECONDS)
                }
                val offset = (pos - i * BLOCK).toInt()
                val n = minOf((data.size - offset).toLong(), to - pos + 1).toInt()
                if (n <= 0) break
                out.write(data, offset, n)
                pos += n
            }
        }
        out.flush()
    }

    private fun passThrough(up: Upstream, range: String?, method: String, out: BufferedOutputStream) {
        client.newCall(up.request(range)).execute().use { r ->
            out.write(
                buildString {
                    append("HTTP/1.1 ${r.code} OK\r\n")
                    for (h in listOf("Content-Type", "Content-Length", "Content-Range")) r.header(h)?.let { append("$h: $it\r\n") }
                    append("Connection: close\r\n\r\n")
                }.toByteArray(),
            )
            if (method != "HEAD") r.body?.byteStream()?.copyTo(out, 65536)
            out.flush()
        }
    }
}
