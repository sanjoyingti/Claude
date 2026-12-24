package com.arin.player.vr

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.arin.player.data.Settings
import com.arin.player.data.VrFormat
import org.videolan.libvlc.MediaPlayer
import java.util.Locale

/** Works out from the file name whether a video is 3D, 180° or 360°. */
fun detectFormat(title: String): VrFormat {
    val t = title.lowercase(Locale.ROOT)
    fun has(pattern: String) = Regex(pattern).containsMatchIn(t)
    return when {
        "180" in t && ("vr" in t || "sbs" in t || "lr" in t) -> VrFormat.HALF180_SBS
        "360" in t && has("\\b(tb|ou|top.?bottom|3d)\\b") -> VrFormat.SPHERE360_TB
        "360" in t -> VrFormat.SPHERE360
        has("\\b(h?sbs|side.?by.?side|3d.?lr|lr)\\b") -> VrFormat.SBS
        has("\\b(h?tab|h?ou|top.?bottom|over.?under)\\b") -> VrFormat.TB
        else -> VrFormat.FLAT
    }
}

@Composable
fun VrScreen(
    player: MediaPlayer,
    title: String,
    posMs: Long,
    lenMs: Long,
    playing: Boolean,
    subtitle: String,
    subtitlesOn: Boolean,
    onToggleSubtitles: () -> Unit,
    onSeek: (Long) -> Unit,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val settings = remember { Settings(context) }
    val actions = remember {
        object : VrActions {
            override fun seekBy(deltaMs: Long) = onSeek((player.time + deltaMs).coerceAtLeast(0))
            override fun seekTo(ms: Long) = onSeek(ms)
            override fun togglePlay() = if (player.isPlaying) player.pause() else player.play()
            override fun toggleSubtitles() = onToggleSubtitles()
            override fun exit() = onExit()
        }
    }
    val renderer = remember {
        val format = settings.vrFormat.takeIf { it != VrFormat.AUTO } ?: detectFormat(title)
        val config = VrConfig(
            format, settings.vrScreenScale, settings.vrIpdMm, settings.vrLensCorrection, settings.vrTiltSeek,
            settings.vrScreenPitch,
        )
        VrRenderer(context, config, actions).apply {
            onConfigChanged = { c ->
                settings.vrScreenScale = c.screenScale
                settings.vrIpdMm = c.ipdMm
                settings.vrLensCorrection = c.lensCorrection
                settings.vrTiltSeek = c.tiltSeek
                settings.vrScreenPitch = c.screenPitch
                settings.vrFormat = c.format
            }
            onSurfaceReady = { st -> showVideoOn(player, st, this) }
        }
    }
    SideEffect {
        renderer.posMs = posMs
        renderer.lenMs = lenMs
        renderer.playing = playing
        renderer.subtitle = if (subtitlesOn) subtitle else ""
        renderer.subtitlesOn = subtitlesOn
    }
    DisposableEffect(Unit) {
        val previousOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        renderer.start()
        val voice = if (settings.vrVoice) {
            VoiceCommands(context) { cmd ->
                when (cmd) {
                    is VoiceCommand.Seek -> {
                        actions.seekBy(cmd.deltaMs)
                        renderer.showOsd(VrRenderer.seekLabel(cmd.deltaMs))
                    }
                    VoiceCommand.Play -> {
                        if (!player.isPlaying) player.play()
                        renderer.showOsd("▶  Playing")
                    }
                    VoiceCommand.Pause -> {
                        if (player.isPlaying) player.pause()
                        renderer.showOsd("⏸  Paused")
                    }
                    VoiceCommand.Exit -> onExit()
                    VoiceCommand.Recenter -> {
                        renderer.recenter()
                        renderer.showOsd("◎  Recentred")
                    }
                    VoiceCommand.Subtitles -> onToggleSubtitles()
                }
            }.also { it.start() }
        } else null
        var lastSeekAt = 0L
        KeyRouter.handler = handler@{ e ->
            fun onRelease(action: () -> Unit): Boolean {
                if (e.action == KeyEvent.ACTION_UP) action()
                return true
            }

            fun seek(delta: Long): Boolean {
                if (e.action != KeyEvent.ACTION_DOWN) return true
                if (e.repeatCount > 0 && e.eventTime - lastSeekAt < 400) return true
                lastSeekAt = e.eventTime
                actions.seekBy(delta)
                renderer.showOsd(VrRenderer.seekLabel(delta))
                return true
            }
            when (e.keyCode) {
                KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_HEADSETHOOK,
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER,
                -> onRelease(renderer::onTap)
                KeyEvent.KEYCODE_BUTTON_Y -> onRelease(renderer::recenter)
                KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BUTTON_B -> onRelease(onExit)
                KeyEvent.KEYCODE_MEDIA_PLAY -> onRelease { player.play() }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> onRelease { player.pause() }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_BUTTON_R2 -> seek(60_000)
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_BUTTON_L2 -> seek(-60_000)
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_BUTTON_L1 -> seek(-10_000)
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_BUTTON_R1 -> seek(10_000)
                KeyEvent.KEYCODE_VOLUME_UP -> settings.vrVolumeKeys && seek(10_000)
                KeyEvent.KEYCODE_VOLUME_DOWN -> settings.vrVolumeKeys && seek(-10_000)
                else -> false
            }
        }
        onDispose {
            KeyRouter.handler = null
            voice?.stop()
            renderer.release()
            runCatching { player.vlcVout.detachViews() }
            activity?.requestedOrientation = previousOrientation
        }
    }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { c ->
            GLSurfaceView(c).apply {
                setEGLContextClientVersion(2)
                preserveEGLContextOnPause = true
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
                keepScreenOn = true
                setOnTouchListener { v, e ->
                    if (e.action == MotionEvent.ACTION_UP) {
                        v.performClick()
                        queueEvent { renderer.onTap() }
                    }
                    true
                }
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    @Suppress("DEPRECATION")
                    val display = if (Build.VERSION.SDK_INT >= 30) v.display else activity?.windowManager?.defaultDisplay
                    renderer.displayRotation = display?.rotation ?: Surface.ROTATION_90
                }
            }
        },
    )
}

private fun showVideoOn(player: MediaPlayer, st: SurfaceTexture, renderer: VrRenderer) {
    val vout = player.vlcVout
    if (vout.areViewsAttached()) vout.detachViews()
    vout.setVideoSurface(Surface(st), null)
    vout.setWindowSize(1920, 1080)
    vout.attachViews { _, w, h, visibleW, visibleH, sarNum, sarDen ->
        if (w > 0 && h > 0) {
            st.setDefaultBufferSize(w, h)
            vout.setWindowSize(w, h)
            val sar = if (sarNum > 0 && sarDen > 0) sarNum.toFloat() / sarDen else 1f
            renderer.videoAspect = (if (visibleW > 0) visibleW else w) * sar / (if (visibleH > 0) visibleH else h)
        }
    }
}
