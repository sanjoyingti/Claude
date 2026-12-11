package com.arin.voice

import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/**
 * Live camera in voice mode (owner's request, 2026-12-09): a small live view; each question you ask while it's on goes
 * with a photo of what the camera sees, so you can talk about it ("what is this?", "read this sign"). Models that can't
 * see pictures get Arin's description of the photo (VisionBridge).
 */
class VoiceCamera {
    var capture: ImageCapture? = null
    var back by androidx.compose.runtime.mutableStateOf(true)

    suspend fun shoot(context: Context): File? {
        val ic = capture ?: return null
        val f = File(File(context.cacheDir, "screens").apply { mkdirs() }, "camera-${System.currentTimeMillis()}.jpg")
        return suspendCancellableCoroutine { cont ->
            ic.takePicture(ImageCapture.OutputFileOptions.Builder(f).build(), ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(r: ImageCapture.OutputFileResults) { if (cont.isActive) cont.resume(f) }
                    override fun onError(e: ImageCaptureException) { if (cont.isActive) cont.resume(null) }
                })
        }
    }
}

@Composable
fun VoiceCameraView(cam: VoiceCamera, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    DisposableEffect(cam.back) {
        val future = ProcessCameraProvider.getInstance(context)
        var provider: ProcessCameraProvider? = null
        future.addListener({
            runCatching {
                val p = future.get()
                provider = p
                val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
                val ic = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                p.unbindAll()
                p.bindToLifecycle(owner, if (cam.back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA, preview, ic)
                cam.capture = ic
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose { cam.capture = null; runCatching { provider?.unbindAll() } }
    }
    AndroidView(factory = { view }, modifier = modifier.size(150.dp, 200.dp).clip(RoundedCornerShape(16.dp)))
}
