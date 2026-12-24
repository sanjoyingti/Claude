package com.arin.player.vr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Surface
import com.arin.player.data.VrFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.Locale
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Draws the video twice (one picture per eye) on a big screen or sphere, with head tracking and look-to-press controls. */
class VrRenderer(context: Context, initial: VrConfig, private val actions: VrActions) :
    GLSurfaceView.Renderer, SensorEventListener {

    @Volatile var config: VrConfig = initial
        private set
    var onConfigChanged: ((VrConfig) -> Unit)? = null
    var onSurfaceReady: ((SurfaceTexture) -> Unit)? = null
    @Volatile var posMs = 0L
    @Volatile var lenMs = 0L
    @Volatile var playing = false
    @Volatile var subtitle = ""
    @Volatile var subtitlesOn = true
    @Volatile var videoAspect = 16f / 9f
    @Volatile var displayRotation = Surface.ROTATION_90

    private enum class Page { MAIN, SCREEN }

    private enum class Btn {
        BACK60, BACK10, PLAY, FWD10, FWD60, SEEKBAR, SETTINGS, SUBS, EXIT,
        SIZE_MINUS, SIZE_PLUS, UP, DOWN, TYPE, EYE_MINUS, EYE_PLUS, LENS, TILT, RECENTER, RESET, DONE,
    }

    private val main = Handler(Looper.getMainLooper())
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    // head tracking
    private val rotVec = FloatArray(5)
    private val rotMatrix = FloatArray(16)
    private val remapped = FloatArray(16)
    private val headView = FloatArray(16)
    @Volatile private var hasRotation = false
    @Volatile private var recenterRequested = true
    private var recenterYawDeg = 0f

    // GL
    private var surfaceTexture: SurfaceTexture? = null
    @Volatile private var frameAvailable = false
    private var oesTex = 0
    private val stMatrix = identity()
    private val flipY = identity().also { it[5] = -1f; it[13] = 1f }
    private val identity = identity()
    private var progOes = 0
    private var prog2d = 0
    private var progReticle = 0
    private var progDistort = 0
    private lateinit var quad: Mesh
    private lateinit var sphere: Mesh
    private lateinit var hemisphere: Mesh
    private lateinit var fullscreen: FloatBuffer
    private var width = 1
    private var height = 1
    private var eyeW = 1
    private var eyeH = 1
    private val fbo = IntArray(2)
    private val fboTex = IntArray(2)

    // panels
    private val subtitlePanel = TextPanel(1600, 240)
    private val controlPanel = TextPanel(1200, 420)
    private val osdPanel = TextPanel(700, 130)
    private var lastSubtitle: String? = null
    private var lastControlKey = ""
    @Volatile private var osdText = ""
    @Volatile private var osdUntil = 0L

    // look-to-press
    private var ctrlAlpha = 0f
    private var page = Page.MAIN
    private var hovered: Btn? = null
    private var hoverStart = 0L
    private var hoverSeekFrac = 0f
    private var reticleProgress = 0f
    private var lastClick = 0L

    // tilt to skip
    private var tiltDir = 0
    private var tiltSince = 0L
    private var tiltRepeats = 0
    private var lastTiltSeek = 0L

    private val mainButtons = linkedMapOf(
        Btn.BACK60 to RectF(20f, 20f, 240f, 170f),
        Btn.BACK10 to RectF(255f, 20f, 475f, 170f),
        Btn.PLAY to RectF(490f, 20f, 710f, 170f),
        Btn.FWD10 to RectF(725f, 20f, 945f, 170f),
        Btn.FWD60 to RectF(960f, 20f, 1180f, 170f),
        Btn.SEEKBAR to RectF(30f, 185f, 1170f, 265f),
        Btn.SETTINGS to RectF(470f, 285f, 700f, 400f),
        Btn.SUBS to RectF(715f, 285f, 945f, 400f),
        Btn.EXIT to RectF(960f, 285f, 1180f, 400f),
    )
    private val screenButtons = linkedMapOf(
        Btn.SIZE_MINUS to RectF(20f, 20f, 240f, 145f),
        Btn.SIZE_PLUS to RectF(255f, 20f, 475f, 145f),
        Btn.UP to RectF(490f, 20f, 710f, 145f),
        Btn.DOWN to RectF(725f, 20f, 945f, 145f),
        Btn.TYPE to RectF(960f, 20f, 1180f, 145f),
        Btn.EYE_MINUS to RectF(20f, 160f, 240f, 280f),
        Btn.EYE_PLUS to RectF(255f, 160f, 475f, 280f),
        Btn.LENS to RectF(490f, 160f, 710f, 280f),
        Btn.TILT to RectF(725f, 160f, 945f, 280f),
        Btn.RECENTER to RectF(960f, 160f, 1180f, 280f),
        Btn.RESET to RectF(725f, 295f, 945f, 400f),
        Btn.DONE to RectF(960f, 295f, 1180f, 400f),
    )
    private val buttons get() = if (page == Page.MAIN) mainButtons else screenButtons

    /** Buttons that keep firing while you keep looking at them. */
    private val repeating = setOf(
        Btn.BACK10, Btn.FWD10, Btn.BACK60, Btn.FWD60, Btn.SIZE_MINUS, Btn.SIZE_PLUS,
        Btn.UP, Btn.DOWN, Btn.EYE_MINUS, Btn.EYE_PLUS,
    )

    private fun update(c: VrConfig, osd: String) {
        config = c
        showOsd(osd)
        main.post { onConfigChanged?.invoke(c) }
    }

    fun start() {
        osdText = "Look down for controls"
        osdUntil = SystemClock.uptimeMillis() + 4000
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sensor != null) sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST)
    }

    fun stop() = sensorManager.unregisterListener(this)

    fun release() {
        stop()
        surfaceTexture?.release()
        surfaceTexture = null
    }

    fun recenter() {
        recenterRequested = true
    }

    fun showOsd(text: String) {
        osdText = text
        osdUntil = SystemClock.uptimeMillis() + 1300
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(event: SensorEvent) {
        synchronized(rotVec) {
            val n = minOf(event.values.size, 5)
            for (i in 0 until n) rotVec[i] = event.values[i]
            if (n < 4) rotVec[3] = 0f
            hasRotation = true
        }
    }

    override fun onSurfaceCreated(gl: GL10?, cfg: EGLConfig?) {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        oesTex = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        smoothTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        val st = SurfaceTexture(oesTex)
        st.setDefaultBufferSize(1920, 1080)
        st.setOnFrameAvailableListener { frameAvailable = true }
        surfaceTexture?.release()
        surfaceTexture = st
        main.post { onSurfaceReady?.invoke(st) }
        progOes = program(VS_TEX, FS_OES)
        prog2d = program(VS_TEX, FS_2D)
        progReticle = program(VS_TEX, FS_RETICLE)
        progDistort = program(VS_DISTORT, FS_DISTORT)
        quad = Mesh.quad()
        sphere = Mesh.sphere(-180f, 180f, 20f)
        hemisphere = Mesh.sphere(-90f, 90f, 20f)
        fullscreen = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        subtitlePanel.tex = 0
        controlPanel.tex = 0
        osdPanel.tex = 0
        osdPanel.label = ""
        lastSubtitle = null
        lastControlKey = ""
        GLES20.glClearColor(0f, 0f, 0f, 1f)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w
        height = h
        eyeW = w / 2
        eyeH = h
        if (fboTex[0] != 0) {
            GLES20.glDeleteTextures(2, fboTex, 0)
            GLES20.glDeleteFramebuffers(2, fbo, 0)
        }
        GLES20.glGenFramebuffers(2, fbo, 0)
        GLES20.glGenTextures(2, fboTex, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex[i])
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, eyeW, eyeH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
            )
            smoothTexture(GLES20.GL_TEXTURE_2D)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex[i], 0,
            )
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (frameAvailable) {
            frameAvailable = false
            runCatching {
                surfaceTexture?.updateTexImage()
                surfaceTexture?.getTransformMatrix(stMatrix)
            }
        }
        updateHead()
        val now = SystemClock.uptimeMillis()
        updateGaze(now)
        if (config.tiltSeek) updateTilt(now)
        refreshPanels(now)

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        val lens = config.lensCorrection
        val aspect = eyeW.toFloat() / eyeH
        val proj = FloatArray(16)
        Matrix.perspectiveM(proj, 0, if (lens) 95f else 80f, aspect, 0.05f, 100f)
        for (eye in 0..1) {
            if (lens) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[eye])
                GLES20.glViewport(0, 0, eyeW, eyeH)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            } else {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(eye * eyeW, 0, eyeW, eyeH)
                if (eye == 0) GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            drawEye(eye, proj, now)
        }
        if (!lens) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)
        for (eye in 0..1) {
            GLES20.glViewport(eye * eyeW, 0, eyeW, eyeH)
            GLES20.glUseProgram(progDistort)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex[eye])
            GLES20.glUniform1i(uniform(progDistort, "uTex"), 0)
            GLES20.glUniform1f(uniform(progDistort, "uK1"), 0.22f)
            GLES20.glUniform1f(uniform(progDistort, "uK2"), 0.24f)
            GLES20.glUniform1f(uniform(progDistort, "uAspect"), aspect)
            val pos = GLES20.glGetAttribLocation(progDistort, "aPos")
            fullscreen.position(0)
            GLES20.glEnableVertexAttribArray(pos)
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 8, fullscreen)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(pos)
        }
    }

    private val isSphere
        get() = config.format.let { it == VrFormat.SPHERE360 || it == VrFormat.SPHERE360_TB || it == VrFormat.HALF180_SBS }

    private fun drawEye(eye: Int, proj: FloatArray, now: Long) {
        val ipd = config.ipdMm / 1000f
        val view = FloatArray(16)
        if (isSphere) {
            System.arraycopy(headView, 0, view, 0, 16)
        } else {
            val shift = identity()
            Matrix.translateM(shift, 0, if (eye == 0) ipd / 2 else -ipd / 2, 0f, 0f)
            Matrix.multiplyMM(view, 0, shift, 0, headView, 0)
        }
        val vp = FloatArray(16)
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)

        var uOff = 0f
        var vOff = 0f
        var uScale = 1f
        var vScale = 1f
        when (config.format) {
            VrFormat.SBS, VrFormat.HALF180_SBS -> {
                uOff = if (eye == 0) 0f else 0.5f
                uScale = 0.5f
            }
            VrFormat.TB, VrFormat.SPHERE360_TB -> {
                vOff = if (eye == 0) 0.5f else 0f
                vScale = 0.5f
            }
            else -> {}
        }
        when (config.format) {
            VrFormat.HALF180_SBS -> drawVideo(hemisphere, vp, identity, uOff, vOff, uScale, vScale)
            VrFormat.SPHERE360, VrFormat.SPHERE360_TB -> drawVideo(sphere, vp, identity, uOff, vOff, uScale, vScale)
            else -> {
                val (w, h) = screenSize()
                drawVideo(quad, vp, panelModel(config.screenPitch, 0f, SCREEN_DIST, w, h), uOff, vOff, uScale, vScale)
            }
        }

        if (subtitlesOn && subtitle.isNotBlank()) {
            if (isSphere) {
                val model = panelModel(-16f, 0f, 2.4f, 2f, 2f * subtitlePanel.h / subtitlePanel.w)
                draw2d(subtitlePanel.tex, vp, model, 1f)
            } else {
                val (w, h) = screenSize()
                val ph = w * subtitlePanel.h / subtitlePanel.w
                val model = identity()
                Matrix.rotateM(model, 0, config.screenPitch, 1f, 0f, 0f)
                Matrix.translateM(model, 0, 0f, -h / 2 - ph / 2 - 0.04f, -2.99f)
                Matrix.scaleM(model, 0, w, ph, 1f)
                draw2d(subtitlePanel.tex, vp, model, 1f)
            }
        }
        if (ctrlAlpha > 0.02f) draw2d(controlPanel.tex, vp, controlModel(), ctrlAlpha)
        if (now < osdUntil) {
            draw2d(osdPanel.tex, vp, panelModel(-6f, 0f, 1.9f, 0.7f, 0.7f * osdPanel.h / osdPanel.w), 1f)
        }
        if (ctrlAlpha <= 0.02f) return

        val model = identity()
        Matrix.translateM(model, 0, 0f, 0f, -1.5f)
        val size = if (hovered != null) 0.045f else 0.03f
        Matrix.scaleM(model, 0, size, size, 1f)
        val mvp = FloatArray(16)
        Matrix.multiplyMM(mvp, 0, proj, 0, model, 0)
        GLES20.glUseProgram(progReticle)
        GLES20.glUniformMatrix4fv(uniform(progReticle, "uMVP"), 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uniform(progReticle, "uST"), 1, false, identity, 0)
        GLES20.glUniform2f(uniform(progReticle, "uUvOff"), 0f, 0f)
        GLES20.glUniform2f(uniform(progReticle, "uUvScale"), 1f, 1f)
        GLES20.glUniform1f(uniform(progReticle, "uProgress"), reticleProgress)
        GLES20.glUniform1f(uniform(progReticle, "uActive"), if (hovered != null) 1f else 0f)
        GLES20.glUniform1f(uniform(progReticle, "uAlpha"), ctrlAlpha)
        quad.draw(progReticle)
    }

    private fun screenSize(): Pair<Float, Float> {
        val w = 3.2f * config.screenScale
        var aspect = videoAspect
        if (config.format == VrFormat.SBS && aspect >= 3f) aspect /= 2
        if (config.format == VrFormat.TB && aspect <= 1.2f) aspect *= 2
        return w to w / aspect.coerceIn(0.5f, 4f)
    }

    private fun controlModel() = panelModel(CTRL_PITCH, 0f, CTRL_DIST, CTRL_W, CTRL_W * controlPanel.h / controlPanel.w)

    private fun panelModel(pitchDeg: Float, yawDeg: Float, dist: Float, w: Float, h: Float) = identity().also {
        Matrix.rotateM(it, 0, yawDeg, 0f, 1f, 0f)
        Matrix.rotateM(it, 0, pitchDeg, 1f, 0f, 0f)
        Matrix.translateM(it, 0, 0f, 0f, -dist)
        Matrix.scaleM(it, 0, w, h, 1f)
    }

    private fun drawVideo(
        mesh: Mesh, vp: FloatArray, model: FloatArray, uOff: Float, vOff: Float, uScale: Float, vScale: Float,
    ) = drawTextured(progOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, mesh, vp, model, stMatrix, uOff, vOff, uScale, vScale, 1f)

    private fun draw2d(tex: Int, vp: FloatArray, model: FloatArray, alpha: Float) {
        if (tex != 0) drawTextured(prog2d, GLES20.GL_TEXTURE_2D, tex, quad, vp, model, flipY, 0f, 0f, 1f, 1f, alpha)
    }

    private fun drawTextured(
        prog: Int, target: Int, tex: Int, mesh: Mesh, vp: FloatArray, model: FloatArray, st: FloatArray,
        uOff: Float, vOff: Float, uScale: Float, vScale: Float, alpha: Float,
    ) {
        val mvp = FloatArray(16)
        Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(uniform(prog, "uTex"), 0)
        GLES20.glUniformMatrix4fv(uniform(prog, "uMVP"), 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uniform(prog, "uST"), 1, false, st, 0)
        GLES20.glUniform2f(uniform(prog, "uUvOff"), uOff, vOff)
        GLES20.glUniform2f(uniform(prog, "uUvScale"), uScale, vScale)
        GLES20.glUniform1f(uniform(prog, "uAlpha"), alpha)
        mesh.draw(prog)
    }

    private fun updateHead() {
        if (!hasRotation) {
            Matrix.setIdentityM(headView, 0)
            return
        }
        synchronized(rotVec) { SensorManager.getRotationMatrixFromVector(rotMatrix, rotVec) }
        when (displayRotation) {
            Surface.ROTATION_0 -> System.arraycopy(rotMatrix, 0, remapped, 0, 16)
            Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(
                rotMatrix, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, remapped,
            )
            Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(
                rotMatrix, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remapped,
            )
            else -> SensorManager.remapCoordinateSystem(
                rotMatrix, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remapped,
            )
        }
        val m = FloatArray(16)
        Matrix.multiplyMM(m, 0, remapped, 0, GL_TO_ANDROID, 0)
        if (recenterRequested) {
            recenterRequested = false
            recenterYawDeg = Math.toDegrees(atan2(-m[2].toDouble(), m[10].toDouble())).toFloat()
        }
        val yaw = FloatArray(16)
        Matrix.setRotateM(yaw, 0, -recenterYawDeg, 0f, 1f, 0f)
        Matrix.multiplyMM(headView, 0, m, 0, yaw, 0)
    }

    private fun forward() = floatArrayOf(-headView[2], -headView[6], -headView[10])

    private fun updateGaze(now: Long) {
        if (!hasRotation) return
        val look = forward()
        val pitch = Math.toDegrees(asin(look[1].coerceIn(-1f, 1f)).toDouble()).toFloat()
        val show = pitch < SHOW_BELOW_DEG || (hovered != null && pitch < -10f)
        ctrlAlpha += ((if (show) 1f else 0f) - ctrlAlpha) * 0.18f
        if (!show && ctrlAlpha < 0.05f) page = Page.MAIN
        if (ctrlAlpha < 0.6f) {
            hovered = null
            reticleProgress = 0f
            return
        }
        val inv = FloatArray(16)
        if (!Matrix.invertM(inv, 0, controlModel(), 0)) return
        val origin = FloatArray(4)
        val dir = FloatArray(4)
        Matrix.multiplyMV(origin, 0, inv, 0, floatArrayOf(0f, 0f, 0f, 1f), 0)
        Matrix.multiplyMV(dir, 0, inv, 0, floatArrayOf(look[0], look[1], look[2], 0f), 0)
        var target: Btn? = null
        var frac = 0f
        if (abs(dir[2]) > 1e-5f) {
            val t = -origin[2] / dir[2]
            val x = origin[0] + dir[0] * t
            val y = origin[1] + dir[1] * t
            if (t > 0 && x in -0.5f..0.5f && y in -0.5f..0.5f) {
                val px = (x + 0.5f) * controlPanel.w
                val py = (0.5f - y) * controlPanel.h
                target = buttons.entries.firstOrNull { it.value.contains(px, py) }?.key
                if (target == Btn.SEEKBAR) frac = ((px - 40f) / 1120f).coerceIn(0f, 1f)
            }
        }
        if (target != hovered) {
            hovered = target
            hoverStart = now
        }
        hoverSeekFrac = frac
        val dwell = if (target == Btn.SEEKBAR) 1400L else 1100L
        reticleProgress = if (target != null) ((now - hoverStart).toFloat() / dwell).coerceIn(0f, 1f) else 0f
        if (target == null || now - hoverStart < dwell || now - lastClick <= 600) return
        click(target, frac)
        // repeating buttons fire again soon, the others only after looking away
        hoverStart = if (target in repeating) now - dwell / 3 else Long.MAX_VALUE / 2
    }

    private fun click(b: Btn, frac: Float) {
        lastClick = SystemClock.uptimeMillis()
        val c = config
        when (b) {
            Btn.BACK60 -> seek(-60_000)
            Btn.BACK10 -> seek(-10_000)
            Btn.FWD10 -> seek(10_000)
            Btn.FWD60 -> seek(60_000)
            Btn.PLAY -> togglePlay()
            Btn.SEEKBAR -> {
                val ms = (lenMs * frac).toLong()
                showOsd("⇥  ${fmt(ms)}")
                main.post { actions.seekTo(ms) }
            }
            Btn.SUBS -> {
                showOsd(if (subtitlesOn) "Subtitles off" else "Subtitles on")
                main.post { actions.toggleSubtitles() }
            }
            Btn.EXIT -> main.post { actions.exit() }
            Btn.SETTINGS -> {
                page = Page.SCREEN
                hovered = null
            }
            Btn.DONE -> {
                page = Page.MAIN
                hovered = null
            }
            Btn.RECENTER -> {
                recenter()
                showOsd("◎  Recentred")
            }
            Btn.SIZE_MINUS, Btn.SIZE_PLUS -> {
                val s = if (b == Btn.SIZE_PLUS) minOf(c.screenScale + 0.1f, 2.2f) else maxOf(c.screenScale - 0.1f, 0.4f)
                update(c.copy(screenScale = s), "Screen ${(s * 100).toInt()}%")
            }
            Btn.UP -> minOf(c.screenPitch + 3f, 40f).let { update(c.copy(screenPitch = it), "Screen ▲ ${it.toInt()}°") }
            Btn.DOWN -> maxOf(c.screenPitch - 3f, -40f).let { update(c.copy(screenPitch = it), "Screen ▼ ${it.toInt()}°") }
            Btn.EYE_MINUS, Btn.EYE_PLUS -> {
                val mm = if (b == Btn.EYE_PLUS) minOf(c.ipdMm + 1f, 78f) else maxOf(c.ipdMm - 1f, 52f)
                update(c.copy(ipdMm = mm), "Eye distance ${mm.toInt()} mm")
            }
            Btn.LENS -> update(
                c.copy(lensCorrection = !c.lensCorrection),
                if (c.lensCorrection) "Lens correction off" else "Lens correction on",
            )
            Btn.TILT -> update(c.copy(tiltSeek = !c.tiltSeek), if (c.tiltSeek) "Tilt to skip off" else "Tilt to skip on")
            Btn.TYPE -> {
                val all = VrFormat.entries.filter { it != VrFormat.AUTO }
                val next = all[(all.indexOf(c.format) + 1) % all.size]
                update(c.copy(format = next), shortName(next))
            }
            Btn.RESET -> update(
                c.copy(screenScale = 1f, ipdMm = 63f, lensCorrection = true, screenPitch = 0f), "Reset to default",
            )
        }
    }

    private fun shortName(f: VrFormat) = when (f) {
        VrFormat.SBS -> "3D side-by-side"
        VrFormat.HALF180_SBS -> "VR180"
        VrFormat.TB -> "3D top-bottom"
        VrFormat.SPHERE360_TB -> "360° 3D"
        VrFormat.SPHERE360 -> "360°"
        VrFormat.FLAT -> "2D cinema"
        VrFormat.AUTO -> "Auto"
    }

    private fun togglePlay() {
        showOsd(if (playing) "⏸  Paused" else "▶  Playing")
        main.post { actions.togglePlay() }
    }

    private fun seek(delta: Long) {
        showOsd(seekLabel(delta))
        main.post { actions.seekBy(delta) }
    }

    /** Headset button or a tap on the glass: press what you look at, or play/pause. */
    fun onTap() {
        val b = hovered
        if (b != null) click(b, hoverSeekFrac) else togglePlay()
    }

    private fun updateTilt(now: Long) {
        if (!hasRotation) return
        val roll = Math.toDegrees(asin((-headView[4]).coerceIn(-1f, 1f)).toDouble()).toFloat()
        val dir = when {
            roll > TILT_DEG -> 1
            roll < -TILT_DEG -> -1
            abs(roll) < 14f -> 0
            else -> tiltDir
        }
        if (dir != tiltDir) {
            tiltDir = dir
            tiltSince = now
            tiltRepeats = 0
            return
        }
        if (dir == 0) return
        if (tiltRepeats == 0) {
            if (now - tiltSince < 350) return
        } else if (now - lastTiltSeek < 750) {
            return
        }
        seek(dir * if (tiltRepeats >= 3) 30_000L else 10_000L)
        tiltRepeats++
        lastTiltSeek = now
    }

    private fun refreshPanels(now: Long) {
        val sub = subtitle
        if (sub != lastSubtitle || subtitlePanel.tex == 0) {
            lastSubtitle = sub
            subtitlePanel.draw { c, w, h -> drawSubtitle(sub, c, w, h) }
            subtitlePanel.upload()
        }
        val key = "${posMs / 1000}|$lenMs|$playing|$hovered|$subtitlesOn|${(hoverSeekFrac * 200).toInt()}|$page|$config"
        if (key != lastControlKey || controlPanel.tex == 0) {
            lastControlKey = key
            controlPanel.draw { c, w, h -> if (page == Page.SCREEN) drawScreenPage(c, w, h) else drawMainPage(c, w, h) }
            controlPanel.upload()
        }
        if (now < osdUntil && osdPanel.label != osdText) {
            val text = osdText
            osdPanel.label = text
            osdPanel.draw { c, w, h ->
                c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 40f, 40f, fill(Color.argb(200, 20, 16, 34)))
                c.drawText(text, w / 2f, h / 2f + 22f, text(64f))
            }
            osdPanel.upload()
        }
    }

    private fun drawSubtitle(s: String, c: Canvas, w: Int, h: Int) {
        if (s.isBlank()) return
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 64f
            typeface = Typeface.DEFAULT_BOLD
        }
        fun layout() = StaticLayout.Builder.obtain(s, 0, s.length, tp, w - 80)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        var l = layout()
        // shrink long text until all of it fits, so no word is cut off
        while (l.height > h - 24 && tp.textSize > 24f) {
            tp.textSize -= 4f
            l = layout()
        }
        val top = (h - l.height) / 2f
        var left = w.toFloat()
        var right = 0f
        for (i in 0 until l.lineCount) {
            left = minOf(left, l.getLineLeft(i))
            right = maxOf(right, l.getLineRight(i))
        }
        c.drawRoundRect(RectF(left + 16, top - 12, right + 64, top + l.height + 12), 18f, 18f, fill(Color.argb(170, 0, 0, 0)))
        c.save()
        c.translate(40f, top)
        l.draw(c)
        c.restore()
    }

    private fun drawMainPage(c: Canvas, w: Int, h: Int) {
        c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 36f, 36f, fill(PANEL))
        val labels = mapOf(
            Btn.BACK60 to "⏪ 1 min", Btn.BACK10 to "⏪ 10 s", Btn.PLAY to if (playing) "⏸ Pause" else "▶ Play",
            Btn.FWD10 to "10 s ⏩", Btn.FWD60 to "1 min ⏩", Btn.SETTINGS to "⚙ Screen",
            Btn.SUBS to if (subtitlesOn) "CC on" else "CC off", Btn.EXIT to "✕ Exit VR",
        )
        val tp = text(46f)
        for ((b, r) in mainButtons) {
            if (b == Btn.SEEKBAR) continue
            c.drawRoundRect(r, 26f, 26f, fill(if (b == hovered) ACCENT else BUTTON))
            tp.textSize = if (r.height() > 140f) 46f else 40f
            c.drawText(labels[b].orEmpty(), r.centerX(), r.centerY() + tp.textSize / 3, tp)
        }
        val bar = RectF(40f, 215f, 1160f, 235f)
        c.drawRoundRect(bar, 10f, 10f, fill(Color.argb(70, 255, 255, 255)))
        val frac = if (lenMs > 0) (posMs.toFloat() / lenMs).coerceIn(0f, 1f) else 0f
        val x = bar.left + bar.width() * frac
        c.drawRoundRect(RectF(bar.left, bar.top, x, bar.bottom), 10f, 10f, fill(ACCENT))
        c.drawCircle(x, bar.centerY(), 18f, fill(Color.WHITE))
        if (hovered == Btn.SEEKBAR && lenMs > 0) {
            val hx = bar.left + bar.width() * hoverSeekFrac
            c.drawRect(hx - 3, bar.top - 22, hx + 3, bar.bottom + 22, fill(YELLOW))
            val yp = text(36f).apply { color = YELLOW }
            c.drawText(fmt((hoverSeekFrac * lenMs).toLong()), hx.coerceIn(90f, 1110f), bar.top - 30, yp)
        }
        c.drawText("${fmt(posMs)} / ${fmt(lenMs)}", 40f, 355f, plain(44f))
    }

    private fun drawScreenPage(c: Canvas, w: Int, h: Int) {
        c.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 36f, 36f, fill(PANEL))
        val cfg = config
        val labels = mapOf(
            Btn.SIZE_MINUS to "Size −", Btn.SIZE_PLUS to "Size +", Btn.UP to "Move ▲", Btn.DOWN to "Move ▼",
            Btn.TYPE to shortName(cfg.format), Btn.EYE_MINUS to "Eyes −", Btn.EYE_PLUS to "Eyes +",
            Btn.LENS to if (cfg.lensCorrection) "Lens ✓" else "Lens ✗", Btn.TILT to if (cfg.tiltSeek) "Tilt ✓" else "Tilt ✗",
            Btn.RECENTER to "◎ Centre", Btn.RESET to "↺ Reset", Btn.DONE to "✓ Done",
        )
        val tp = text(40f)
        for ((b, r) in screenButtons) {
            c.drawRoundRect(r, 26f, 26f, fill(if (b == hovered) ACCENT else BUTTON))
            val label = labels[b].orEmpty()
            tp.textSize = if (label.length > 9) 34f else 40f
            c.drawText(label, r.centerX(), r.centerY() + tp.textSize / 3, tp)
        }
        val p = plain(36f)
        c.drawText("Size ${(cfg.screenScale * 100).toInt()}%  ·  Height ${cfg.screenPitch.toInt()}°", 30f, 340f, p)
        c.drawText("Eyes ${cfg.ipdMm.toInt()} mm  ·  ${shortName(cfg.format)}", 30f, 385f, p)
    }

    private fun fill(argb: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = argb }

    private fun text(size: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = size
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private fun plain(size: Float) = text(size).apply {
        typeface = Typeface.DEFAULT
        textAlign = Paint.Align.LEFT
    }

    private fun fmt(ms: Long): String {
        val s = maxOf(ms / 1000, 0)
        return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    /** A bitmap that is drawn with Canvas and shown as a texture. */
    private class TextPanel(val w: Int, val h: Int) {
        private val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        var tex = 0
        var label = ""

        fun draw(block: (Canvas, Int, Int) -> Unit) {
            bitmap.eraseColor(0)
            block(Canvas(bitmap), w, h)
        }

        fun upload() {
            if (tex == 0) {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                tex = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
                smoothTexture(GLES20.GL_TEXTURE_2D)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
            } else {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
            }
        }
    }

    /** x, y, z, u, v per vertex. */
    private class Mesh(private val vertices: FloatBuffer, private val indices: ShortBuffer?, private val count: Int) {
        fun draw(prog: Int) {
            val pos = GLES20.glGetAttribLocation(prog, "aPos")
            val uv = GLES20.glGetAttribLocation(prog, "aUV")
            vertices.position(0)
            GLES20.glEnableVertexAttribArray(pos)
            GLES20.glVertexAttribPointer(pos, 3, GLES20.GL_FLOAT, false, 20, vertices)
            vertices.position(3)
            GLES20.glEnableVertexAttribArray(uv)
            GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 20, vertices)
            if (indices != null) {
                indices.position(0)
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, count, GLES20.GL_UNSIGNED_SHORT, indices)
            } else {
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, count)
            }
            GLES20.glDisableVertexAttribArray(pos)
            GLES20.glDisableVertexAttribArray(uv)
        }

        companion object {
            private const val ROWS = 48
            private const val COLS = 96

            fun quad() = Mesh(
                floatBuffer(
                    floatArrayOf(
                        -0.5f, -0.5f, 0f, 0f, 0f,
                        0.5f, -0.5f, 0f, 1f, 0f,
                        -0.5f, 0.5f, 0f, 0f, 1f,
                        0.5f, 0.5f, 0f, 1f, 1f,
                    ),
                ),
                null, 4,
            )

            fun sphere(lonFrom: Float, lonTo: Float, radius: Float): Mesh {
                val v = FloatArray((ROWS + 1) * (COLS + 1) * 5)
                var n = 0
                for (r in 0..ROWS) {
                    val lat = Math.toRadians(-90.0 + 180.0 * r / ROWS)
                    for (c in 0..COLS) {
                        val lon = Math.toRadians(lonFrom + (lonTo - lonFrom).toDouble() * c / COLS)
                        v[n++] = (radius * sin(lon) * cos(lat)).toFloat()
                        v[n++] = (radius * sin(lat)).toFloat()
                        v[n++] = (-radius * cos(lon) * cos(lat)).toFloat()
                        v[n++] = c.toFloat() / COLS
                        v[n++] = r.toFloat() / ROWS
                    }
                }
                val idx = ShortArray(ROWS * COLS * 6)
                n = 0
                for (r in 0 until ROWS) for (c in 0 until COLS) {
                    val a = r * (COLS + 1) + c
                    val b = a + COLS + 1
                    for (i in intArrayOf(a, b, a + 1, a + 1, b, b + 1)) idx[n++] = i.toShort()
                }
                val buf = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
                buf.put(idx).position(0)
                return Mesh(floatBuffer(v), buf, idx.size)
            }
        }
    }

    companion object {
        private const val SCREEN_DIST = 3f
        private const val CTRL_DIST = 1.7f
        private const val CTRL_PITCH = -48f
        private const val CTRL_W = 1.5f
        private const val SHOW_BELOW_DEG = -22f
        private const val TILT_DEG = 22f
        private val PANEL = Color.argb(215, 18, 15, 30)
        private val BUTTON = Color.argb(60, 255, 255, 255)
        private val ACCENT = Color.rgb(139, 92, 246)
        private val YELLOW = Color.rgb(255, 224, 102)

        private val GL_TO_ANDROID = floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f)

        fun seekLabel(delta: Long): String {
            val s = abs(delta) / 1000
            return (if (delta > 0) "⏩  +" else "⏪  −") + if (s >= 60) "${s / 60} min" else "$s s"
        }

        private fun identity() = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

        private fun uniform(prog: Int, name: String) = GLES20.glGetUniformLocation(prog, name)

        private fun smoothTexture(target: Int) {
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        private fun floatBuffer(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(a)
                position(0)
            }

        private fun shader(type: Int, src: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, src)
            GLES20.glCompileShader(id)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader error: ${GLES20.glGetShaderInfoLog(id)}" }
            return id
        }

        private fun program(vs: String, fs: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            return p
        }

        private const val VS_TEX = """
            uniform mat4 uMVP;
            uniform mat4 uST;
            uniform vec2 uUvOff;
            uniform vec2 uUvScale;
            attribute vec3 aPos;
            attribute vec2 aUV;
            varying vec2 vUV;
            varying vec2 vRaw;
            void main() {
                gl_Position = uMVP * vec4(aPos, 1.0);
                vec2 uv = uUvOff + aUV * uUvScale;
                vUV = (uST * vec4(uv, 0.0, 1.0)).xy;
                vRaw = aUV;
            }
        """

        private const val FS_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform float uAlpha;
            varying vec2 vUV;
            void main() {
                vec4 c = texture2D(uTex, vUV);
                gl_FragColor = vec4(c.rgb, uAlpha);
            }
        """

        private const val FS_2D = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform float uAlpha;
            varying vec2 vUV;
            void main() {
                vec4 c = texture2D(uTex, vUV);
                gl_FragColor = vec4(c.rgb, c.a * uAlpha);
            }
        """

        private const val FS_RETICLE = """
            precision mediump float;
            uniform float uProgress;
            uniform float uActive;
            uniform float uAlpha;
            varying vec2 vRaw;
            void main() {
                vec2 p = vRaw * 2.0 - 1.0;
                float r = length(p);
                float dotA = 1.0 - smoothstep(0.22, 0.30, r);
                float ring = 1.0 - smoothstep(0.0, 0.10, abs(r - 0.78));
                float ang = atan(p.x, p.y) / 6.28318 + 0.5;
                float prog = ring * step(ang, uProgress);
                vec3 col = mix(vec3(1.0), vec3(0.55, 0.36, 0.96), prog);
                float a = max(dotA * (0.6 + 0.4 * uActive), max(prog, ring * 0.35 * uActive));
                gl_FragColor = vec4(col, a * uAlpha);
            }
        """

        private const val VS_DISTORT = """
            attribute vec2 aPos;
            varying vec2 vPos;
            void main() {
                vPos = aPos;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        private const val FS_DISTORT = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform float uK1;
            uniform float uK2;
            uniform float uAspect;
            varying vec2 vPos;
            void main() {
                vec2 q = vec2(vPos.x * uAspect, vPos.y);
                float r2 = dot(q, q) / max(uAspect * uAspect, 1.0);
                vec2 p = vPos * (1.0 + uK1 * r2 + uK2 * r2 * r2);
                vec2 uv = p * 0.5 + 0.5;
                if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                } else {
                    gl_FragColor = texture2D(uTex, uv);
                }
            }
        """
    }
}
