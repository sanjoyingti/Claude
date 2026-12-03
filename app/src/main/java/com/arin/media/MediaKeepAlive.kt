package com.arin.media

import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView

/**
 * Keeps a song or video playing when Arin goes to the background. Each of Arin's web pages (the Web AI tab, the chat's
 * video and YouTube players) reports whether it is playing sound; while any is, Arin holds its background service, so
 * Android doesn't freeze or close Arin and the sound carries on with the screen off or in another app. When the
 * playing stops, the service is let go.
 */
object MediaKeepAlive {
    private const val KEY = "media"
    private val playing = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    /** Runs at the start of every page and frame: tells Arin when audio or video starts or stops playing. */
    private const val SCRIPT = """
        (function(){ if (window.__arinMedia) return; window.__arinMedia = true;
          var ctxs = [];
          try { ['AudioContext','webkitAudioContext'].forEach(function(n){ var O = window[n]; if (!O) return;
            window[n] = function(a){ var c = new O(a); ctxs.push(c); c.addEventListener && c.addEventListener('statechange', check); return c; };
            window[n].prototype = O.prototype; }); } catch(e) {}
          var last = null;
          function check(){ try {
            var on = Array.from(document.querySelectorAll('audio,video')).some(function(m){ return !m.paused && !m.ended && !m.muted && m.readyState > 2; })
              || ctxs.some(function(c){ return c.state === 'running'; });
            if (on !== last) { last = on; ArinMedia.playing(on); }
          } catch(e) {} }
          ['play','playing','pause','ended','emptied','volumechange'].forEach(function(t){ document.addEventListener(t, check, true); });
          setInterval(check, 4000);
        })();
    """

    private class Bridge(val app: Context, val id: Int) {
        @JavascriptInterface fun playing(on: Boolean) = set(app, id, on)
    }

    /** Call when a page's WebView is set up (before it loads anything). */
    fun attach(w: WebView) {
        val id = System.identityHashCode(w)
        runCatching { w.addJavascriptInterface(Bridge(w.context.applicationContext, id), "ArinMedia") }
        runCatching {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT))
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(w, SCRIPT, setOf("*"))
        }
    }

    /** Call when the page closes: its sound has stopped. */
    fun detach(w: WebView) = set(w.context.applicationContext, System.identityHashCode(w), false)

    private fun set(app: Context, id: Int, on: Boolean) {
        val changed = if (on) playing.add(id) else playing.remove(id)
        if (!changed) return
        if (playing.isNotEmpty()) com.arin.app.ReplyService.hold(app, KEY)
        else com.arin.app.ReplyService.release(app, KEY)
    }
}
