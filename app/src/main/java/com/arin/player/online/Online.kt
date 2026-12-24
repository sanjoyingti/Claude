package com.arin.player.online

import android.content.Context
import android.net.Uri
import com.arin.player.data.Settings
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private val NETWORK_SCHEMES = setOf("http", "https", "rtsp", "rtmp", "mms", "udp", "rtp")

fun isNetworkUri(uri: Uri): Boolean = uri.scheme?.lowercase(Locale.ROOT) in NETWORK_SCHEMES

/** What the user asked to play. [direct] = the link is the video itself, not a web page. */
data class PlayRequest(val uri: Uri, val headers: Map<String, String> = emptyMap(), val direct: Boolean = false)

data class ResolvedMedia(val videoUrl: String, val audioUrl: String?, val headers: Map<String, String>, val title: String?)

/** Something that can be opened right away: a file on the phone or a direct stream. */
data class PlaybackSource(
    val uri: Uri,
    val audioUri: Uri?,
    val headers: Map<String, String>,
    val title: String,
    /** Stays the same for the same video, so finished subtitles are found again. */
    val cacheId: String,
) {
    val isLocal: Boolean get() = !isNetworkUri(uri)
}

/** What to open for a request; a web page link is looked up first, which can take some seconds. */
suspend fun sourceFor(ctx: Context, request: PlayRequest, title: (Uri) -> String): PlaybackSource {
    val uri = request.uri
    val host = uri.host?.removePrefix("www.")?.removePrefix("m.") ?: "the website"
    if (!isNetworkUri(uri)) return PlaybackSource(uri, null, emptyMap(), title(uri), uri.toString())
    if (request.direct || OnlineResolver.looksDirect(uri)) {
        return PlaybackSource(uri, null, request.headers, Uri.decode(uri.lastPathSegment ?: host), uri.toString())
    }
    val m = OnlineResolver.resolve(ctx, uri.toString())
    val id = "${uri.buildUpon().clearQuery().build()}?${uri.getQueryParameter("v").orEmpty()}"
    return PlaybackSource(Uri.parse(m.videoUrl), m.audioUrl?.let(Uri::parse), m.headers, m.title ?: host, id)
}

/** Turns web page links (YouTube and 1000+ sites) into streams with the bundled yt-dlp. */
object OnlineResolver {
    private const val CACHE_MS = 2 * 60 * 60 * 1000L
    private const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val FORMAT =
        "bv*[height<=1080][vcodec!^=av01]+ba[ext=m4a]/bv*[height<=1080][vcodec!^=av01]+ba/bv*[height<=1080]+ba/b[height<=1080]/b"
    private val MEDIA_EXT = setOf(
        "mp4", "m4v", "mkv", "webm", "mov", "avi", "flv", "ts", "m3u8", "mpd", "3gp", "wmv", "mpg", "mpeg", "ogv",
        "mp3", "m4a", "aac", "ogg", "opus", "wav",
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val initLock = Mutex()
    @Volatile private var ready = false
    private val cache = ConcurrentHashMap<String, Pair<Long, ResolvedMedia>>()
    val engineStatus = MutableStateFlow("")

    fun looksDirect(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != null && scheme != "http" && scheme != "https") return true
        return uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase(Locale.ROOT) in MEDIA_EXT
    }

    private suspend fun ensureInit(ctx: Context) = withContext(Dispatchers.IO) {
        initLock.withLock {
            if (!ready) {
                YoutubeDL.getInstance().init(ctx.applicationContext)
                ready = true
            }
        }
    }

    suspend fun resolve(ctx: Context, url: String): ResolvedMedia {
        cache[url]?.let { (at, media) -> if (System.currentTimeMillis() - at < CACHE_MS) return media }
        return resolveFresh(ctx, url).also { cache[url] = System.currentTimeMillis() to it }
    }

    private suspend fun resolveFresh(ctx: Context, url: String): ResolvedMedia = withContext(Dispatchers.IO) {
        ensureInit(ctx)
        val request = YoutubeDLRequest(url)
            .addOption("-f", FORMAT)
            .addOption("--no-playlist")
            .addOption("--no-warnings")
            .addOption("--socket-timeout", "15")
        val info = YoutubeDL.getInstance().getInfo(request)
        val formats = info.requestedFormats
        val video: String?
        var audio: String? = null
        val headers: Map<String, String>
        if (formats != null && formats.size >= 2) {
            val v = formats.firstOrNull { it.vcodec != null && it.vcodec != "none" } ?: formats[0]
            video = v.url ?: v.manifestUrl
            audio = formats.firstOrNull { it !== v }?.url
            headers = v.httpHeaders ?: info.httpHeaders ?: emptyMap()
        } else {
            video = info.url ?: info.manifestUrl
            headers = info.httpHeaders ?: emptyMap()
        }
        ResolvedMedia(video ?: error("No playable video found on this page"), audio, headers, info.title)
    }

    fun friendlyError(e: Throwable): String {
        val lines = generateSequence(e) { it.cause }.mapNotNull { it.message }.joinToString("\n").lines()
        val line = lines.lastOrNull { "ERROR" in it } ?: lines.firstOrNull { it.isNotBlank() } ?: "Unknown error"
        return line.replace(Regex("^.*?ERROR:\\s*(\\[[^\\]]+\\]\\s*)?([\\w-]+:\\s*)?"), "").take(220)
    }

    /** Sites change often, so yt-dlp refreshes itself once a day. */
    fun updateInBackground(ctx: Context) {
        val app = ctx.applicationContext
        val settings = Settings(app)
        scope.launch {
            if (System.currentTimeMillis() - settings.ytdlpUpdated < DAY_MS) runCatching { ensureInit(app) }
            else runCatching { updateNow(app) }.onSuccess { settings.ytdlpUpdated = System.currentTimeMillis() }
        }
    }

    suspend fun updateNow(ctx: Context): String = withContext(Dispatchers.IO) {
        try {
            engineStatus.value = "Updating…"
            ensureInit(ctx)
            val result = YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.STABLE)
            val version = version(ctx)
            engineStatus.value =
                if (result == YoutubeDL.UpdateStatus.DONE) "Updated to $version" else "Up to date ($version)"
            engineStatus.value
        } catch (e: Exception) {
            engineStatus.value = "Update failed: ${e.message ?: "no connection"}"
            throw e
        }
    }

    fun version(ctx: Context): String =
        runCatching { YoutubeDL.getInstance().versionName(ctx.applicationContext) }.getOrNull() ?: "built-in"
}
