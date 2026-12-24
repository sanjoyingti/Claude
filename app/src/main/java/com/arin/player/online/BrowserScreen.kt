package com.arin.player.online

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.arin.player.ui.Accent
import org.json.JSONArray
import org.json.JSONTokener
import java.util.Locale

private data class FoundVideo(val url: String, val pageUrl: String, val label: String)

private val MEDIA_HINTS =
    Regex("\\.(m3u8|mpd|mp4|m4v|webm|mkv|mov|flv)(\\?|$)|/videoplayback\\?|mime=video", RegexOption.IGNORE_CASE)
private val SEGMENT_HINTS =
    Regex("\\.(ts|m4s|aac|m4a)(\\?|$)|/seg-|/segment|/chunk|range=", RegexOption.IGNORE_CASE)

/** A plain browser that lists the videos it notices on the page. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(startUrl: String, onPlay: (PlayRequest) -> Unit, onClose: () -> Unit) {
    var address by remember { mutableStateOf(startUrl) }
    var progress by remember { mutableIntStateOf(0) }
    val found = remember { mutableStateListOf<FoundVideo>() }
    var web by remember { mutableStateOf<WebView?>(null) }

    fun addFound(url: String, page: String) {
        if (url.startsWith("blob:") || url.startsWith("data:") || found.any { it.url == url }) return
        val uri = Uri.parse(url)
        val kind = when {
            ".m3u8" in url -> "Stream (HLS)"
            ".mpd" in url -> "Stream (DASH)"
            else -> uri.lastPathSegment?.substringAfterLast('.', "")?.uppercase(Locale.ROOT)?.take(4)
                ?.takeIf { it.isNotBlank() } ?: "Video"
        }
        found.add(0, FoundVideo(url, page, "$kind · ${uri.host.orEmpty()}"))
    }

    BackHandler { web?.let { if (it.canGoBack()) it.goBack() else onClose() } ?: onClose() }
    DisposableEffect(Unit) { onDispose { web?.destroy() } }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close") }
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    modifier = Modifier.weight(1f),
                    textStyle = MaterialTheme.typography.bodySmall,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = {
                        val u = address.trim().let { if ("://" in it) it else "https://$it" }
                        found.clear()
                        web?.loadUrl(u)
                    }),
                    singleLine = true,
                )
                IconButton(onClick = {
                    found.clear()
                    web?.reload()
                }) { Icon(Icons.Filled.Refresh, "Reload") }
            }
            if (progress in 1..99) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
            Box(Modifier.weight(1f).fillMaxWidth()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { c ->
                        WebView(c).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) {
                                    progress = newProgress
                                    if (newProgress == 100) scanVideoTags(view) { addFound(it, view.url ?: startUrl) }
                                }
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                    val u = request.url.toString()
                                    if (MEDIA_HINTS.containsMatchIn(u) && !SEGMENT_HINTS.containsMatchIn(u)) {
                                        val page = request.requestHeaders["Referer"] ?: startUrl
                                        view.post { addFound(u, page) }
                                    }
                                    return null
                                }

                                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                    address = url
                                }
                            }
                            loadUrl(startUrl)
                            web = this
                        }
                    },
                )
            }
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(12.dp)) {
                Text(
                    if (found.isEmpty()) "Looking for videos… start the video on the page if nothing appears"
                    else "Videos found on this page (${found.size}) — tap to play in Arin player",
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                )
                if (found.isNotEmpty()) {
                    LazyColumn(Modifier.heightIn(max = 180.dp)) {
                        items(found, key = { it.url }) { v ->
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    val headers = buildMap {
                                        put("Referer", v.pageUrl)
                                        web?.settings?.userAgentString?.let { put("User-Agent", it) }
                                    }
                                    onPlay(PlayRequest(Uri.parse(v.url), headers, direct = true))
                                }.padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Filled.PlayCircle, null, Modifier.size(28.dp), tint = Accent)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(v.label, fontSize = 14.sp)
                                    Text(
                                        v.url, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                        fontSize = 11.sp, overflow = TextOverflow.Ellipsis, maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun scanVideoTags(web: WebView, onFound: (String) -> Unit) {
    val js = """(function(){
  var out=[];
  document.querySelectorAll('video, video source, source[type^="video"]').forEach(function(v){
    var s=v.currentSrc||v.src; if(s && s.indexOf('blob:')!==0) out.push(s);
  });
  return JSON.stringify(out);
})()"""
    web.evaluateJavascript(js) { result ->
        runCatching {
            val a = JSONArray(JSONTokener(result).nextValue() as String)
            for (i in 0 until a.length()) onFound(a.getString(i))
        }
    }
}
