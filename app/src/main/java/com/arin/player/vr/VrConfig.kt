package com.arin.player.vr

import android.view.KeyEvent
import com.arin.player.data.VrFormat

data class VrConfig(
    val format: VrFormat,
    val screenScale: Float,
    val ipdMm: Float,
    val lensCorrection: Boolean,
    val tiltSeek: Boolean,
    val screenPitch: Float = 0f,
)

interface VrActions {
    fun seekBy(deltaMs: Long)
    fun seekTo(ms: Long)
    fun togglePlay()
    fun toggleSubtitles()
    fun exit()
}

/** While VR is open the activity hands headset buttons, remotes and volume keys to [handler]. */
object KeyRouter {
    var handler: ((KeyEvent) -> Boolean)? = null
}
