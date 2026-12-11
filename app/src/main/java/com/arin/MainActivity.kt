package com.arin

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.arin.app.AppShell
import com.arin.app.Launch
import com.arin.chat.ChatViewModel
import com.arin.design.ArinTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val chat: ChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        wakeHooks()
        showOverLockIfWake(intent)
        // Opened from a share, the widget or a notification (and not a rotation replaying that).
        if (savedInstanceState == null) Launch.handle(intent, chat)
        setContent {
            ArinTheme(chat.theme) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                    // web-ask: the main model's requests to Web AI sites run in hidden pages behind the app.
                    com.arin.webai.WebAskBackground()
                    // Movie Maker's Perchance page (only while it makes pictures), behind the app like the Web AI pages.
                    com.arin.movie.Perchance.Host()
                    androidx.compose.foundation.layout.Box(
                        // While Perchance needs the owner (its human check), Arin's screens step aside so the page shows.
                        (if (com.arin.movie.Perchance.needsYou || com.arin.movie.Perchance.watching) androidx.compose.ui.Modifier.size(0.dp) else androidx.compose.ui.Modifier.fillMaxSize())
                            .background(androidx.compose.material3.MaterialTheme.colorScheme.background),
                    ) { AppShell(chat) }
                    com.arin.movie.Perchance.NeedsYouBar()
                }
            }
        }
    }

    /** Leaving Arin: Web AI sign-ins are saved now, so they're still there next time. */
    override fun onStop() {
        super.onStop()
        com.arin.webai.WebAiStore.saveLogins(this)
    }

    /** Arin was already open. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        showOverLockIfWake(intent)
        Launch.handle(intent, chat)
    }

    /** Wake word: show over the lock screen and turn the screen on, only for this voice session. */
    private fun showOverLockIfWake(intent: android.content.Intent?) {
        if (intent?.action != com.arin.app.Launch.ACTION_WAKE) return
        if (android.os.Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(
            android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
        )
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun wakeHooks() {
        com.arin.app.Launch.onWakeDone = {
            runOnUiThread {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (android.os.Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(false); setTurnScreenOn(false) }
                // Still locked: go back behind the lock screen (nothing of Arin stays visible to others).
                if (com.arin.voice.WakeService.locked(this)) moveTaskToBack(true)
            }
        }
        com.arin.app.Launch.askPermissions = { perms ->
            runOnUiThread { androidx.core.app.ActivityCompat.requestPermissions(this, perms, 7310) }
        }
        // Scheduled tasks: make sure every alarm is set (after an update, say).
        runCatching { com.arin.device.Schedules.rearm(this) }
        com.arin.app.Launch.requestUnlock = {
            runOnUiThread {
                if (android.os.Build.VERSION.SDK_INT >= 26) getSystemService(android.app.KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
            }
        }
        // The wake word listener (if the owner turned it on) runs from the app's start too, not only after a reboot.
        if (com.arin.voice.WakeService.enabled(this) && !com.arin.voice.WakeService.isRunning()) com.arin.voice.WakeService.start(this)
    }
}
