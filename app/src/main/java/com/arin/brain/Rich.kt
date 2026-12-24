package com.arin.brain

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject

/** Colours for code. Small and quick: comments, words in quotation marks, numbers, the language's own words, names of functions. */
object Hue {
    private val c = "abstract as async await auto bool boolean break byte case catch char class const constexpr continue data default delete do double else enum export extends extern final finally float for from fun function go goto if implements import in inline instanceof int interface internal is lateinit let long match module mut namespace native new null object open operator out override package private protected public ref register return sealed short signed static struct super suspend switch synchronized template this throw throws trait transient true false try type typedef typeof union unsigned until use using val var virtual void volatile when where while with yield fn impl pub self Self mod crate dyn move loop nil defer chan map range select undefined NaN"
    private val py = "and as assert async await break class continue def del elif else except False finally for from global if import in is lambda None nonlocal not or pass raise return True try while with yield self match case print"
    private val sh = "if then else elif fi for while do done case esac in function return exit export local set unset echo cd source alias read shift trap test sudo apt-get apt npm npx node python3 git pip cat grep sed awk ls mkdir rm cp mv chmod curl"
    private val sql = "select from where and or not insert into values update set delete create table alter drop index join left right inner outer on group by order having limit offset union as distinct null primary key foreign references default unique integer text real blob varchar if exists begin commit"
    private fun words(l: String) = when (l) { "py", "python" -> py; "sh", "bash", "shell", "zsh", "console" -> sh; "sql" -> sql + " " + sql.uppercase(); "json" -> "true false null"; "css", "scss", "md", "markdown", "txt", "text", "xml", "html", "svg", "yaml", "yml", "toml", "ini", "" -> "true false null yes no"; else -> c }.split(' ').toHashSet()
    private val sets = HashMap<String, HashSet<String>>()
    fun lang(file: String): String = when (val e = file.substringAfterLast('.', "").lowercase()) { "kt", "kts" -> "kotlin"; "py" -> "python"; "js", "mjs", "cjs", "jsx" -> "js"; "ts", "tsx" -> "ts"; "htm", "html", "xml", "svg", "vue" -> "html"; "h", "hpp", "cc", "cpp", "c" -> "cpp"; "rs" -> "rust"; "yml" -> "yaml"; "bash" -> "sh"; else -> e }

    fun code(s: String, language: String, p: Pal): AnnotatedString = buildAnnotatedString {
        append(s)
        if (s.length > 60_000) return@buildAnnotatedString
        val l = language.lowercase(); val set = sets.getOrPut(l) { words(l) }
        val cm = SpanStyle(p.muted, fontStyle = FontStyle.Italic); val st = SpanStyle(p.ok); val nu = SpanStyle(p.warn); val kw = SpanStyle(if (p.dark) mix(p.second, Color.White, .25f) else p.second); val fnc = SpanStyle(p.blue)
        val hash = l in setOf("py", "python", "sh", "bash", "shell", "zsh", "console", "yaml", "yml", "toml", "ini", "rb", "ruby", "r", "dockerfile", "makefile"); val slash = !hash && l !in setOf("html", "xml", "css", "md", "markdown", "json", "sql"); val tags = l in setOf("html", "xml")
        var i = 0; val n = s.length
        fun until(t: String, from: Int) = s.indexOf(t, from).let { if (it < 0) n else it + t.length }
        while (i < n) {
            val ch = s[i]
            when {
                hash && ch == '#' && (i == 0 || s[i - 1].isWhitespace()) || slash && s.startsWith("//", i) || l == "sql" && s.startsWith("--", i) -> { val e = s.indexOf('\n', i).let { if (it < 0) n else it }; addStyle(cm, i, e); i = e }
                (slash || l == "css" || l == "scss" || l == "sql") && s.startsWith("/*", i) -> { val e = until("*/", i + 2); addStyle(cm, i, e); i = e }
                tags && s.startsWith("<!--", i) -> { val e = until("-->", i + 4); addStyle(cm, i, e); i = e }
                s.startsWith("\"\"\"", i) || s.startsWith("'''", i) -> { val e = until(s.substring(i, i + 3), i + 3); addStyle(st, i, e); i = e }
                ch == '"' || ch == '`' || ch == '\'' && !(i > 0 && s[i - 1].isLetterOrDigit()) -> { var e = i + 1; while (e < n && s[e] != ch && (ch == '`' || s[e] != '\n')) e += if (s[e] == '\\') 2 else 1; e = minOf(n, e + 1); addStyle(if (l == "json" && Regex("\\s*:").matchesAt(s, e)) fnc else st, i, e); i = e }
                tags && ch == '<' && i + 1 < n && (s[i + 1].isLetter() || s[i + 1] == '/') -> { var e = i + 2; while (e < n && (s[e].isLetterOrDigit() || s[e] in "-:.")) e++; addStyle(kw, i, e); i = e }
                ch.isDigit() && (i == 0 || !(s[i - 1].isLetterOrDigit() || s[i - 1] == '_')) -> { var e = i + 1; while (e < n && (s[e].isLetterOrDigit() || s[e] == '.' || s[e] == '_')) e++; addStyle(nu, i, e); i = e }
                ch.isLetter() || ch == '_' || ch == '$' || ch == '@' -> { var e = i + 1; while (e < n && (s[e].isLetterOrDigit() || s[e] == '_' || s[e] == '$' || (l == "css" && s[e] == '-'))) e++; val w = s.substring(i, e); if (w in set) addStyle(kw, i, e) else if (e < n && s[e] == '(') addStyle(fnc, i, e) else if (ch == '@') addStyle(nu, i, e); i = e }
                else -> i++
            }
        }
    }
    fun diff(s: String, p: Pal): AnnotatedString = buildAnnotatedString {
        append(s); var at = 0
        s.split('\n').forEach { r -> val e = at + r.length; if (r.startsWith("+")) addStyle(SpanStyle(p.ok, background = p.ok.copy(alpha = .10f)), at, e) else if (r.startsWith("-")) addStyle(SpanStyle(p.warn, background = p.warn.copy(alpha = .10f)), at, e) else if (r.startsWith("@@") || r.startsWith("diff ")) addStyle(SpanStyle(p.blue), at, e); at = e + 1 }
    }
}

/** An answer cut into its parts. */
private sealed interface Part {
    class Code(val lang: String, val code: String, val open: Boolean) : Part; class H(val n: Int, val s: String) : Part; class Li(val mark: String, val s: String, val deep: Int) : Part; class Quote(val s: String) : Part; class P(val s: String) : Part
    class Grid(val rows: List<List<String>>) : Part; class Maths(val s: String) : Part; object Rule : Part
}

private val mathIn = Regex("""\\\((.+?)\\\)|(?<![\\$\w])\$(?![\s$\d])((?:[^$\n\\]|\\.)+?)(?<!\s)\$(?![\w$])|(?<![\\$\w])\$((?:\d[^$\n]*[\\^_=+{}][^$\n]*?))(?<!\s)\$(?!\w)""")

private fun cut(text: String): List<Part> {
    val out = ArrayList<Part>(); val rows = text.replace("\r", "").split('\n'); val para = StringBuilder(); var i = 0
    fun flush() { if (para.isNotBlank()) out += Part.P(para.toString().trim()); para.clear() }
    fun cells(r: String) = r.trim().trim('|').split(Regex("(?<!\\\\)\\|")).map { it.trim().replace("\\|", "|") }
    while (i < rows.size) {
        val r = rows[i]; val t = r.trim()
        val fence = Regex("^(`{3,}|~{3,})\\s*([\\w+#.-]*).*$").find(t)
        when {
            fence != null -> { flush(); val end = fence.groupValues[1]; val b = StringBuilder(); i++; var closed = false; while (i < rows.size) { if (rows[i].trim().startsWith(end) && rows[i].trim().trim(end[0]).isEmpty()) { closed = true; break }; b.append(rows[i]).append('\n'); i++ }; out += Part.Code(fence.groupValues[2].lowercase(), b.toString().trimEnd('\n'), !closed) }
            t.startsWith("$$") || t.startsWith("\\[") -> { flush(); val e = if (t.startsWith("$$")) "$$" else "\\]"; val b = StringBuilder(t.drop(2)); while (!b.contains(e) && i + 1 < rows.size) b.append('\n').append(rows[++i]); val s = b.toString(); out += Part.Maths(s.substringBefore(e).trim()); val more = s.substringAfter(e, "").trim(); if (more.isNotEmpty()) para.append(more).append('\n') }
            Regex("^#{1,6}\\s+\\S").containsMatchIn(t) -> { flush(); val n = t.takeWhile { it == '#' }.length; out += Part.H(n, t.drop(n).trim().trimEnd('#').trim()) }
            Regex("^([-*_])(\\s*\\1){2,}$").matches(t) -> { flush(); out += Part.Rule }
            t.startsWith("|") && i + 1 < rows.size && Regex("^\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)*\\|?$").matches(rows[i + 1].trim()) -> { flush(); val g = arrayListOf(cells(t)); i += 2; while (i < rows.size && rows[i].contains('|') && rows[i].isNotBlank()) { g += cells(rows[i]); i++ }; i--; out += Part.Grid(g) }
            Regex("^\\s*([-*+]|\\d{1,3}[.)])\\s+\\S").containsMatchIn(r) -> { flush(); val m = Regex("^(\\s*)([-*+]|\\d{1,3}[.)])\\s+(.*)$").find(r)!!; out += Part.Li(if (m.groupValues[2][0].isDigit()) m.groupValues[2] else "•", m.groupValues[3], m.groupValues[1].replace("\t", "    ").length / 2) }
            t.startsWith(">") -> { flush(); val b = StringBuilder(t.drop(1).trim()); while (i + 1 < rows.size && rows[i + 1].trim().startsWith(">")) b.append('\n').append(rows[++i].trim().drop(1).trim()); out += Part.Quote(b.toString()) }
            t.isEmpty() -> flush()
            out.lastOrNull() is Part.Li && para.isEmpty() && r.startsWith("  ") -> { val l = out.removeAt(out.lastIndex) as Part.Li; out += Part.Li(l.mark, l.s + "\n" + t, l.deep) }
            else -> para.append(t).append('\n')
        }
        i++
    }
    flush(); return out
}

/** Bold, italic, code, links and crossed-out words inside a line. */
private fun inline(s: String, p: Pal): AnnotatedString = buildAnnotatedString {
    val rx = Regex("""`([^`\n]+)`|\*\*(.+?)\*\*|__(.+?)__|~~(.+?)~~|(?<![\w*])\*(?!\s)([^*\n]+?)(?<!\s)\*(?!\w)|(?<!\w)_(?!\s)([^_\n]+?)(?<!\s)_(?!\w)|!?\[([^\]\n]*)]\(([^()\s]+(?:\([^()]*\))?[^()\s]*)[^)]*\)|(https?://[^\s<>()\[\]"']+[^\s<>()\[\]"'.,;:!?])""", RegexOption.DOT_MATCHES_ALL)
    var at = 0
    for (m in rx.findAll(s)) {
        append(s.substring(at, m.range.first)); at = m.range.last + 1; val g = m.groupValues
        when {
            g[1].isNotEmpty() -> withStyle(SpanStyle(fontFamily = Fonts.of(Prefs.fontCode), background = p.panel3, fontSize = .92f.em())) { append(g[1]) }
            g[2].isNotEmpty() || g[3].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(inline(g[2] + g[3], p)) }
            g[4].isNotEmpty() -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(g[4]) }
            g[5].isNotEmpty() || g[6].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(inline(g[5] + g[6], p)) }
            g[8].isNotEmpty() -> link(g[8], p) { append(g[7].ifEmpty { g[8] }) }
            else -> link(g[9], p) { append(g[9]) }
        }
    }
    append(s.substring(at))
}
private fun Float.em() = androidx.compose.ui.unit.TextUnit(this, androidx.compose.ui.unit.TextUnitType.Em)
private inline fun AnnotatedString.Builder.link(u: String, p: Pal, f: AnnotatedString.Builder.() -> Unit) = withLink(LinkAnnotation.Clickable(u, TextLinkStyles(SpanStyle(p.accent, textDecoration = TextDecoration.Underline))) { if (u.startsWith("http")) { if (Prefs.links == "phone") Nav.open(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(u))) else Nav.go("browser", u) } else Nav.go("code", u) }) { f() }

@Composable
fun Rich(text: String, size: Float = 15.5f * Prefs.sizeChat, project: String = "") {
    val p = pal
    val parts = remember(text) { cut(text) }
    SelectionContainer {
        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(9.dp)) {
            parts.forEach { x ->
                when (x) {
                    is Part.P -> if (Prefs.maths && mathIn.containsMatchIn(x.s)) WebBlock(x.s, "text") else T(remember(x.s, p) { inline(x.s, p) }, size)
                    is Part.H -> T(remember(x.s, p) { inline(x.s, p) }, size * when (x.n) { 1 -> 1.36f; 2 -> 1.22f; 3 -> 1.10f; else -> 1.02f }, font = Fonts.of(Prefs.fontHead), modifier = Modifier.padding(top = 5.dp), height = 1.3f)
                    is Part.Li -> Row(Modifier.padding(start = (x.deep * 14).dp), Arrangement.spacedBy(9.dp)) {
                        val box = Regex("^\\[([ xX])]\\s+").find(x.s)
                        if (box != null) Icon24(if (box.groupValues[1] == " ") Ico.square else Ico.check, if (box.groupValues[1] == " ") p.muted else p.ok, 19.dp, modifier = Modifier.padding(top = 2.dp)) else T(x.mark, size, p.accent, FontWeight.Medium)
                        val s = if (box != null) x.s.substring(box.value.length) else x.s
                        if (Prefs.maths && mathIn.containsMatchIn(s)) WebBlock(s, "text") else T(remember(s, p) { inline(s, p) }, size, modifier = Modifier.weight(1f))
                    }
                    is Part.Quote -> Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(12.dp)) { Box(Modifier.width(3.dp).fillMaxHeight().background(p.line2)); T(remember(x.s, p) { inline(x.s, p) }, size, p.soft) }
                    is Part.Rule -> Line()
                    is Part.Maths -> if (Prefs.maths) WebBlock(x.s, "maths") else CodeBox("maths", x.s, project)
                    is Part.Code -> if (Prefs.diagrams && x.lang == "mermaid" && !x.open) WebBlock(x.code, "mermaid") else CodeBox(x.lang, x.code, project)
                    is Part.Grid -> Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) { Grid(x.rows, p) }
                }
            }
        }
    }
}

@Composable
private fun Grid(rows: List<List<String>>, p: Pal) {
    val n = rows.maxOf { it.size }
    val w = remember(rows) { (0 until n).map { c -> (rows.maxOf { it.getOrElse(c) { "" }.length } * 8.8f + 30f).coerceIn(60f, 240f) } }
    Column(Modifier.clip(RoundedCornerShape(14.dp)).background(p.panel)) {
        rows.forEachIndexed { i, r ->
            if (i > 0) Box(Modifier.width(w.sum().dp).height(1.dp).background(p.line))
            Row(Modifier.background(if (i == 0) p.panel2 else Color.Transparent)) { for (c in 0 until n) T(inline(r.getOrElse(c) { "" }, p), 14f, if (i == 0) p.text else p.soft, modifier = Modifier.width(w[c].dp).padding(horizontal = 12.dp, vertical = 8.dp)) }
        }
    }
}

@Composable
fun CodeBox(lang: String, code: String, project: String = "") {
    val p = pal; var wrap by remember { mutableStateOf(false) }; var all by remember { mutableStateOf(false) }
    val rows = remember(code) { code.count { it == '\n' } + 1 }; val shown = if (all || rows <= 40) code else code.lineSequence().take(36).joinToString("\n")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.code)) {
        Row(Modifier.fillMaxWidth().background(p.panel2).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Mono(lang.ifBlank { "text" }, 12.5f, p.muted, Modifier.weight(1f))
            if (lang in setOf("sh", "bash", "shell", "zsh", "console", "python", "py", "js", "javascript", "html")) IconBtn(Ico.play, "Run this code", p.accent, 17.dp, 42.dp) { runCode(lang, code, project) }
            IconBtn(Ico.load, "Save as a file", p.muted, 17.dp, 42.dp) { Nav.prompt("Save as", "snippet." + ext(lang), "Name", "It goes into this chat's project folder.") { n -> onMain { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { Engine.file((project.ifBlank { Talk.now.folder }) + "/" + n).apply { parentFile?.mkdirs() }.writeText(code) } }.onSuccess { Nav.say("Saved: $n") }.onFailure { Nav.say("It could not be saved") } } } }
            IconBtn(if (wrap) Ico.menu else Ico.tree, if (wrap) "Long lines on one line" else "Wrap long lines", p.muted, 17.dp, 42.dp) { wrap = !wrap }
            IconBtn(Ico.copy, "Copy the code", p.muted, 17.dp, 42.dp) { Out.copy(code) }
        }
        Box(Modifier.fillMaxWidth().then(if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())).padding(14.dp)) { T(remember(shown, lang, p) { if (lang == "diff") Hue.diff(shown, p) else Hue.code(shown, lang, p) }, Prefs.sizeCode, font = Fonts.of(Prefs.fontCode), height = 1.5f) }
        if (rows > 40) Box(Modifier.fillMaxWidth().tap { all = !all }.padding(12.dp), Alignment.Center) { T(if (all) "Show less" else "Show all $rows lines", 13.5f, p.accent, FontWeight.Medium) }
    }
}
private fun ext(l: String) = when (l) { "python", "py" -> "py"; "bash", "shell", "sh", "zsh", "console" -> "sh"; "javascript", "js" -> "js"; "kotlin" -> "kt"; "markdown" -> "md"; "" , "text" -> "txt"; else -> l }
private fun runCode(lang: String, code: String, project: String) = onMain {
    val dir = project.ifBlank { Talk.now.folder }
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Engine.file(dir).mkdirs() }
    if (lang == "html") { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Engine.file("$dir/snippet.html").writeText(code) }; Nav.go("preview", "$dir/snippet.html"); return@onMain }
    val f = "$dir/.snippet." + ext(lang); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Engine.file(f).writeText(code) }
    Runs.start((when (ext(lang)) { "py" -> "python3 "; "js" -> "node "; else -> "bash " }) + "'$f'", dir, "The code from the chat"); Nav.go("run", dir)
}

/** Maths and diagrams: drawn by KaTeX and Mermaid, which come with Arin and work offline. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebBlock(s: String, kind: String) {
    val p = pal; val id = kind + p.name + s.hashCode(); val h = remember { mutableIntStateOf(heights[id] ?: if (kind == "text") 28 else 60) }; val size = 15.5f * Prefs.sizeChat * Prefs.sizeApp
    val now = rememberUpdatedState(s); val nowKey = rememberUpdatedState(id)
    Box(Modifier.fillMaxWidth().then(if (kind == "mermaid") Modifier.clip(RoundedCornerShape(14.dp)).background(p.panel).tap("Open the diagram large") { Nav.go("diagram", s) } else Modifier).padding(if (kind == "mermaid") 10.dp else 0.dp)) {
        key(p.name, kind, size) { AndroidView({ c ->
            WebView(c).apply {
                fill(); tag = id; setBackgroundColor(0); isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = kind == "maths"; settings.javaScriptEnabled = true; isLongClickable = false; if (kind == "mermaid") setOnTouchListener { _, _ -> false }
                addJavascriptInterface(object { @JavascriptInterface fun text() = now.value; @JavascriptInterface fun tall(n: Int) { onMain { if (n > 0 && n != h.intValue) { h.intValue = n; heights[nowKey.value] = n } } } }, "Arin")
                loadDataWithBaseURL("file:///android_asset/brain/web/", page(s, kind, p, size), "text/html", "utf-8", null)
            }
        }, Modifier.fillMaxWidth().height(h.intValue.dp), update = { w -> if (w.tag != id) { w.tag = id; w.evaluateJavascript("window.show&&show()", null) } }, onRelease = { it.destroy() }) }
    }
}
private val heights = HashMap<String, Int>()

/** The small page behind WebBlock and the large diagram view. */
fun page(s: String, kind: String, p: Pal, size: Float, zoom: Boolean = false): String {
    val js = JSONObject.quote(s).replace("</", "<\\/")
    val head = "<!doctype html><html><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1${if (zoom) "" else ",user-scalable=no"}'><style>body{margin:0;color:${p.text.css()};font:${size}px/1.45 Roboto,sans-serif;overflow-wrap:break-word;${if (zoom) "padding:14px" else ""}}code{background:${p.panel3.css()};border-radius:5px;padding:0 4px}#x{display:flow-root}#x .katex-display{margin:4px 0;padding:3px 0;overflow-x:auto;overflow-y:hidden}a{color:${p.accent.css()}}svg{max-width:100%${if (zoom) ";height:auto" else ""}}pre{white-space:pre-wrap;color:${p.warn.css()}}</style>"
    // The page asks for its text itself, so an answer that is still being written is drawn again without loading the page again.
    val tell = "var x=document.getElementById('x');function tell(){window.Arin&&Arin.tall(Math.ceil(x.getBoundingClientRect().height)+2)}function text(){return window.Arin&&Arin.text?Arin.text():$js}"
    if (kind == "mermaid") return "$head<script src=mermaid.min.js></script></head><body><div id=x></div><style>#x .nodeLabel,#x .edgeLabel,#x .cluster-label,#x .messageText,#x .actor>tspan,#x .titleText,#x .taskText,#x .legend text{color:${p.text.css()}!important;fill:${p.text.css()}!important}@supports not (color:color(from red srgb r g b)){#x svg text,#x svg tspan{fill:${p.text.css()}!important}}</style><script>$tell;mermaid.initialize({startOnLoad:false,securityLevel:'strict',theme:'base',themeVariables:{darkMode:${p.dark},background:'${p.panel.css()}',primaryColor:'${p.panel3.css()}',primaryTextColor:'${p.text.css()}',primaryBorderColor:'${p.accent.css()}',lineColor:'${p.soft.css()}',secondaryColor:'${p.card.css()}',tertiaryColor:'${p.fill.css()}',fontFamily:'Roboto',fontSize:'15px'}});var n=0;function show(){var s=text(),k=++n;mermaid.render('d'+k,s).then(function(r){if(k==n){x.innerHTML=r.svg;tell()}}).catch(function(e){if(k==n){x.textContent='';var q=document.createElement('pre');q.textContent=s;x.appendChild(q);tell()}})}show();window.ResizeObserver&&new ResizeObserver(tell).observe(x)</script></body></html>"
    return "$head<link rel=stylesheet href=katex.min.css><script src=katex.min.js></script><script src=mhchem.min.js></script></head><body><div id=x></div><script>$tell;function show(){var s=text();x.textContent='';" +
        (if (kind == "maths") "try{katex.render(s,x,{displayMode:true,throwOnError:false,trust:false})}catch(e){x.textContent=s}" else
            "var rx=/\\\\\\((.+?)\\\\\\)|\\\$((?:[^\$\\n\\\\]|\\\\.)+?)\\\$|\\*\\*(.+?)\\*\\*|`([^`]+)`|\\*([^*\\n]+)\\*/g,at=0,m;while(m=rx.exec(s)){x.appendChild(document.createTextNode(s.slice(at,m.index)));at=rx.lastIndex;var e=document.createElement(m[3]?'b':m[4]?'code':m[5]?'i':'span');if(m[1]||m[2]){try{katex.render(m[1]||m[2],e,{throwOnError:false})}catch(z){e.textContent=m[0]}}else e.textContent=m[3]||m[4]||m[5];x.appendChild(e)}x.appendChild(document.createTextNode(s.slice(at)));") +
        "tell()}show();document.fonts&&document.fonts.ready.then(tell);window.addEventListener('resize',tell);window.ResizeObserver&&new ResizeObserver(tell).observe(x)</script></body></html>"
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DiagramPage(s: String) {
    val p = pal
    Column(Modifier.fillMaxSize()) {
        TopBar("Diagram") { IconBtn(Ico.copy, "Copy its text") { Out.copy(s) } }
        AndroidView({ c -> WebView(c).apply { fill(); setBackgroundColor(0); settings.javaScriptEnabled = true; settings.builtInZoomControls = true; settings.displayZoomControls = false; settings.useWideViewPort = true; loadDataWithBaseURL("file:///android_asset/brain/web/", page(s, "mermaid", p, 16f, true), "text/html", "utf-8", null) } }, Modifier.weight(1f).fillMaxWidth(), onRelease = { it.destroy() })
        Spacer(Modifier.navigationBarsPadding())
    }
}
