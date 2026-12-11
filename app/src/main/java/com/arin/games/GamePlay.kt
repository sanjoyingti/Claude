package com.arin.games

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebViewAssetLoader

/** What to play on the phone: a one-file HTML prototype from the chat, or the Windows game's own files. */
sealed class GamePlay {
    class Html(val html: String) : GamePlay()
    object Folder : GamePlay()
}

/** Plays an HTML5 game full screen on the phone, before (or without) building it. Back or ✕ closes it. */
@Composable
fun GamePlayDialog(play: GamePlay, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        setBackgroundColor(android.graphics.Color.BLACK)
                        // The game's files are served like a website (https://appassets.androidplatform.net/game/…), so
                        // ES modules, fetch and audio work as they do in the built game.
                        val loader = if (play is GamePlay.Folder) runCatching {
                            WebViewAssetLoader.Builder()
                                .addPathHandler("/game/", WebViewAssetLoader.InternalStoragePathHandler(ctx, GameStudio.winGameDir(ctx)))
                                .build()
                        }.getOrNull() else null
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                                loader?.shouldInterceptRequest(request.url)
                        }
                        when (play) {
                            is GamePlay.Html -> loadDataWithBaseURL("https://appassets.androidplatform.net/", play.html, "text/html", "utf-8", null)
                            else -> loadUrl("https://appassets.androidplatform.net/game/index.html")
                        }
                    }
                },
                onRelease = { it.destroy() },
                modifier = Modifier.fillMaxSize(),
            )
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                Icon(Icons.Filled.Close, contentDescription = "Close the game", tint = Color.White)
            }
        }
    }
}
