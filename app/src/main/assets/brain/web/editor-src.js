// Arin's code editor page. Written for Arin; it uses CodeMirror (MIT). Built with: esbuild editor-src.js --bundle --minify --format=iife --outfile=editor.js
import {EditorState, Compartment, EditorSelection} from "@codemirror/state"
import {EditorView, keymap, lineNumbers, highlightActiveLine, highlightActiveLineGutter, drawSelection, dropCursor, highlightSpecialChars, rectangularSelection} from "@codemirror/view"
import {history, defaultKeymap, historyKeymap, undo, redo, indentWithTab, toggleComment, selectAll, indentMore, indentLess, undoDepth, redoDepth, moveLineUp, moveLineDown, deleteLine, copyLineDown} from "@codemirror/commands"
import {searchKeymap, highlightSelectionMatches, search, setSearchQuery, SearchQuery, findNext, findPrevious, replaceNext, replaceAll} from "@codemirror/search"
import {bracketMatching, indentOnInput, foldGutter, foldKeymap, syntaxHighlighting, HighlightStyle, StreamLanguage, indentUnit} from "@codemirror/language"
import {autocompletion, closeBrackets, closeBracketsKeymap, completionKeymap, completeAnyWord} from "@codemirror/autocomplete"
import {tags as t} from "@lezer/highlight"
import {javascript} from "@codemirror/lang-javascript"
import {html} from "@codemirror/lang-html"
import {css} from "@codemirror/lang-css"
import {json} from "@codemirror/lang-json"
import {python} from "@codemirror/lang-python"
import {markdown} from "@codemirror/lang-markdown"
import {xml} from "@codemirror/lang-xml"
import {java} from "@codemirror/lang-java"
import {cpp} from "@codemirror/lang-cpp"
import {rust} from "@codemirror/lang-rust"
import {sql} from "@codemirror/lang-sql"
import {php} from "@codemirror/lang-php"
import {yaml} from "@codemirror/lang-yaml"
import {go} from "@codemirror/lang-go"
import {kotlin, dart, scala, csharp} from "@codemirror/legacy-modes/mode/clike"
import {shell} from "@codemirror/legacy-modes/mode/shell"
import {toml} from "@codemirror/legacy-modes/mode/toml"
import {ruby} from "@codemirror/legacy-modes/mode/ruby"
import {lua} from "@codemirror/legacy-modes/mode/lua"
import {swift} from "@codemirror/legacy-modes/mode/swift"
import {dockerFile} from "@codemirror/legacy-modes/mode/dockerfile"
import {properties} from "@codemirror/legacy-modes/mode/properties"
import {groovy} from "@codemirror/legacy-modes/mode/groovy"
import {perl} from "@codemirror/legacy-modes/mode/perl"
import {r} from "@codemirror/legacy-modes/mode/r"

const old = m => StreamLanguage.define(m)
function lang(name) {
  const e = name.toLowerCase().split("/").pop(), x = e.includes(".") ? e.split(".").pop() : e
  switch (x) {
    case "js": case "mjs": case "cjs": case "jsx": return javascript({jsx: true})
    case "ts": case "tsx": return javascript({jsx: x === "tsx", typescript: true})
    case "html": case "htm": case "vue": case "svelte": return html()
    case "css": case "scss": case "less": return css()
    case "json": case "webmanifest": return json()
    case "py": return python()
    case "md": case "markdown": return markdown()
    case "xml": case "svg": return xml()
    case "java": return java()
    case "c": case "h": case "cc": case "cpp": case "hpp": case "ino": return cpp()
    case "rs": return rust()
    case "sql": return sql()
    case "php": return php()
    case "yml": case "yaml": return yaml()
    case "go": return go()
    case "kt": case "kts": return old(kotlin)
    case "dart": return old(dart)
    case "scala": return old(scala)
    case "cs": return old(csharp)
    case "sh": case "bash": case "zsh": case "bashrc": case "profile": return old(shell)
    case "toml": return old(toml)
    case "rb": return old(ruby)
    case "lua": return old(lua)
    case "swift": return old(swift)
    case "dockerfile": return old(dockerFile)
    case "properties": case "ini": case "env": case "conf": case "cfg": return old(properties)
    case "gradle": case "groovy": return old(groovy)
    case "pl": return old(perl)
    case "r": return old(r)
  }
  return []
}

const look = new Compartment(), wrap = new Compartment(), read = new Compartment()
let colours = {}, size = 13, font = "monospace", wrapped = false, view, now = "", states = {}, quiet = false
const theme = () => [EditorView.theme({
  "&": {color: colours.text, backgroundColor: colours.bg, height: "100%", fontSize: size + "px"},
  ".cm-scroller": {fontFamily: font, lineHeight: "1.55", overscrollBehavior: "contain"},
  ".cm-content": {caretColor: colours.accent, paddingBottom: "45vh"},
  ".cm-cursor": {borderLeftColor: colours.accent, borderLeftWidth: "2px"},
  "&.cm-focused .cm-selectionBackground, .cm-selectionBackground, .cm-content ::selection": {backgroundColor: colours.pick + " !important"},
  ".cm-gutters": {backgroundColor: colours.bg, color: colours.dim, border: "none"},
  ".cm-activeLine, .cm-activeLineGutter": {backgroundColor: colours.row},
  ".cm-foldGutter span": {color: colours.dim},
  ".cm-searchMatch": {backgroundColor: colours.pick, outline: "1px solid " + colours.accent}, ".cm-searchMatch-selected": {backgroundColor: colours.accent, color: colours.on},
  ".cm-tooltip": {backgroundColor: colours.panel, color: colours.text, border: "1px solid " + colours.line, borderRadius: "10px", overflow: "hidden"}, ".cm-tooltip-autocomplete ul li": {padding: "7px 10px !important"}, ".cm-tooltip-autocomplete ul li[aria-selected]": {backgroundColor: colours.fill, color: colours.text},
  ".cm-matchingBracket": {backgroundColor: colours.fill + " !important", outline: "none"}, ".cm-panels": {display: "none"}
}, {dark: colours.dark}), syntaxHighlighting(HighlightStyle.define([
  {tag: [t.comment, t.lineComment, t.blockComment], color: colours.dim, fontStyle: "italic"}, {tag: [t.string, t.special(t.string), t.regexp], color: colours.ok}, {tag: [t.number, t.bool, t.null, t.atom, t.unit, t.color], color: colours.warn},
  {tag: [t.keyword, t.operatorKeyword, t.modifier, t.tagName, t.controlKeyword, t.definitionKeyword, t.moduleKeyword], color: colours.key}, {tag: [t.function(t.variableName), t.function(t.propertyName), t.className, t.typeName, t.definition(t.function(t.variableName))], color: colours.name},
  {tag: [t.attributeName, t.propertyName], color: colours.prop}, {tag: t.heading, color: colours.key, fontWeight: "bold"}, {tag: t.link, color: colours.name, textDecoration: "underline"}, {tag: t.emphasis, fontStyle: "italic"}, {tag: t.strong, fontWeight: "bold"}, {tag: t.invalid, color: colours.warn}
]))]

function make(name, text, ro) {
  const unit = /(^|\n)\t/.test(text) ? "\t" : /\n {2}\S/.test(text) ? "  " : "    "
  return EditorState.create({doc: text, extensions: [
    lineNumbers(), highlightActiveLineGutter(), highlightSpecialChars(), history(), foldGutter(), drawSelection(), dropCursor(), indentOnInput(), bracketMatching(), closeBrackets(), autocompletion({override: null, activateOnTyping: true}), EditorState.languageData.of(() => [{autocomplete: completeAnyWord}]),
    rectangularSelection(), highlightActiveLine(), highlightSelectionMatches(), search({top: true}), indentUnit.of(unit), EditorState.tabSize.of(4), text.length < 1500000 ? lang(name) : [],
    keymap.of([...closeBracketsKeymap, ...defaultKeymap, ...searchKeymap, ...historyKeymap, ...foldKeymap, ...completionKeymap, indentWithTab]), look.of(theme()), wrap.of(wrapped ? EditorView.lineWrapping : []), read.of(EditorState.readOnly.of(!!ro)),
    EditorView.contentAttributes.of({autocapitalize: "off", autocorrect: "off", spellcheck: "false", "aria-label": "Code"}),
    EditorView.updateListener.of(u => {
      if (u.docChanged && !quiet) window.Arin && Arin.changed(now, undoDepth(u.state) > 0, redoDepth(u.state) > 0)
      if (u.selectionSet || u.docChanged) { const h = u.state.selection.main.head, l = u.state.doc.lineAt(h); window.Arin && Arin.cursor(l.number, h - l.from + 1, u.state.selection.main.to - u.state.selection.main.from) }
    })]})
}
let q = null
window.Ed = {
  look(c, s, f, w) { colours = c; size = s; font = f; wrapped = w; document.body.style.background = c.bg; for (const k in states) if (k !== now) states[k] = states[k].update({effects: [look.reconfigure(theme()), wrap.reconfigure(w ? EditorView.lineWrapping : [])]}).state; if (view) view.dispatch({effects: [look.reconfigure(theme()), wrap.reconfigure(w ? EditorView.lineWrapping : [])]}) },
  open(id, name, text, line, ro) {
    if (view && now) states[now] = view.state
    now = id; const st = states[id] || make(name, text, ro)
    if (!view) view = new EditorView({state: st, parent: document.body}); else view.setState(st)
    if (line) this.line(line)
  },
  put(id, text) { const s = id === now ? view.state : states[id]; if (!s) return; if (s.doc.toString() === text) return; if (id === now) { quiet = true; const h = Math.min(view.state.selection.main.head, text.length); view.dispatch({changes: {from: 0, to: s.doc.length, insert: text}, selection: {anchor: h}}); quiet = false } else states[id] = s.update({changes: {from: 0, to: s.doc.length, insert: text}}).state },
  get(id) { return (id === now ? view.state : states[id]).doc.toString() },
  close(id) { delete states[id]; if (now === id) now = "" },
  line(n) { const l = view.state.doc.line(Math.max(1, Math.min(n, view.state.doc.lines))); view.dispatch({selection: {anchor: l.from}, effects: EditorView.scrollIntoView(l.from, {y: "center"})}) },
  type(s, back) { view.dispatch(view.state.changeByRange(r => ({changes: {from: r.from, to: r.to, insert: s}, range: EditorSelection.cursor(r.from + s.length - (back || 0))})), {scrollIntoView: true}); view.focus() },
  go(c) { ({undo, redo, comment: toggleComment, all: selectAll, more: indentMore, less: indentLess, up: moveLineUp, down: moveLineDown, del: deleteLine, twice: copyLineDown})[c](view); view.focus() },
  move(d) { const s = view.state.selection.main; let p = s.head; const l = view.state.doc.lineAt(p); if (d === "left") p = Math.max(0, p - 1); else if (d === "right") p = Math.min(view.state.doc.length, p + 1); else if (d === "home") p = l.from; else if (d === "end") p = l.to; else { const r = view.moveVertically(s, d === "down"); p = r.head } view.dispatch({selection: {anchor: p}, scrollIntoView: true}); view.focus() },
  picked() { const s = view.state.selection.main; return view.state.sliceDoc(s.from, s.to) },
  find(text, regex, kase, word, to) { q = new SearchQuery({search: text, regexp: regex, caseSensitive: kase, wholeWord: word, replace: to || ""}); view.dispatch({effects: setSearchQuery.of(q)}); if (!text || !q.valid) return 0; let n = 0; const c = q.getCursor(view.state); while (!c.next().done && n < 9999) n++; return n },
  step(back) { (back ? findPrevious : findNext)(view) }, swap(all) { (all ? replaceAll : replaceNext)(view) },
  blur() { view && view.contentDOM.blur() }
}
window.Arin && Arin.ready()
