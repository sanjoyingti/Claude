package com.arin.media

import com.arin.builder.Http
import com.arin.chat.FileDeliver
import com.arin.data.MediaItem

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

/** Downloads and caches web images for the chat. */
object ImageLoader {
    private val cache = object : LruCache<String, Bitmap>(20 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun clear() = cache.evictAll()

    suspend fun load(url: String, maxSide: Int = 900): Bitmap? {
        cache.get(url)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(url)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/130 Mobile Safari/537.36")
                    .build()
                Http.client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val bytes = r.body?.bytes() ?: return@use null
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }.getOrNull()?.also { cache.put(url, it) }
        }
    }
}

@Composable
fun NetImage(url: String, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Crop, fallback: String? = null) {
    var bmp by remember(url) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(url, fallback) {
        bmp = ImageLoader.load(url) ?: fallback?.let { ImageLoader.load(it) }
    }
    val b = bmp
    if (b != null) {
        Image(b.asImageBitmap(), contentDescription = null, contentScale = contentScale, modifier = modifier)
    } else {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
    }
}

/** Pictures and videos found on the web or locally, shown under a reply in Chat and Claude Code tabs. */
@Composable
fun MediaRow(items: List<MediaItem>) {
    val images = items.filter { !it.video }
    val videos = items.filter { it.video }
    var viewing by remember { mutableStateOf<MediaItem?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (images.isNotEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(images) { m ->
                    NetImage(
                        m.thumb,
                        modifier = Modifier.size(150.dp).clip(RoundedCornerShape(12.dp)).clickable { viewing = m },
                    )
                }
            }
        }
        videos.forEach { VideoCard(it) }
    }
    viewing?.let { m -> ImageViewer(m, onClose = { viewing = null }) }
}

@Composable
private fun ImageViewer(m: MediaItem, onClose: () -> Unit) {
    val context = LocalContext.current
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = Color.Black, modifier = Modifier.fillMaxSize().clickable { onClose() }) {
            Column(verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                NetImage(m.url, fallback = m.thumb, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxWidth().weight(1f))
                if (m.title.isNotBlank()) Text(m.title, color = Color.White, modifier = Modifier.padding(12.dp), maxLines = 2)
                Row {
                    if (m.source.isNotBlank()) {
                        TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.source))) } }) {
                            Text("Open source", color = Color.White)
                        }
                    }
                    TextButton(onClick = onClose) { Text("Close", color = Color.White) }
                }
            }
        }
    }
}

/** A video result (YouTube, direct mp4/webm, web video, or local file): tap ▶ to play right inside the tab. */
@Composable
fun VideoCard(m: MediaItem) {
    val context = LocalContext.current
    var playing by rememberSaveable(m.url) { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    val id = remember(m.url) { MediaSearch.youtubeId(m.url) }
    val isLocal = remember(m.url) { MediaSearch.isLocalVideo(m.url) }
    val localFile: File? = remember(m.url, isLocal) {
        if (!isLocal) null else FileDeliver.locate(context, m.url.removePrefix("file://"))
    }
    val isDirectUrl = remember(m.url) { MediaSearch.isDirectVideoUrl(m.url) }
    val webPlayUrl = remember(m.url, m.source) {
        if (m.source.startsWith("http://") || m.source.startsWith("https://")) m.source else m.url
    }

    var localThumb by remember(localFile?.path) { mutableStateOf<Bitmap?>(null) }
    if (isLocal && localFile != null && m.thumb.isBlank()) {
        LaunchedEffect(localFile.path) {
            localThumb = withContext(Dispatchers.IO) {
                runCatching {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(localFile.path)
                        mmr.getFrameAtTime(0)
                    } finally {
                        runCatching { mmr.release() }
                    }
                }.getOrNull()
            }
        }
    }

    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black), contentAlignment = Alignment.Center) {
                if (playing && !fullscreen) {
                    when {
                        id != null -> YouTubePlayer(id)
                        isLocal && localFile != null -> LocalVideoPlayer(localFile.path)
                        isLocal -> LocalVideoPlayer(m.url)
                        isDirectUrl -> VideoFilePlayer(m.url)
                        else -> WebVideoPlayer(webPlayUrl)
                    }
                } else if (m.thumb.isNotBlank()) {
                    NetImage(m.thumb, modifier = Modifier.fillMaxSize().clickable { playing = true })
                    Box(
                        Modifier.size(56.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)).clickable { playing = true },
                        contentAlignment = Alignment.Center,
                    ) { Text("▶", color = Color.White, style = MaterialTheme.typography.headlineSmall) }
                } else if (localThumb != null) {
                    Image(
                        localThumb!!.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().clickable { playing = true },
                    )
                    Box(
                        Modifier.size(56.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)).clickable { playing = true },
                        contentAlignment = Alignment.Center,
                    ) { Text("▶", color = Color.White, style = MaterialTheme.typography.headlineSmall) }
                } else {
                    Box(
                        Modifier.fillMaxSize().background(Color.Black).clickable { playing = true },
                        contentAlignment = Alignment.Center,
                    ) { Text("▶  Play video", color = Color.White, style = MaterialTheme.typography.titleMedium) }
                }
            }
            Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    m.title.ifBlank { m.url.substringAfterLast('/').substringBefore('?') },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                if (playing) {
                    TextButton(onClick = { fullscreen = true }) { Text("Full") }
                    TextButton(onClick = { playing = false }) { Text("Stop") }
                }
                if (!isLocal) {
                    TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.url))) } }) {
                        Text(if (id != null) "YouTube" else "Open")
                    }
                } else if (localFile != null) {
                    TextButton(onClick = { FileDeliver.openFile(context, localFile.path) }) { Text("Open") }
                }
            }
        }
    }

    if (fullscreen) {
        Dialog(onDismissRequest = { fullscreen = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Column(Modifier.fillMaxSize().background(Color.Black)) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        m.title.ifBlank { "Video" },
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { fullscreen = false }) { Text("Close", color = Color.White) }
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    when {
                        id != null -> YouTubePlayer(id)
                        isLocal && localFile != null -> LocalVideoPlayer(localFile.path)
                        isLocal -> LocalVideoPlayer(m.url)
                        isDirectUrl -> VideoFilePlayer(m.url)
                        else -> WebVideoPlayer(webPlayUrl)
                    }
                }
            }
        }
    }
}

/** Plays a local video file (.mp4, .webm, .mkv…) directly inside the tab using Android's native VideoView + MediaController. */
@Composable
private fun LocalVideoPlayer(pathOrUri: String) {
    AndroidView(
        factory = { ctx ->
            val container = FrameLayout(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            }
            val vv = VideoView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    gravity = android.view.Gravity.CENTER
                }
                val controller = MediaController(ctx)
                controller.setAnchorView(container)
                setMediaController(controller)
                setOnErrorListener { _, _, _ -> true }
                setOnPreparedListener { mp ->
                    mp.isLooping = false
                    start()
                }
                if (pathOrUri.startsWith("content://") || pathOrUri.startsWith("file://")) {
                    setVideoURI(Uri.parse(pathOrUri))
                } else {
                    setVideoPath(pathOrUri)
                }
            }
            container.addView(vv)
            container.tag = vv
            container
        },
        onRelease = { container ->
            runCatching { (container.tag as? VideoView)?.stopPlayback() }
        },
        modifier = Modifier.fillMaxSize(),
    )
}

/** Plays a direct video URL (mp4, webm, m3u8…) in the tab with HTML5 video controls. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun VideoFilePlayer(url: String) {
    val safe = url.replace("\"", "%22").replace("<", "%3C")
    val html = """
        <html><body style="margin:0;background:#000;overflow:hidden">
        <video src="$safe" controls autoplay playsinline style="position:absolute;top:0;left:0;width:100%;height:100%;background:#000"></video>
        </body></html>
    """.trimIndent()
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                webChromeClient = WebChromeClient()
                webViewClient = object : android.webkit.WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                        if (!request.isForMainFrame) return false
                        runCatching { view.context.startActivity(Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        return true
                    }
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        MediaKeepAlive.detach(view); runCatching { (view.parent as? ViewGroup)?.removeView(view); view.destroy() }; return true
                    }
                }
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                MediaKeepAlive.attach(this)
                loadDataWithBaseURL(url, html, "text/html", "utf-8", null)
            }
        },
        onRelease = { MediaKeepAlive.detach(it); it.destroy() },
        modifier = Modifier.fillMaxSize(),
    )
}

/** Plays a web video page or embed URL (Vimeo, Dailymotion, web video sites) directly inside the tab. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebVideoPlayer(url: String) {
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                settings.userAgentString = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130 Mobile Safari/537.36"
                webChromeClient = WebChromeClient()
                webViewClient = object : android.webkit.WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                        val scheme = request.url?.scheme?.lowercase()
                        // Keep http/https navigation inside the inline player so video redirects play in-tab.
                        return scheme != "http" && scheme != "https"
                    }
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        MediaKeepAlive.detach(view); runCatching { (view.parent as? ViewGroup)?.removeView(view); view.destroy() }; return true
                    }
                }
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setLayerType(View.LAYER_TYPE_HARDWARE, null)
                MediaKeepAlive.attach(this)
                loadUrl(url)
            }
        },
        onRelease = { MediaKeepAlive.detach(it); it.destroy() },
        modifier = Modifier.fillMaxSize(),
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun YouTubePlayer(id: String) {
    val html = """
        <html><body style="margin:0;background:#000;overflow:hidden">
        <iframe width="100%" height="100%" style="position:absolute;top:0;left:0;border:0"
          src="https://www.youtube.com/embed/$id?autoplay=1&playsinline=1&rel=0"
          referrerpolicy="strict-origin-when-cross-origin"
          allow="autoplay; encrypted-media; picture-in-picture; fullscreen" allowfullscreen></iframe>
        </body></html>
    """.trimIndent()
    AndroidView(
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                settings.userAgentString = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130 Mobile Safari/537.36"
                webChromeClient = WebChromeClient()
                webViewClient = object : android.webkit.WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                        if (!request.isForMainFrame) return false
                        runCatching { view.context.startActivity(Intent(Intent.ACTION_VIEW, request.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        return true
                    }
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        MediaKeepAlive.detach(view); runCatching { (view.parent as? ViewGroup)?.removeView(view); view.destroy() }; return true
                    }
                }
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                MediaKeepAlive.attach(this)
                loadDataWithBaseURL("https://www.youtube.com", html, "text/html", "utf-8", null)
            }
        },
        onRelease = { MediaKeepAlive.detach(it); it.destroy() },
        modifier = Modifier.fillMaxSize(),
    )
}
