package com.meera.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private val io = Executors.newSingleThreadExecutor()
    private var photoMode = "outfit"

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let { sendPhoto(it) } }
    private val pickModelFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { importModel(it) } }
    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res[Manifest.permission.RECORD_AUDIO] == true) ListenService.start(this)
        showSetup()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Brain.attach(this)
        web = WebView(this)
        web.setBackgroundColor(0xFF1B1430.toInt())
        setContentView(web)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/user/", WebViewAssetLoader.InternalStoragePathHandler(this, File(filesDir, "user").apply { mkdirs() }))
            .build()
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                request.url.host != "appassets.androidplatform.net"
        }
        web.addJavascriptInterface(Bridge(), "Android")
        Bus.sink = { code -> web.evaluateJavascript(code, null) }
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleShare(intent) }

    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        @Suppress("DEPRECATION")
        val uri = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)) ?: return
        photoMode = "outfit"
        web.postDelayed({ sendPhoto(uri) }, 2500)
    }

    override fun onStart() {
        super.onStart()
        Bus.visible = true
        if (Ears.hasMic(this)) ListenService.start(this)
    }

    override fun onStop() { Bus.visible = false; super.onStop() }

    override fun onDestroy() {
        Bus.sink = null
        web.destroy()
        super.onDestroy()
    }

    // ---------- photos & models ----------
    private fun sendPhoto(uri: Uri) {
        io.execute {
            try {
                val src = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) } ?: throw Exception("not an image")
                val s = 768.0 / maxOf(src.width, src.height)
                val bmp = if (s < 1) Bitmap.createScaledBitmap(src, (src.width * s).toInt(), (src.height * s).toInt(), true) else src
                val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                if (photoMode == "figure") Brain.figureFromPhoto(b64, "image/jpeg") else Brain.outfitFromPhoto(b64, "image/jpeg")
            } catch (e: Exception) { Bus.toast("Couldn't open that photo: ${e.message}") }
        }
    }

    private fun importModel(uri: Uri) {
        Bus.toast("Loading model…")
        io.execute {
            try {
                var name = "model.glb"
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
                val ext = name.substringAfterLast('.', "glb").lowercase()
                if (ext !in listOf("glb", "gltf", "vrm", "fbx", "zip")) { Bus.toast("Pick a .glb, .gltf, .vrm, .fbx or .zip file"); return@execute }
                val dir = File(filesDir, "user").apply { mkdirs() }
                dir.listFiles()?.filter { it.name.startsWith("model.") }?.forEach { it.delete() }
                val f = File(dir, "model.$ext")
                contentResolver.openInputStream(uri)!!.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                val url = "https://appassets.androidplatform.net/user/model.$ext?t=${System.currentTimeMillis()}"
                Prefs.put("model", JSONObject().put("url", url).put("kind", ext).toString())
                Bus.loadModel(url, ext)
            } catch (e: Exception) { Bus.toast("Couldn't load the file: ${e.message}") }
        }
    }

    // ---------- permissions ----------
    private fun showSetup() {
        val nm = getSystemService(NotificationManager::class.java)
        val pm = getSystemService(PowerManager::class.java)
        val runtime = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE) +
            (if (Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList())
        val missing = runtime.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        data class Step(val label: String, val ok: Boolean, val go: () -> Unit)
        val steps = listOf(
            Step("Microphone, contacts, calls, notifications", missing.isEmpty()) { askPerms.launch(missing.toTypedArray()) },
            Step("Display over other apps (open YouTube from the background)", Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) },
            Step("Modify system settings (brightness, rotation)", Settings.System.canWrite(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))) },
            Step("Do Not Disturb access", nm.isNotificationPolicyAccessGranted) {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) },
            Step("Accessibility → Meera phone control (Wi-Fi, Bluetooth, screenshots)", MeeraAccessibility.instance != null) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            Step("Keep running in the background (battery)", pm.isIgnoringBatteryOptimizations(packageName)) {
                @SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                startActivity(i) },
        )
        AlertDialog.Builder(this)
            .setTitle("Set up Meera — tap each item")
            .setItems(steps.map { (if (it.ok) "✅ " else "⬜ ") + it.label }.toTypedArray()) { _, i ->
                try { steps[i].go() } catch (e: Exception) { Bus.toast("Open it from phone Settings: ${steps[i].label}") }
            }
            .setPositiveButton("Done", null)
            .show()
    }

    /** Functions the 3D page calls (window.Android). */
    inner class Bridge {
        @JavascriptInterface fun getSettings(): String = Prefs.settingsJson
        @JavascriptInterface fun saveSettings(json: String) {
            Prefs.settingsJson = json
            runOnUiThread { if (Prefs.wakeEnabled) ListenService.start(this@MainActivity) else ListenService.stop(this@MainActivity) }
        }
        @JavascriptInterface fun send(text: String) { Bus.userSaid(text); Brain.handle(text) }
        @JavascriptInterface fun micTap() { runOnUiThread { Voice.stop(); Ears.listenCommand(this@MainActivity) } }
        @JavascriptInterface fun pickOutfit() { photoMode = "outfit"; runOnUiThread { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) } }
        @JavascriptInterface fun pickFigure() { photoMode = "figure"; runOnUiThread { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) } }
        @JavascriptInterface fun pickModel() { runOnUiThread { pickModelFile.launch(arrayOf("*/*")) } }
        @JavascriptInterface fun test(kind: String) = Brain.test(kind)
        @JavascriptInterface fun setup() { runOnUiThread { showSetup() } }
        @JavascriptInterface fun getModel(): String = Prefs.get("model", "{}")
        @JavascriptInterface fun saveModel(json: String) = Prefs.put("model", json)
        @JavascriptInterface fun getAppearance(): String = Prefs.get("appearance", "{}")
        @JavascriptInterface fun saveAppearance(json: String) = Prefs.put("appearance", json)
        @JavascriptInterface fun getOutfit(): String = Prefs.get("outfit", "")
        @JavascriptInterface fun outfitReset() = Prefs.put("outfit", "")
        @JavascriptInterface fun ready() {
            runOnUiThread {
                Bus.state(if (ListenService.running) "wake" else "idle")
                if (Llm.config() == null) {
                    web.postDelayed({ Brain.speak("Hi, I'm Meera! Tap the settings button and add an AI key, then we can talk.", "happy") }, 1500)
                }
                if (!Ears.hasMic(this@MainActivity)) web.postDelayed({ showSetup() }, 3500)
            }
        }
    }
}
