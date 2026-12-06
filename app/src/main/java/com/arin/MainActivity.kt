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
        Launch.handle(intent, chat)
    }
}
