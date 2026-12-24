// Arin's terminal page. Written for Arin; it uses xterm.js (MIT). Built with: esbuild term-src.js --bundle --minify --format=iife --outfile=term.js
import {Terminal} from "@xterm/xterm"
import {FitAddon} from "@xterm/addon-fit"
let term, fit, ctrl = false, alt = false
const enc = new TextEncoder(), out = s => { const b = enc.encode(s); let x = ""; for (let i = 0; i < b.length; i++) x += String.fromCharCode(b[i]); Arin.typed(btoa(x)) }
window.Te = {
  look(c, size, font) {
    const theme = {background: c.bg, foreground: c.text, cursor: c.accent, cursorAccent: c.bg, selectionBackground: c.pick, black: c.dark ? "#2b333f" : "#1b222c", red: c.warn, green: c.ok, yellow: c.amber, blue: c.name, magenta: c.key, cyan: c.accent, white: c.dark ? "#c9d1d9" : "#5b6574", brightBlack: c.dim, brightRed: c.warn, brightGreen: c.ok, brightYellow: c.amber, brightBlue: c.name, brightMagenta: c.key, brightCyan: c.accent, brightWhite: c.text}
    document.body.style.background = c.bg
    if (!term) {
      term = new Terminal({theme, fontSize: size, fontFamily: font, cursorBlink: true, scrollback: 8000, allowProposedApi: true, convertEol: false, minimumContrastRatio: 4})
      fit = new FitAddon(); term.loadAddon(fit); term.open(document.getElementById("t"))
      const a = term.textarea; if (a) { a.setAttribute("autocomplete", "off"); a.setAttribute("autocorrect", "off"); a.setAttribute("autocapitalize", "off"); a.setAttribute("spellcheck", "false") }
      term.onData(s => {
        if (ctrl && s.length === 1) { const k = s.toUpperCase().charCodeAt(0); if (k >= 64 && k <= 95) s = String.fromCharCode(k - 64); else if (s === " ") s = "\x00"; else if (s === "/") s = "\x1f" }
        if (alt) s = "\x1b" + s
        if (ctrl || alt) { ctrl = alt = false; Arin.mods() }
        out(s)
      })
      term.onResize(z => Arin.sized(z.cols, z.rows))
      // Fingers scroll the past, or the program itself when it fills the screen (less, vim, htop).
      let y = 0, rest = 0, moved = false, speed = 0, run = 0
      const by = px => { rest += px; const h = term.element.clientHeight / term.rows; const n = Math.trunc(rest / h); if (!n) return; rest -= n * h; if (term.buffer.active.type === "alternate") out((n > 0 ? "\x1b[B" : "\x1b[A").repeat(Math.min(6, Math.abs(n)))); else term.scrollLines(n) }
      const box = document.getElementById("t")
      box.addEventListener("touchstart", e => { y = e.touches[0].clientY; moved = false; speed = 0; cancelAnimationFrame(run) }, {capture: true, passive: true})
      box.addEventListener("touchmove", e => { if (e.touches.length > 1) return; const d = y - e.touches[0].clientY; if (Math.abs(d) > 3 || moved) { moved = true; y = e.touches[0].clientY; speed = d; by(d); e.preventDefault(); e.stopPropagation() } }, {capture: true, passive: false})
      box.addEventListener("touchend", e => { if (moved) { e.preventDefault(); e.stopPropagation(); if (term.buffer.active.type !== "alternate") { const glide = () => { speed *= .94; if (Math.abs(speed) > .6) { by(speed); run = requestAnimationFrame(glide) } }; glide() } } else term.focus() }, {capture: true})
      new ResizeObserver(() => this.fit()).observe(box)
    } else { term.options.theme = theme; term.options.fontSize = size; term.options.fontFamily = font }
    this.fit()
  },
  fit() { try { fit.fit(); Arin.sized(term.cols, term.rows) } catch (e) {} },
  feed(b) { const s = atob(b), u = new Uint8Array(s.length); for (let i = 0; i < s.length; i++) u[i] = s.charCodeAt(i); term.write(u) },
  reset() { term.reset() }, focus() { term.focus() }, end() { term.scrollToBottom() },
  mod(c, a) { ctrl = c; alt = a; term.focus() },
  key(s) { if (alt) { s = "\x1b" + s; alt = false; Arin.mods() } if (ctrl) { ctrl = false; Arin.mods() } if (term.modes.applicationCursorKeysMode) s = s.replace(/^\x1b\[([ABCDHF])$/, "\x1bO$1"); out(s); term.scrollToBottom() },
  paste(s) { term.paste(s) },
  text(n) { const b = term.buffer.active, r = []; for (let i = Math.max(0, b.length - (n || 100000)); i < b.length; i++) { const l = b.getLine(i); if (!l) continue; const s = l.translateToString(true); if (l.isWrapped && r.length) r[r.length - 1] += s; else r.push(s) } return r.join("\n").replace(/\n+$/, "") },
  picked() { return term.getSelection() }
}
Arin.ready()
