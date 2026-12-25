package com.arin.player

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.arin.player.data.Session
import com.arin.player.online.BrowserScreen
import com.arin.player.online.OnlineResolver
import com.arin.player.online.PlayRequest
import com.arin.player.ui.ArinTheme
import com.arin.player.ui.HomeScreen
import com.arin.player.ui.InterruptionDialog
import com.arin.player.ui.PlayerScreen
import com.arin.player.ui.SettingsScreen
import com.arin.player.update.UpdateDialog
import com.arin.player.update.Updater
import com.arin.player.vr.KeyRouter

class MainActivity : ComponentActivity() {
    private var playRequest by mutableStateOf<PlayRequest?>(null)
    private var browserUrl by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val again = savedInstanceState != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        // a video that was just handed over wins; else the one that was open when Android ended or recreated the app
        playRequest = (if (again) null else uriFrom(intent)?.let { PlayRequest(it) }) ?: Session(this).toRestore()
        Session.watchCrashes(this)
        Updater.check(silent = true)
        OnlineResolver.updateInBackground(this)
        setContent {
            ArinTheme {
                var settingsOpen by remember { mutableStateOf(false) }
                var settingsVersion by remember { mutableIntStateOf(0) }
                var interruption by remember { mutableStateOf(Session.newInterruption(this@MainActivity)) }
                interruption?.let { InterruptionDialog(it) { interruption = null } }
                Box(Modifier.fillMaxSize()) {
                    val request = playRequest
                    val site = browserUrl
                    // before the player, so its own Back handling (VR) comes first
                    BackHandler(request != null && !settingsOpen) { closePlayer() }
                    if (request != null) {
                        key(request) {
                            PlayerScreen(
                                request, settingsVersion, settingsOpen,
                                onBack = { closePlayer() },
                                onSettings = { settingsOpen = true },
                                onFindInBrowser = {
                                    closePlayer()
                                    browserUrl = it
                                },
                            )
                        }
                    } else if (site != null) {
                        BrowserScreen(site, onPlay = { playRequest = it }, onClose = { browserUrl = null })
                    } else {
                        HomeScreen(
                            onOpen = { playRequest = PlayRequest(it) },
                            onBrowse = { browserUrl = it },
                            onSettings = { settingsOpen = true },
                            settingsVersion = settingsVersion,
                        )
                    }
                    if (settingsOpen) {
                        SettingsScreen(onClose = {
                            settingsOpen = false
                            settingsVersion++
                        })
                    }
                    UpdateDialog()
                }
            }
        }
    }

    private fun closePlayer() {
        playRequest = null
        Session(this).close()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        KeyRouter.handler?.invoke(event) == true || super.dispatchKeyEvent(event)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        uriFrom(intent)?.let {
            browserUrl = null
            playRequest = PlayRequest(it)
        }
    }

    private fun uriFrom(i: Intent?): Uri? = when (i?.action) {
        Intent.ACTION_VIEW -> i.data
        Intent.ACTION_SEND -> {
            @Suppress("DEPRECATION")
            val stream = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            stream ?: i.getStringExtra(Intent.EXTRA_TEXT)
                ?.let { Regex("(https?|rtsp|rtmp)://\\S+").find(it)?.value }?.let(Uri::parse)
        }
        else -> null
    }
}
