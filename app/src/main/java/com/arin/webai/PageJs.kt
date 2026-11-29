package com.arin.webai

import android.webkit.WebView
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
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

    suspend fun eval(w: WebView, js: String): String = suspendCancellableCoroutine { c ->
        w.evaluateJavascript(js) { r -> if (c.isActive) c.resume(r?.trim('"') ?: "") }
    }

    /**
     * Gives the file to the page: (1) the site's own upload field, else (2) pasted — or dropped — into the chat box.
     * Returns "input", "pasted", "dropped", or "ignored"/"nobox"/"error:…" when the site took no file.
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
              var inputs = Array.from(document.querySelectorAll('input[type=file]')).filter(function(x){ return !x.disabled; });
              if (inputs.length) {
                var inp = inputs[inputs.length-1]; inp.files = dt().files;
                inp.dispatchEvent(new Event('input',{bubbles:true})); inp.dispatchEvent(new Event('change',{bubbles:true}));
                return 'input';
              }
              var box = __arinTarget(); if (!box) return 'nobox';
              box.focus();
              var p = new ClipboardEvent('paste', {clipboardData: dt(), bubbles:true, cancelable:true});
              box.dispatchEvent(p); if (p.defaultPrevented) return 'pasted';
              var d = dt();
              ['dragenter','dragover'].forEach(function(t){ box.dispatchEvent(new DragEvent(t,{dataTransfer:d,bubbles:true,cancelable:true})); });
              var dr = new DragEvent('drop',{dataTransfer:d,bubbles:true,cancelable:true}); box.dispatchEvent(dr);
              return dr.defaultPrevented ? 'dropped' : 'ignored';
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
