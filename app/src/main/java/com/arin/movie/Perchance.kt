package com.arin.movie

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * Movie Maker's pictures from perchance.org's free AI text-to-image generator (owner's request, 2026-12-06).
 *
 * The real page runs in a hidden WebView behind Arin's screens (like the Web AI pages): Arin types each shot's
 * description into the page's own box, presses its own Generate button and takes the picture the page shows. The page
 * makes pictures only (no videos): Movie Maker turns them into the film. When the page needs the owner (a "verify you're
 * human" check), it comes to the front with a note and a notification — the only time the owner is asked anything.
 */
object Perchance {
    const val URL = "https://perchance.org/ai-text-to-image-generator"
    // Every frame of the page: Perchance runs its generators in frames whose origin can't be named in advance
    // (the script only acts on a frame with a text box and a Generate button, and on its pictures).
    private val ORIGINS = setOf("*")

    /** Why the last picture didn't come (shown in Movie Maker's log). */
    @Volatile var lastReason: String = ""
        private set
    @Volatile private var nogen = false

    /** The owner opened the page to watch it (Movie Maker → Show Perchance page). */
    var watching by mutableStateOf(false)
        private set

    fun watch(on: Boolean) { watching = on; if (on) open = true }

    /** The hidden page is open (only while pictures are being made). */
    var open by mutableStateOf(false)
        private set

    /** The page needs the owner (a human check): it's shown over Arin until they tap Continue. */
    var needsYou by mutableStateOf(false)
        private set

    private var web: WebView? = null
    private var generator: JavaScriptReplyProxy? = null
    @Volatile private var clickedAt = 0L
    @Volatile private var waiting: CompletableDeferred<ByteArray>? = null
    @Volatile private var verifyAt = 0L
    private val one = Mutex()

    /** Supported on this phone's WebView (it must reach into the page's frames). */
    fun supported(): Boolean = runCatching {
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    }.getOrDefault(false)

    /**
     * One picture for [prompt] as JPEG bytes (at least [minSide] px on its shorter side), or null when the page didn't
     * give one in time (the caller then uses its other picture source).
     */
    suspend fun picture(context: android.content.Context, prompt: String, minSide: Int = 256, timeoutMs: Long = 240_000,
                        vertical: Boolean = false): ByteArray? =
        one.withLock {
            if (!supported()) return@withLock null
            open = true
            // The page: wait for its box and Generate button (a human check first, if it asks for one).
            var t = 0L
            while (generator == null && t < 90_000) {
                if (needsYou) { t = 0; delay(1_000); continue } // the owner is on it: no time limit while it's shown
                delay(500); t += 500
            }
            val gen = generator ?: run {
                lastReason = "the Perchance page never showed its text box and Generate button (it may not have loaded)"
                return@withLock null
            }
            nogen = false
            val result = CompletableDeferred<ByteArray>()
            waiting = result
            clickedAt = 0L
            runCatching {
                gen.postMessage(JSONObject().put("type", "generate").put("prompt", prompt.take(900))
                    .put("shape", if (vertical) "portrait" else "landscape")
                    .put("negative", "cartoon, anime, illustration, painting, drawing, 3d render, cgi, doll, plastic skin, " +
                        "deformed face, extra fingers, blurry, text, watermark, nudity").toString())
            }
            // The clock stops while the page waits for the owner's human check.
            var spent = 0L
            var bytes: ByteArray? = null
            while (spent < timeoutMs) {
                if (result.isCompleted) { bytes = result.await(); break }
                delay(300)
                if (!needsYou) spent += 300
            }
            waiting = null
            lastReason = when {
                bytes != null -> ""
                nogen -> "the page's text box or Generate button wasn't found"
                clickedAt == 0L -> "Generate was never pressed (the page didn't answer)"
                else -> "Generate was pressed, but no picture came within ${timeoutMs / 60_000} min"
            }
            bytes?.let { toJpeg(it, minSide) } ?: run { if (bytes != null) lastReason = "the picture couldn't be read"; null }
        }

    /** Opens the page and waits until its text box and Generate button are there (the check before a film). */
    suspend fun ready(context: android.content.Context, timeoutMs: Long = 90_000): Boolean = one.withLock {
        if (!supported()) return@withLock false
        open = true
        var t = 0L
        while (generator == null && t < timeoutMs) {
            if (needsYou) { delay(1_000); continue }
            delay(500); t += 500
        }
        if (generator == null) lastReason = "the page never showed its text box and Generate button"
        generator != null
    }

    /** Done with pictures for now: the hidden page closes. */
    fun close() { if (!watching) open = false; needsYou = false; generator = null; waiting = null }

    /** The owner finished the human check. */
    fun continued() { needsYou = false }

    private fun toJpeg(bytes: ByteArray, minSide: Int): ByteArray? {
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        if (minOf(bmp.width, bmp.height) < minSide) return null
        return ByteArrayOutputStream().use { out -> bmp.compress(Bitmap.CompressFormat.JPEG, 92, out); out.toByteArray() }
    }

    /** A message from a frame of the page. */
    private fun onMessage(context: android.content.Context, raw: String, proxy: JavaScriptReplyProxy) {
        val m = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (m.optString("type")) {
            "ready" -> generator = proxy
            "clicked" -> clickedAt = System.currentTimeMillis()
            "nogen" -> nogen = true
            "verify" -> {
                val now = System.currentTimeMillis()
                if (!needsYou && now - verifyAt > 30_000) {
                    verifyAt = now
                    needsYou = true
                    MovieService.notifyDone(context, "Movie Maker needs you",
                        "Perchance asks you to confirm you're human. Tap to open Arin and tap its check box.")
                }
            }
            "img" -> {
                val w = waiting ?: return
                // Only a picture that came after this shot's Generate press (not the page's own examples).
                if (clickedAt == 0L || m.optLong("at") < clickedAt - 1_000) return
                val data = m.optString("data")
                val b64 = data.substringAfter("base64,", "")
                if (b64.isEmpty()) return
                runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()?.let { w.complete(it) }
            }
        }
    }

    /** Runs in every frame of the page: finds the box and the Generate button, reports pictures and human checks. */
    private val SCRIPT = """
        (function(){
          if (window.__arinPc) return; window.__arinPc = 1;
          var sent = {}, lastReady = false, lastVerify = 0;
          function post(o){ try { ArinPc.postMessage(JSON.stringify(o)); } catch(e) {} }
          function shown(el){ return !!(el && (el.offsetWidth || el.offsetHeight || el.getClientRects().length)); }
          function box(){
            var all = Array.prototype.slice.call(document.querySelectorAll('textarea')).filter(shown);
            all.sort(function(a,b){ return b.clientWidth*b.clientHeight - a.clientWidth*a.clientHeight; });
            return all[0];
          }
          function button(){
            var all = document.querySelectorAll('button, input[type=button], input[type=submit]');
            for (var i = 0; i < all.length; i++) {
              var t = (all[i].innerText || all[i].value || '').trim();
              if (/generate/i.test(t) && shown(all[i])) return all[i];
            }
            return null;
          }
          ArinPc.onmessage = function(e){
            var m; try { m = JSON.parse(e.data); } catch(x) { return; }
            if (m.type !== 'generate') return;
            var b = box(), g = button();
            if (!b || !g) { post({type:'nogen'}); return; }
            // The page's own menus: the picture's shape (the film's), and a real-photo style (never cartoon/anime).
            var shapeRx = m.shape === 'portrait' ? /portrait|9:16|tall|vertical/i : /landscape|16:9|wide/i;
            var styleRx = [/professional photo/i, /photo ?realis/i, /realistic photo/i, /^photo/i, /cinematic/i, /photograph/i, /realis/i];
            function pick(sel, rx) {
              for (var oi = 0; oi < sel.options.length; oi++) {
                var t = sel.options[oi].text || '';
                if (rx.test(t) && !/anime|cartoon|paint|draw|sketch|3d/i.test(t)) {
                  sel.value = sel.options[oi].value; sel.dispatchEvent(new Event('change', {bubbles:true})); return true;
                }
              }
              return false;
            }
            var sels = document.querySelectorAll('select');
            for (var si = 0; si < sels.length; si++) {
              if (pick(sels[si], shapeRx)) continue;
              for (var ri = 0; ri < styleRx.length; ri++) if (pick(sels[si], styleRx[ri])) break;
            }
            // The page's "anti-description" (what not to draw), when it has one.
            var fields = document.querySelectorAll('textarea, input[type=text]');
            for (var fi = 0; fi < fields.length; fi++) {
              var f = fields[fi];
              var hint = (f.placeholder || '') + ' ' + (f.name || '') + ' ' + (f.id || '') + ' ' +
                ((f.labels && f.labels[0] && f.labels[0].innerText) || '') + ' ' + ((f.previousElementSibling && f.previousElementSibling.innerText) || '');
              if (f !== box() && /anti|negative|avoid|don.t want|not include/i.test(hint) && m.negative) {
                var nset = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(f), 'value').set;
                nset.call(f, m.negative);
                f.dispatchEvent(new Event('input', {bubbles:true}));
                f.dispatchEvent(new Event('change', {bubbles:true}));
              }
            }
            b.focus();
            var set = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set;
            set.call(b, m.prompt);
            b.dispatchEvent(new Event('input', {bubbles:true}));
            b.dispatchEvent(new Event('change', {bubbles:true}));
            setTimeout(function(){ post({type:'clicked'}); g.click(); }, 400);
          };
          function grab(img, src){
            var at = Date.now();
            function send(data){ post({type:'img', at:at, w:img.naturalWidth, h:img.naturalHeight, data:data}); }
            function canvas(){
              try {
                var c = document.createElement('canvas'); c.width = img.naturalWidth; c.height = img.naturalHeight;
                c.getContext('2d').drawImage(img, 0, 0); send(c.toDataURL('image/jpeg', 0.95));
              } catch(e) {}
            }
            if (src.indexOf('data:') === 0) { send(src); return; }
            fetch(src).then(function(r){ return r.blob(); }).then(function(b){
              var fr = new FileReader(); fr.onload = function(){ send(fr.result); }; fr.readAsDataURL(b);
            }).catch(canvas);
          }
          function check(){
            var ready = !!(box() && button());
            if (ready && !lastReady) post({type:'ready'});
            lastReady = ready;
            var text = (document.body && document.body.innerText) || '';
            if ((document.querySelector('iframe[src*="challenges.cloudflare.com"], .cf-turnstile') ||
                 /verify (that )?you are (a )?human|are you a robot|human verification/i.test(text)) && Date.now() - lastVerify > 20000) {
              lastVerify = Date.now(); post({type:'verify'});
            }
            var imgs = document.querySelectorAll('img');
            for (var i = 0; i < imgs.length; i++) {
              var im = imgs[i], s = im.currentSrc || im.src;
              if (!s || sent[s] || !im.complete || im.naturalWidth < 256 || im.naturalHeight < 256) continue;
              sent[s] = 1; grab(im, s);
            }
          }
          setInterval(check, 1000);
        })();
    """.trimIndent()

    /**
     * Hosts the page behind Arin's screens (MainActivity draws the app over it). While [needsYou], MainActivity hides
     * Arin's screens so the page shows, with a bar to come back.
     */
    @SuppressLint("ClickableViewAccessibility", "SetJavaScriptEnabled", "RequiresFeature")
    @Composable
    fun Host() {
        if (!open) return
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { c ->
                AwakeWebView(c).apply {
                    // Keeps working at full speed while Arin is in the background (owner's report, 2026-12-06).
                    setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                    layoutParams = android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        // The page stays on perchance.org: links elsewhere (ads) don't take it away.
                        override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                            val host = request.url.host.orEmpty()
                            return !(host == "perchance.org" || host.endsWith(".perchance.org") || host.endsWith("cloudflare.com"))
                        }
                    }
                    WebViewCompat.addDocumentStartJavaScript(this, SCRIPT, ORIGINS)
                    WebViewCompat.addWebMessageListener(this, "ArinPc", ORIGINS) { _, message, _, _, proxy ->
                        onMessage(c.applicationContext, message.data ?: return@addWebMessageListener, proxy)
                    }
                    // Touches only while the owner is asked to do the check (or is watching the page).
                    setOnTouchListener { _, _ -> !(needsYou || watching) }
                    loadUrl(URL)
                    web = this
                }
            },
        )
        DisposableEffect(Unit) {
            onDispose { web?.let { w -> w.stopLoading(); w.destroy() }; web = null; generator = null }
        }
    }

    /**
     * A WebView that always tells the page it's on screen: when Arin goes to the background, Android would otherwise
     * mark the page hidden and slow its timers to a crawl, and Perchance's pictures would stop coming.
     */
    private class AwakeWebView(c: android.content.Context) : WebView(c) {
        override fun onWindowVisibilityChanged(visibility: Int) = super.onWindowVisibilityChanged(android.view.View.VISIBLE)
        override fun onVisibilityChanged(changedView: android.view.View, visibility: Int) =
            super.onVisibilityChanged(changedView, android.view.View.VISIBLE)
    }

    /** Shown over the page while it needs the owner. */
    @Composable
    fun NeedsYouBar() {
        if (watching && !needsYou) {
            Column(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).statusBarsPadding().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("The Perchance page Arin uses (you can watch it work).", style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(onClick = { watching = false; if (generator == null && waiting == null) open = false }) { Text("Back to Arin") }
                }
            }
            return
        }
        if (!needsYou) return
        Column(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).statusBarsPadding().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Movie Maker: Perchance wants to check you're human. Tap its check box below; when the page is back to " +
                "normal, tap Continue. Arin goes on by itself after that.", style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { continued() }) { Text("Continue") }
            }
        }
    }
}
