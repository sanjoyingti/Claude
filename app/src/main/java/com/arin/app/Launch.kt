package com.arin.app

import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.arin.chat.ChatViewModel

/**
 * Handles how Arin was opened from outside: another app's Share button, the home-screen
 * widget, or a "reply finished" notification.
 */
object Launch {
    const val ACTION_NEW_CHAT = "com.arin.NEW_CHAT"
    const val ACTION_VOICE = "com.arin.VOICE"
    /** The owner's wake word was heard (WakeService): voice mode opens, over the lock screen if locked. */
    const val ACTION_WAKE = "com.arin.WAKE"
    const val EXTRA_WAKE_COMMAND = "wake_command"
    /** What was said right after the wake word ("set an alarm for six"): voice mode answers it at once. */
    @Volatile var wakeCommand: String = ""

    /** True while a voice session started by the wake word is open (closing it returns to the lock screen). */
    @Volatile var wakeOpen = false
    /** Set by MainActivity: hides Arin again behind the lock screen after a wake-word session. */
    var onWakeDone: (() -> Unit)? = null
    /** Set by MainActivity: shows Android's permission pop-up (phone actions ask only for what they need). */
    var askPermissions: ((Array<String>) -> Unit)? = null
    /** Set by MainActivity: asks Android to unlock (fingerprint / face / PIN) for a task that needs another app. */
    var requestUnlock: (() -> Unit)? = null

    /** Goes up each time something arrives, so the shell switches to Chat. */
    var count by mutableIntStateOf(0)
        private set

    /** Set by the widget's mic button; Chat opens voice mode and clears it. */
    var voicePending by mutableStateOf(false)

    fun handle(intent: Intent?, chat: ChatViewModel) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> share(intent, chat)
            ACTION_NEW_CHAT -> { chat.newChat(); count++ }
            ACTION_VOICE -> { chat.newChat(); voicePending = true; count++ }
            // Wake word: its own new tab (never mixed into another tab), straight into voice mode.
            ACTION_WAKE -> {
                wakeOpen = true
                wakeCommand = intent.getStringExtra(EXTRA_WAKE_COMMAND).orEmpty().trim()
                chat.newChat(); voicePending = true; count++
            }
            else -> intent.getStringExtra(ReplyService.EXTRA_CHAT_ID)?.let { id -> chat.open(id); count++ }
        }
    }

    private fun share(intent: Intent, chat: ChatViewModel) {
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(stream(intent))
            else -> streams(intent)
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (uris.isEmpty() && text.isEmpty()) return
        if (uris.isNotEmpty()) chat.attach(uris)
        if (text.isNotEmpty()) chat.sharedText = text
        count++
    }

    @Suppress("DEPRECATION")
    private fun stream(intent: Intent): Uri? = intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri

    @Suppress("DEPRECATION")
    private fun streams(intent: Intent): List<Uri> = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
}
