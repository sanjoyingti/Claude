package com.arin.player.ui

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.arin.player.online.PlaybackSource
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** VLC playback of one video: opening, exact seeking, starting again when a stream breaks off, and mute. */
class PlayerControl(private val ctx: Context, private val source: PlaybackSource, private val resumeAt: Long = 0) {
    private val libVlc = LibVLC(ctx, arrayListOf("--audio-time-stretch", "--avcodec-skiploopfilter=0"))
    val player = MediaPlayer(libVlc)
    val layout = VLCVideoLayout(ctx)

    var playing by mutableStateOf(false)
        private set
    var posMs by mutableLongStateOf(0L)
        private set
    var lenMs by mutableLongStateOf(0L)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var hint by mutableStateOf<String?>(null)
    var muted by mutableStateOf(sessionMuted)
        private set
    var onEnded: () -> Unit = {}

    /** The video is being brought back to where it was. */
    var resuming = false
        private set

    private var released = false
    private var repainting = false
    private var left = false
    private var videoTrack = -1
    @Volatile private var pictures = 0
    private var pfd: ParcelFileDescriptor? = null
    private var pendingSeek = -1L
    private var seekAt = 0L
    private var seekRetried = false
    private var lastGood = 0L
    private var recoveries = 0

    // VLC tells the time only a few times a second; in between it is counted on, so short lines are not missed
    private var vlcTime = -1L
    private var vlcTimeAt = 0L

    fun open() {
        player.attachViews(layout, null, false, false)
        player.setEventListener(::onEvent)
        val media = newMedia()
        if (media == null) {
            error = "Can't open this file"
            return
        }
        if (resumeAt > 1000) {
            resuming = true
            posMs = resumeAt
            media.addOption(":start-time=${resumeAt / 1000}")
            player.setVolume(0)
        }
        play(media)
        if (resuming) waitForPicture(System.currentTimeMillis())
    }

    /** After Android ended the app: the video comes back at its moment, silent and paused, like the user left it. */
    private fun waitForPicture(began: Long) {
        layout.postDelayed({
            if (released || !resuming) return@postDelayed
            val waited = System.currentTimeMillis() - began
            if (left || waited > 20_000 || (pictures > 0 && lenMs > 0 && player.time >= resumeAt - 1500)) {
                if (!left) player.pause()
                resuming = false
                layout.postDelayed({ if (!released && !muted) player.setVolume(100) }, 200)
            } else {
                player.setVolume(0)
                waitForPicture(began)
            }
        }, 100)
    }

    private fun goOn() {
        if (!resuming) return
        resuming = false
        if (!muted) player.setVolume(100)
    }

    private fun play(media: Media) {
        media.setHWDecoderEnabled(true, false)
        player.media = media
        media.release()
        player.play()
    }

    fun release() {
        released = true
        player.setEventListener(null)
        player.stop()
        player.detachViews()
        player.release()
        libVlc.release()
        runCatching { pfd?.close() }
    }

    fun stopRepaint() {
        if (!repainting) return
        repainting = false
        if (!muted) player.setVolume(100)
    }

    fun togglePlay() = if (resuming) {
        goOn()
    } else if (repainting) {
        // Play was pressed during the short silent start: simply go on
        stopRepaint()
    } else if (player.isPlaying) player.pause() else player.play()

    fun setMute(on: Boolean) {
        muted = on
        sessionMuted = on
        player.setVolume(if (on) 0 else 100)
    }

    /** The sound output is created anew after seeking and at the start; it must not come back loud. */
    private fun keepMuted() {
        if (muted && player.volume != 0) player.setVolume(0)
    }

    private fun newMedia(): Media? {
        if (!source.isLocal) {
            val media = Media(libVlc, source.uri)
            media.addOption(if (source.uri.host == "127.0.0.1") ":network-caching=1200" else ":network-caching=2500")
            media.addOption(":http-reconnect")
            source.audioUri?.let { media.addOption(":input-slave=$it") }
            source.headers.forEach { (k, v) ->
                when (k.lowercase(Locale.ROOT)) {
                    "user-agent" -> media.addOption(":http-user-agent=$v")
                    "referer" -> media.addOption(":http-referrer=$v")
                }
            }
            return media
        }
        localPath(ctx, source.uri)?.let { return Media(libVlc, it) }
        runCatching { pfd?.close() }
        val fd = runCatching { ctx.contentResolver.openFileDescriptor(source.uri, "r") }.getOrNull() ?: return null
        pfd = fd
        if (runCatching { Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_CUR) }.isFailure) {
            hint = "The app this video was opened from doesn't allow jumping ahead. Open it from your Files / Gallery app instead for full seeking."
        }
        return Media(libVlc, fd.fileDescriptor)
    }

    private fun restartAt(ms: Long) {
        if (recoveries >= 4) {
            error = "This video stopped responding. Try again or open it from another app."
            return
        }
        recoveries++
        pendingSeek = ms
        seekAt = System.currentTimeMillis()
        seekRetried = true
        newMedia()?.let(::play)
    }

    fun seekTo(ms: Long) {
        stopRepaint()
        goOn()
        val length = if (lenMs > 0) lenMs else player.length
        val t = ms.coerceIn(0, if (length > 2000) length - 1500 else Long.MAX_VALUE)
        posMs = t
        vlcTime = -1
        pendingSeek = t
        seekAt = System.currentTimeMillis()
        seekRetried = false
        if (player.isSeekable || player.media == null) player.time = t else restartAt(t)
        if (!player.isPlaying) player.play()
    }

    /** The app is minimised: VLC gives its picture back, like in VLC's own app. The sound stops too. */
    fun leave() {
        stopRepaint()
        player.pause()
        if (left) return
        left = true
        if (player.videoTrack >= 0) videoTrack = player.videoTrack
        player.setVideoTrack(-1)
        player.detachViews()
        pictures = 0
    }

    /** Back in the app. The picture comes back at the same moment, and the video stays paused. */
    fun comeBack() {
        if (!left || released) return
        left = false
        player.attachViews(layout, null, false, false)
        layout.postDelayed({
            if (!released && !left) {
                if (videoTrack >= 0) player.setVideoTrack(videoTrack)
                repaint()
            }
        }, 300)
    }

    /**
     * VLC draws again only from the next key frame. So the video is started without sound at the same moment and
     * paused as soon as the picture is there.
     */
    private fun repaint() {
        if (repainting || !source.isLocal || player.isPlaying || pendingSeek >= 0) return
        if (lenMs <= 0 || posMs >= lenMs - 3000 || !player.isSeekable) return
        val at = posMs
        val began = System.currentTimeMillis()
        repainting = true
        player.setVolume(0)
        player.play()
        layout.postDelayed({
            if (!released && repainting) {
                if (videoTrack >= 0 && player.videoTrack < 0) player.setVideoTrack(videoTrack)
                player.time = at
            }
        }, 200)
        fun check() {
            if (released || !repainting) return
            val waited = System.currentTimeMillis() - began
            if ((pictures > 0 && waited > 800) || waited > 3000) {
                player.pause()
                repainting = false
                layout.postDelayed({ if (!released && !muted) player.setVolume(100) }, 200)
            } else {
                layout.postDelayed(::check, 50)
            }
        }
        layout.postDelayed(::check, 400)
    }

    private fun onEvent(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Vout -> pictures = e.voutCount
            MediaPlayer.Event.LengthChanged -> if (e.lengthChanged > 0) lenMs = e.lengthChanged
            MediaPlayer.Event.Playing -> {
                playing = true
                keepMuted()
                if (pendingSeek >= 0 && abs(player.time - pendingSeek) > 3000) player.time = pendingSeek
            }
            MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> playing = false
            MediaPlayer.Event.EndReached -> {
                playing = false
                val at = if (pendingSeek >= 0) pendingSeek else lastGood
                // the end long before the end: the stream broke off
                if (lenMs > 0 && at < lenMs - 8000) restartAt(at) else onEnded()
            }
            MediaPlayer.Event.EncounteredError -> {
                val at = if (pendingSeek >= 0) pendingSeek else lastGood
                if (recoveries < 3 && (lenMs > 0 || at > 0)) restartAt(at) else error = "This video couldn't be played"
            }
            MediaPlayer.Event.TimeChanged -> {
                val t = e.timeChanged
                if (pendingSeek >= 0 && abs(t - pendingSeek) < 4000) {
                    pendingSeek = -1
                    recoveries = 0
                }
                if (pendingSeek < 0 && t > 0) lastGood = t
            }
        }
    }

    /** Called many times a second while the player is open. */
    fun tick() {
        val t = player.time
        val now = System.nanoTime() / 1_000_000
        if (t != vlcTime) {
            vlcTime = t
            vlcTimeAt = now
        }
        if (resuming && t < resumeAt - 1500) {
            if (lenMs <= 0 && player.length > 0) lenMs = player.length
            return
        }
        val jumping = pendingSeek >= 0 && abs(t - pendingSeek) > 3000 && System.currentTimeMillis() - seekAt < 8000
        if (t >= 0 && !jumping) {
            val counted = if (playing) t + ((now - vlcTimeAt) * player.rate).toLong().coerceIn(0, 400) else t
            // never step back a little when VLC's own time arrives
            posMs = if (playing && counted < posMs && posMs - counted < 400) posMs else counted
        }
        if (lenMs <= 0 && player.length > 0) lenMs = player.length
        keepMuted()
    }

    /** Watches whether a jump really happened; tries again, then reopens the video there. */
    fun checkSeek() {
        val target = pendingSeek
        if (target < 0) return
        val waited = System.currentTimeMillis() - seekAt
        if (abs(player.time - target) < 4000) {
            pendingSeek = -1
            recoveries = 0
        } else if (waited > 3000 && !seekRetried) {
            seekRetried = true
            player.time = target
        } else if (waited > 7000) {
            restartAt(target)
        }
    }

    private companion object {
        /** Mute stays on for the next video, until the app is closed. */
        var sessionMuted = false
    }
}

private fun localPath(ctx: Context, uri: Uri): String? = runCatching {
    if (uri.scheme == "file") return uri.path?.takeIf { File(it).canRead() }
    @Suppress("DEPRECATION")
    ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }?.takeIf { File(it).canRead() }
}.getOrNull()

fun displayName(ctx: Context, uri: Uri): String = runCatching {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull() ?: uri.lastPathSegment ?: "Video"

fun fmt(ms: Long): String {
    val s = maxOf(ms / 1000, 0)
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}
