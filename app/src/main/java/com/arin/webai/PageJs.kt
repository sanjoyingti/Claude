package com.arin.webai

import android.webkit.WebView
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * What the 📎 button does inside a site's page, at the owner's tap. It never sends anything: it only puts a file or
 * text where the site's own upload or chat box would, and the owner presses the site's send button.
 */
object PageJs {
    /** Finds the chat box: the focused editable element, else the last visible text area / editable box / text input. */
    private const val TARGET = """
        function __arinTarget(){
          var a = document.activeElement;
          function ok(e){ if(!e) return false; var r=e.getBoundingClientRect(); return r.width>0 && r.height>0 && !e.disabled && !e.readOnly; }
          if (a && (a.isContentEditable || a.tagName==='TEXTAREA' || (a.tagName==='INPUT' && /^(text|search)?$/i.test(a.type||''))) && ok(a)) return a;
          var all = Array.from(document.querySelectorAll('textarea,[contenteditable=""],[contenteditable="true"],[role="textbox"],input[type="text"],input:not([type])')).filter(ok);
          return all.length ? all[all.length-1] : null;
        }
    """

    /** Runs [js] on the page; "" if the page is gone or doesn't answer within 20 s (a closed page never answers). */
    suspend fun eval(w: WebView, js: String): String = withTimeoutOrNull(20_000) {
        suspendCancellableCoroutine { c ->
            runCatching { w.evaluateJavascript(js) { r -> if (c.isActive) c.resume(r?.trim('"') ?: "") } }
                .onFailure { if (c.isActive) c.resume("") }
        }
    } ?: ""

    /**
     * Gives the file to the page: (1) the site's own upload field (found anywhere on the page), else (2) pasted — or
     * dropped — into the chat box the owner tapped (focused) just before attaching — never a guess at which box.
     * Returns "input", "pasted", "dropped", "mismatch" (an upload field exists but won't take this file type),
     * "needsfocus" (there's a chat box on the page, but the owner didn't tap it first), "nobox" (no chat box at
     * all), "ignored", or "error:…".
     */
    suspend fun giveFile(w: WebView, bytes: ByteArray, name: String, mime: String): String {
        eval(w, "window.__arinFile=[];'ok'")
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        var i = 0
        while (i < b64.length) {
            val end = minOf(b64.length, i + 400_000)
            eval(w, "window.__arinFile.push('${b64.substring(i, end)}');'ok'")
            i = end
        }
        return eval(w, TARGET + """
            (function(){ try {
              var bin = atob(window.__arinFile.join('')); window.__arinFile = null;
              var u = new Uint8Array(bin.length); for (var i=0;i<bin.length;i++) u[i]=bin.charCodeAt(i);
              var f = new File([u], ${WebAiText.jsString(name)}, {type: ${WebAiText.jsString(mime.ifBlank { "application/octet-stream" })}});
              function dt(){ var d = new DataTransfer(); d.items.add(f); return d; }
              function takes(x){ var a=(x.getAttribute('accept')||'').toLowerCase().split(',').map(function(t){return t.trim();}).filter(String);
                if (!a.length) return true; var n=f.name.toLowerCase(), m=(f.type||'').toLowerCase();
                return a.some(function(t){ return t==='*/*' || t===m || (t.endsWith('/*') && m.indexOf(t.slice(0,-1))===0) || (t[0]==='.' && n.endsWith(t)); }); }
              var inputs = Array.from(document.querySelectorAll('input[type=file]')).filter(function(x){ return !x.disabled; });
              var good = inputs.filter(takes);
              if (good.length) {
                var inp = good[good.length-1]; inp.files = dt().files;
                inp.dispatchEvent(new Event('input',{bubbles:true})); inp.dispatchEvent(new Event('change',{bubbles:true}));
                return 'input';
              }
              if (inputs.length) return 'mismatch';
              // No native upload field: the file can only go into the chat box the owner tapped — never a guess at
              // which box on the page is the right one.
              var box = document.activeElement;
              function visible(e){ var r=e.getBoundingClientRect(); return r.width>0 && r.height>0 && !e.disabled && !e.readOnly; }
              function okBox(e){ return e && (e.isContentEditable || e.tagName==='TEXTAREA' || e.getAttribute('role')==='textbox' ||
                (e.tagName==='INPUT' && /^(text|search)?$/i.test(e.type||''))) && visible(e); }
              if (!okBox(box)) {
                var anyBox = document.querySelector('textarea,[contenteditable=""],[contenteditable="true"],[role="textbox"]');
                return anyBox ? 'needsfocus' : 'nobox';
              }
              box.focus();
              var p = new ClipboardEvent('paste', {clipboardData: dt(), bubbles:true, cancelable:true});
              box.dispatchEvent(p); if (p.defaultPrevented) return 'pasted';
              var d = dt();
              ['dragenter','dragover'].forEach(function(t){ box.dispatchEvent(new DragEvent(t,{dataTransfer:d,bubbles:true,cancelable:true})); });
              var dr = new DragEvent('drop',{dataTransfer:d,bubbles:true,cancelable:true}); box.dispatchEvent(dr);
              return dr.defaultPrevented ? 'dropped' : (inputs.length ? 'mismatch' : 'ignored');
            } catch(e) { return 'error:' + e.message; } })()
        """.trimIndent())
    }

    /** Puts [text] into the chat box (after what's already typed). "ok", or "nobox" when there's no box to type in. */
    suspend fun insertText(w: WebView, text: String): String = eval(w, TARGET + """
        (function(t){ try {
          var el = __arinTarget(); if (!el) return 'nobox'; el.focus();
          if (el.isContentEditable || el.getAttribute('role')==='textbox') {
            if (!document.execCommand('insertText', false, t)) { el.textContent += t; el.dispatchEvent(new InputEvent('input',{bubbles:true})); }
            return 'ok';
          }
          var proto = el.tagName==='TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
          var set = Object.getOwnPropertyDescriptor(proto,'value').set;
          set.call(el, (el.value ? el.value + '\n' : '') + t);
          el.dispatchEvent(new Event('input',{bubbles:true})); el.dispatchEvent(new Event('change',{bubbles:true}));
          return 'ok';
        } catch(e) { return 'error:' + e.message; } })(${WebAiText.jsString(text)})
    """.trimIndent())


    /**
     * Runs at the start of every page: a site's "download" link (a picture or file it made) stays readable long enough for
     * Arin to save it, and its file name is remembered. Nothing is sent anywhere.
     */
    const val DOWNLOAD_HOOK = """
        (function(){ if (window.__arinHook) return; window.__arinHook = true; window.__arinNames = {};
          window.__arinErrors = []; window.addEventListener('error', function(e){ if (window.__arinErrors.length < 10) window.__arinErrors.push(String(e.message||e.type)); }, true);
          var rv = URL.revokeObjectURL.bind(URL);
          URL.revokeObjectURL = function(u){ setTimeout(function(){ rv(u); }, 120000); };
          document.addEventListener('click', function(e){
            var a = e.target && e.target.closest ? e.target.closest('a[download]') : null;
            if (a && a.href) window.__arinNames[a.href] = a.getAttribute('download') || '';
          }, true);
        })();
    """

    /** The file name the site gave a download link, if any. */
    suspend fun downloadName(w: WebView, url: String): String =
        unescape(eval(w, "(window.__arinNames||{})[${WebAiText.jsString(url)}]||''"))

    /** Whether [name] (or a new preview picture) now shows on the page: the site took the file. */
    suspend fun fileShown(w: WebView, name: String, imgsBefore: Int): Boolean = eval(w, """
        (function(n){ var t = document.body ? document.body.innerText : '';
          var imgs = document.querySelectorAll('img[src^="blob:"],img[src^="data:"]').length;
          return (t.indexOf(n) >= 0 || imgs > $imgsBefore) ? 'yes' : 'no'; })(${WebAiText.jsString(name)})
    """.trimIndent()) == "yes"

    suspend fun previewCount(w: WebView): Int =
        eval(w, "String(document.querySelectorAll('img[src^=\"blob:\"],img[src^=\"data:\"]').length)").toIntOrNull() ?: 0

    /** Something on the page the owner can save: a file link, a picture, or a code block from the chat. */
    data class Found(val kind: String, val url: String, val index: Int, val lang: String, val label: String)

    /** Looks through the page (newest first) for files, pictures and code blocks the chat has put there. */
    suspend fun findDownloads(w: WebView): List<Found> {
        val raw = eval(w, """
            (function(){ var out=[]; window.__arinCode=[]; var seen={};
              function add(o){ var k=o.kind+'|'+(o.url||o.i); if(seen[k]) return; seen[k]=1; out.push(o); }
              var ext=/\.(pdf|zip|rar|7z|tar|gz|docx?|xlsx?|pptx?|csv|txt|md|json|xml|html?|apk|mp3|wav|mp4|webm|mov|png|jpe?g|gif|webp|svg|py|js|ts|kt|java|c|cpp|sh|ipynb)(\?|#|${'$'})/i;
              Array.from(document.querySelectorAll('a[href]')).forEach(function(a){ var h=a.href; if(!h || h.indexOf('javascript:')===0) return;
                if(a.hasAttribute('download') || ext.test(h.split('#')[0])) add({kind:'file', url:h, label:(a.getAttribute('download')||a.innerText||h).trim().slice(0,80)}); });
              Array.from(document.images).forEach(function(im){ var s=im.currentSrc||im.src; if(!s) return;
                if((im.naturalWidth||0)<150||(im.naturalHeight||0)<150) return; add({kind:'image', url:s, label:'Picture '+im.naturalWidth+'x'+im.naturalHeight}); });
              Array.from(document.querySelectorAll('pre')).forEach(function(p){ var t=p.innerText||''; if(t.trim().length<20) return;
                var c=p.querySelector('code'); var m=((c&&c.className)||'').match(/language-([\w+#-]+)/);
                window.__arinCode.push(t); add({kind:'code', i:window.__arinCode.length-1, lang:m?m[1]:'', label:t.trim().split('\n')[0].slice(0,60)}); });
              return JSON.stringify(out.reverse().slice(0,60)); })()
        """.trimIndent())
        return runCatching {
            val a = org.json.JSONArray(unescape(raw))
            List(a.length()) { val o = a.getJSONObject(it)
                Found(o.getString("kind"), o.optString("url"), o.optInt("i", -1), o.optString("lang"), o.optString("label")) }
        }.getOrDefault(emptyList())
    }

    /** The text of the code block [i] found by [findDownloads]. */
    suspend fun codeText(w: WebView, i: Int): String = unescape(eval(w, "String((window.__arinCode||[])[$i]||'')"))

    /** Outlines the site's send button so the owner finds it at once. "ok" or "none". */
    suspend fun highlightSend(w: WebView): String = eval(w, TARGET + """
        (function(){ try {
          var c = Array.from(document.querySelectorAll('button,[role=button]')).filter(function(b){
            var t = ((b.getAttribute('aria-label')||'') + ' ' + (b.getAttribute('title')||'') + ' ' + (b.getAttribute('data-testid')||'') + ' ' + (b.type||'') + ' ' + (b.innerText||'')).toLowerCase();
            var r = b.getBoundingClientRect(); return r.width > 0 && r.height > 0 && /send|submit|ask|arrow-up|go/.test(t);
          });
          var b = c[c.length-1]; if (!b) return 'none';
          b.style.outline = '3px solid #8b5cf6'; b.style.outlineOffset = '2px'; b.scrollIntoView({block:'nearest'}); return 'ok';
        } catch(e) { return 'none'; } })()
    """.trimIndent())

    /** Whether the chat box still holds [snippet] (gone = the owner sent it). */
    suspend fun boxHas(w: WebView, snippet: String): Boolean = eval(w, TARGET + """
        (function(s){ var el = __arinTarget(); if (!el) return 'no';
          var v = (el.isContentEditable || el.getAttribute('role')==='textbox') ? el.innerText : el.value;
          return String(v||'').replace(/\s+/g,' ').indexOf(s) >= 0 ? 'yes' : 'no'; })(${WebAiText.jsString(snippet)})
    """.trimIndent()) == "yes"

    /**
     * web-ask in the background: sends what's in the chat box — [way] "button" clicks the site's send button (the one in
     * the box's form, else the nearest to the box), "enter" presses Enter in the box. "ok" or "none".
     */
    suspend fun send(w: WebView, way: String): String = eval(w, TARGET + """
        (function(way){ try {
          var box = __arinTarget(); if (!box) return 'none';
          if (way === 'enter') {
            box.focus();
            ['keydown','keypress','keyup'].forEach(function(t){
              box.dispatchEvent(new KeyboardEvent(t, {key:'Enter', code:'Enter', keyCode:13, which:13, bubbles:true, cancelable:true}));
            });
            return 'ok';
          }
          function label(b){ return ((b.getAttribute('aria-label')||'') + ' ' + (b.getAttribute('title')||'') + ' ' +
            (b.getAttribute('data-testid')||'') + ' ' + (b.id||'') + ' ' + (typeof b.className === 'string' ? b.className : '') + ' ' +
            (b.type||'') + ' ' + (b.innerText||'') + ' ' + (b.value||'')).toLowerCase(); }
          var all = Array.from(document.querySelectorAll('button,[role=button],input[type=submit]')).filter(function(b){
            var r = b.getBoundingClientRect();
            return r.width > 0 && r.height > 0 && !b.disabled && b.getAttribute('aria-disabled') !== 'true';
          });
          var form = box.closest ? box.closest('form') : null;
          var c = all.filter(function(b){ return /send|submit|arrow-up/.test(label(b)) || (form && form.contains(b) && b.type === 'submit'); });
          if (!c.length) { if (form && form.requestSubmit) { form.requestSubmit(); return 'ok'; } return 'none'; }
          var br = box.getBoundingClientRect(), bx = br.left + br.width / 2, by = br.top + br.height / 2;
          c.sort(function(a, b){
            var inA = form && form.contains(a) ? 0 : 1, inB = form && form.contains(b) ? 0 : 1; if (inA !== inB) return inA - inB;
            var ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
            return Math.hypot(ra.left - bx, ra.top - by) - Math.hypot(rb.left - bx, rb.top - by);
          });
          c[0].click(); return 'ok';
        } catch(e) { return 'none'; } })(${WebAiText.jsString(way)})
    """.trimIndent())

    /** Starts a new conversation on the site (its "New chat" button or link). "ok", or "none" when it has none. */
    suspend fun newChat(w: WebView): String = eval(w, """
        (function(){ try {
          var c = Array.from(document.querySelectorAll('a,button,[role=button]')).filter(function(b){
            var r = b.getBoundingClientRect(); if (!(r.width > 0 && r.height > 0)) return false;
            var t = ((b.getAttribute('aria-label')||'') + ' | ' + (b.getAttribute('title')||'') + ' | ' + (b.innerText||'')).toLowerCase().replace(/\s+/g,' ');
            return /\bnew (chat|conversation|thread)\b/.test(t);
          });
          if (!c.length) return 'none'; c[0].click(); return 'ok';
        } catch(e) { return 'none'; } })()
    """.trimIndent())

    /** Whether the site is still writing (it shows a "stop" button while it answers). */
    suspend fun generating(w: WebView): Boolean = eval(w, """
        (function(){ try { return Array.from(document.querySelectorAll('button,[role=button]')).some(function(b){
          var r = b.getBoundingClientRect(); if (!(r.width > 0 && r.height > 0)) return false;
          var t = ((b.getAttribute('aria-label')||'') + ' ' + (b.getAttribute('title')||'') + ' ' + (b.getAttribute('data-testid')||'') + ' ' + (b.innerText||'')).toLowerCase();
          return /stop (generating|response|streaming)|^\s*stop\s*${'$'}|stop-button|cancel generation/.test(t.trim());
        }) ? 'yes' : 'no'; } catch(e) { return 'no'; } })()
    """.trimIndent()) == "yes"

    /** All the text the page shows. */
    suspend fun pageText(w: WebView): String = unescape(eval(w, "String(document.body ? document.body.innerText : '')"))

    /** How much text the page shows (it grows while the site writes its answer). */
    suspend fun textLength(w: WebView): Int = eval(w, "String(document.body ? document.body.innerText.length : 0)").toIntOrNull() ?: 0

    /**
     * The site's answer, read at the owner's tap: the text they selected, else everything after the last place the request
     * appears on the page (the reply below it). At most 20 000 characters.
     */
    suspend fun answerAfter(w: WebView, snippet: String): String {
        val raw = eval(w, """
            (function(s){ try {
              var sel = String(window.getSelection ? window.getSelection() : '').trim(); if (sel.length > 20) return sel;
              // Found on a whitespace-flattened copy, returned from the page's own text: whole, with its line breaks
              // (code and smali keep their lines), never cut off.
              var t = document.body.innerText; var flat = '', map = [], sp = false;
              for (var k = 0; k < t.length; k++) { var ch = t[k];
                if (/\s/.test(ch)) { if (!sp) { flat += ' '; map.push(k); } sp = true; } else { flat += ch; map.push(k); sp = false; } }
              var i = flat.lastIndexOf(s); if (i < 0) return '';
              var e = i + s.length; return t.slice(e < map.length ? map[e] : t.length).trim();
            } catch(e) { return ''; } })(${WebAiText.jsString(snippet)})
        """.trimIndent())
        return unescape(raw)
    }

    /** evaluateJavascript returns a JSON string; this turns its escapes back into text. */
    fun unescape(s: String): String = runCatching { org.json.JSONArray("[\"$s\"]").getString(0) }.getOrDefault(s)

    /** Reads a blob: download from the page (a picture the site made, say) as bytes; null if it can't. */
    suspend fun blobBytes(w: WebView, url: String): ByteArray? {
        eval(w, """
            (function(){ window.__arinBlob={s:'loading'};
              fetch(${WebAiText.jsString(url)}).then(function(r){return r.blob();}).then(function(b){
                var fr=new FileReader(); fr.onload=function(){ window.__arinBlob={s:'done', d:String(fr.result).split(',')[1]||''}; };
                fr.onerror=function(){ window.__arinBlob={s:'fail'}; }; fr.readAsDataURL(b);
              }).catch(function(){ window.__arinBlob={s:'fail'}; }); return 'ok'; })()
        """.trimIndent())
        repeat(150) {
            when (eval(w, "(window.__arinBlob||{}).s||''")) {
                "done" -> {
                    val len = eval(w, "String(window.__arinBlob.d.length)").toIntOrNull() ?: return null
                    val sb = StringBuilder(len)
                    var i = 0
                    while (i < len) { sb.append(eval(w, "window.__arinBlob.d.substr($i, 500000)")); i += 500_000 }
                    eval(w, "window.__arinBlob=null;'ok'")
                    return runCatching { android.util.Base64.decode(sb.toString(), android.util.Base64.DEFAULT) }.getOrNull()
                }
                "fail" -> return null
            }
            delay(200)
        }
        return null
    }
}
