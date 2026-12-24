package com.arin.brain

import android.net.Uri
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/** The brain picks colours from a few words; Arin's own rules make the rest readable. */
object ThemeMaker {
    var busy by mutableStateOf(false)
    fun make(wish: String) = onMain {
        busy = true
        runCatching {
            val s = Engine.think("Make a colour theme for an app from this wish: $wish\nAnswer with JSON only: {\"name\":\"one or two words\",\"dark\":true or false,\"bg\":\"#RRGGBB\",\"accent\":\"#RRGGBB\",\"second\":\"#RRGGBB\"}. bg is the background: very dark for dark themes, very light for light ones. accent and second must stand out from bg (contrast at least 4.5) and differ clearly from each other.", max = 400)
            val p = Themes.of(JSONObject(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1))); Themes.trying = readable(p)
        }.onFailure { Nav.say(it.message ?: "No theme came back") }
        busy = false
    }
    /** Moves the main colour until letters on it, and it on the background, can be read. */
    fun readable(p: Pal): Pal {
        fun lum(c: Color) = c.red * .2126 + c.green * .7152 + c.blue * .0722
        fun part(v: Float) = if (v <= .03928) v / 12.92 else Math.pow((v + .055) / 1.055, 2.4)
        fun light(c: Color) = .2126 * part(c.red) + .7152 * part(c.green) + .0722 * part(c.blue)
        fun ratio(a: Color, b: Color): Double { val x = light(a); val y = light(b); return (maxOf(x, y) + .05) / (minOf(x, y) + .05) }
        val far = if (lum(p.bg) < .5) Color.White else Color.Black
        fun fix(c: Color): Color {
            var x = c
            repeat(20) { if (ratio(x, p.bg) < 4.2) x = mix(x, far, .08f) }
            return x
        }
        return Pal(p.name, lum(p.bg) < .5, p.bg, fix(p.accent), fix(p.second))
    }
}

@Composable
fun ThemesPage() {
    val p = pal; var wish by remember { mutableStateOf("") }
    DisposableEffect(Unit) { onDispose { Themes.trying = null } }
    fun set(x: Pal) { Themes.trying = null; if (Prefs.followPhone && !x.dark) Prefs.lightTheme = x.name else Prefs.theme = x.name; ChatsWidget.refresh() }
    Page("Themes", actions = { T(p.name, 14f, p.muted, modifier = Modifier.padding(end = 14.dp), lines = 1) }) {
        Panel(pad = 16.dp) {
            Box(Modifier.align(Alignment.End).clip(RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp)).background(p.bubble).padding(horizontal = 14.dp, vertical = 9.dp)) { T(if (p.dark) "Does this look good at night?" else "Can I read this in the sun?", 15f) }
            Spacer(Modifier.height(10.dp)); T("Yes. Every page changes with it, also the terminal and the editor.", 15f); Spacer(Modifier.height(12.dp))
            Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { Btn("Button", height = 40.dp) {}; T("Quiet text", 14f, p.muted); Box(Modifier.size(14.dp).clip(CircleShape).background(p.second)) }
        }
        Themes.trying?.let { t -> Panel(Modifier.padding(top = 12.dp), p.card, 14.dp) { T("Trying on “${t.name}”", 15f, weight = FontWeight.Medium); Spacer(Modifier.height(10.dp)); Row(Modifier, Arrangement.spacedBy(8.dp)) { Btn("Keep it", Modifier.weight(1f), Kind.Violet, radius = 13.dp) { Themes.keep(t); set(t) }; Btn("Don't", Modifier.weight(1f), Kind.VioletLine, radius = 13.dp) { Themes.trying = null } } } }
        Spacer(Modifier.height(14.dp))
        Field(wish, { wish = it }, "Ask the AI: “calm forest at dusk”", onDone = { if (wish.isNotBlank()) ThemeMaker.make(wish) }, trail = { if (ThemeMaker.busy) Busy() else T("Make", 14.5f, p.accent, FontWeight.SemiBold, modifier = Modifier.tap { if (wish.isNotBlank()) ThemeMaker.make(wish) }.padding(8.dp)) })
        listOf("Yours" to Themes.own.toList(), "Light" to Themes.builtIn.filter { !it.dark }, "Dark" to Themes.builtIn.filter { it.dark }).forEach { (n, l) -> if (l.isNotEmpty()) { Label(n)
            l.chunked(3).forEach { row -> Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), Arrangement.spacedBy(10.dp)) { row.forEach { t -> val on = (Themes.trying ?: p).name == t.name
                Column(Modifier.weight(1f)) { Box(Modifier.fillMaxWidth().height(74.dp).clip(RoundedCornerShape(18.dp)).background(t.bg).border(if (on) 2.dp else 1.dp, if (on) p.accent else p.line, RoundedCornerShape(18.dp)).tap("Theme ${t.name}", hold = if (t in Themes.own) ({ Nav.confirm("Delete the theme ${t.name}?", yes = "Delete", danger = true) { Themes.drop(t) } }) else null) { set(t) }) {
                    Peaks(t, Modifier.fillMaxWidth().height(54.dp).align(Alignment.BottomCenter), 2.4f, false); Box(Modifier.padding(start = 26.dp, top = 13.dp).size(9.dp).clip(CircleShape).background(t.second)); Box(Modifier.align(Alignment.TopEnd).padding(top = 12.dp, end = 10.dp).size(46.dp, 11.dp).clip(CircleShape).background(t.bubble)) }
                    T(t.name, 13f, modifier = Modifier.padding(start = 4.dp, top = 5.dp), lines = 1) } }; repeat(3 - row.size) { Spacer(Modifier.weight(1f)) } } } } }
        Panel { RowItem("Pick the colours yourself", icon = Ico.paint, arrow = true) { Nav.sheet { OwnColours() } }; Line(16.dp); RowItem("Text size and fonts", icon = Ico.edit, arrow = true) { Nav.go("fonts") }; Line(16.dp); RowItem("Wallpaper and glass", icon = Ico.image, arrow = true) { Nav.go("wallpaper") }; Line(16.dp); TogRow("Follow light and dark of the phone", "By day: ${Prefs.lightTheme}", Prefs.followPhone) { Prefs.followPhone = it } }
    }
}

@Composable
private fun OwnColours() = Column(Modifier.padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp)) {
    val s = pal; var name by remember { mutableStateOf("Mine") }; var bg by remember { mutableStateOf(s.bg.css()) }; var a by remember { mutableStateOf(s.accent.css()) }; var b by remember { mutableStateOf(s.second.css()) }
    fun p() = hex(bg).let { k -> Pal(name.ifBlank { "Mine" }, k.red * .3 + k.green * .59 + k.blue * .11 < .5, k, hex(a), hex(b)) }
    Head("Your colours", 20f); Field(name, { name = it }, "Name")
    listOf(Triple("Background", bg) { x: String -> bg = x }, Triple("Main colour", a) { x: String -> a = x }, Triple("Second colour", b) { x: String -> b = x }).forEach { (n, v, set) -> Row(Modifier, Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { Box(Modifier.size(38.dp).clip(CircleShape).background(hex(v)).border(1.dp, pal.line2, CircleShape)); T(n, 15f, modifier = Modifier.weight(1f)); Field(v, { set(it); Themes.trying = p() }, "#RRGGBB", Modifier.width(150.dp), mono = true) } }
    Row(Modifier.padding(vertical = 10.dp), Arrangement.spacedBy(10.dp)) { Btn("Try it on", Modifier.weight(1f), Kind.Line) { Themes.trying = p(); Nav.closeSheet() }; Btn("Keep it", Modifier.weight(1f)) { val x = p(); Themes.keep(x); Prefs.theme = x.name; Themes.trying = null; Nav.closeSheet() } }
}

@Composable
fun FontsPage() = Page("Text size and fonts") {
    var tick by remember { mutableIntStateOf(0) }; val names = remember(tick) { Fonts.names }
    Panel(pad = 16.dp) { Head("A heading", 20f); T("The quick brown fox jumps over the lazy dog. 0123456789", 15.5f * Prefs.sizeChat); Mono("val answer = 6 * 7 // code", Prefs.sizeCode, pal.soft, Modifier.padding(top = 6.dp)) }
    Label("Size"); Panel { Slide(Prefs.sizeApp, .8f..1.5f, "Whole app", "${(Prefs.sizeApp * 100).roundToInt()}%") { Prefs.sizeApp = (it * 20).roundToInt() / 20f }; Slide(Prefs.sizeChat, .8f..1.8f, "Answers in chats", "${(Prefs.sizeChat * 100).roundToInt()}%") { Prefs.sizeChat = (it * 20).roundToInt() / 20f }; Slide(Prefs.sizeCode, 9f..22f, "Code", "${Prefs.sizeCode.toInt()}") { Prefs.sizeCode = it.roundToInt().toFloat() }; Slide(Prefs.sizeTerm, 8f..24f, "Terminal", "${Prefs.sizeTerm.toInt()}") { Prefs.sizeTerm = it.roundToInt().toFloat() } }
    listOf(Triple("Text", Prefs.fontApp) { x: String -> Prefs.fontApp = x }, Triple("Headings", Prefs.fontHead) { x: String -> Prefs.fontHead = x }, Triple("Code and terminal", Prefs.fontCode) { x: String -> Prefs.fontCode = x }).forEach { (n, v, set) -> Label(n); @OptIn(ExperimentalLayoutApi::class) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { names.forEach { f -> Chip(f.substringBeforeLast('.').ifBlank { f }, v == f, line = true) { set(f) } } } }
    Spacer(Modifier.height(16.dp)); Btn("Add a font file (.ttf or .otf)", Modifier.fillMaxWidth(), Kind.Line, Ico.plus) { Nav.pick("*/*") { l -> onMain { withContext(Dispatchers.IO) { l.forEach { u -> runCatching { val n = name(u); if (Regex("(?i)\\.(ttf|otf)$").containsMatchIn(n)) { val f = File(Fonts.dir(), n); Prefs.app.contentResolver.openInputStream(u)!!.use { i -> f.outputStream().use { i.copyTo(it) } }; android.graphics.Typeface.createFromFile(f) } else Nav.say("Choose a .ttf or .otf file") }.onFailure { Nav.say("That font can't be used") } } }; tick++ } } }
}
fun name(u: Uri): String { var n = u.lastPathSegment?.substringAfterLast('/') ?: "file"; runCatching { Prefs.app.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) n = it.getString(0) ?: n } }; return n.replace(Regex("[\\\\/:*?\"<>|\\n]"), "_") }

@Composable
fun WallpaperPage() = Page("Wallpaper and glass") {
    Panel { listOf("none" to "None", "peaks" to "Arin's mountains").forEach { (k, n) -> RowItem(n, trail = { if (Prefs.wallpaper == k) Icon24(Ico.check, pal.accent) }) { Prefs.wallpaper = k }; Line(16.dp) }; RowItem("A picture of yours", if (Prefs.wallpaper.startsWith("/")) "In use" else null, icon = Ico.image, arrow = true) { Nav.pick("image/*", false) { l -> l.firstOrNull()?.let { u -> onMain { val f = File(Prefs.app.filesDir, "brain/wall-${System.currentTimeMillis()}.jpg"); val ok = withContext(Dispatchers.IO) { runCatching { f.parentFile?.mkdirs(); val t = File(Prefs.app.cacheDir, "wall.tmp"); Prefs.app.contentResolver.openInputStream(u)!!.use { i -> t.outputStream().use { i.copyTo(it) } }; val d = Pics.small(t, 1800)!!.second; f.writeBytes(android.util.Base64.decode(d, 0)); f.parentFile?.listFiles()?.filter { it.name.startsWith("wall-") && it != f }?.forEach { it.delete() } }.isSuccess }; if (ok) Prefs.wallpaper = f.path else Nav.say("That picture can't be used") } } } } }
    if (Prefs.wallpaper != "none") { Label("Behind the pages"); Panel { Slide(Prefs.wallpaperDim, span(0f, .9f), "Calm the picture", "${(Prefs.wallpaperDim * 100).toInt()}%") { Prefs.wallpaperDim = it }; Slide(Prefs.glass, span(0f, .8f), "See-through panels", "${(Prefs.glass * 100).toInt()}%") { Prefs.glass = it } }; Hint("If words become hard to read, calm the picture more.") }
}
private fun span(a: Float, b: Float) = a..b

// ------------------------------------------------------------------------------------------------ the pet

val pets = listOf("fox" to "Fox", "cat" to "Cat", "owl" to "Owl", "robot" to "Robot")

/** Drawn by hand with a few shapes. It sleeps when nothing happens, looks up while the AI works and hops when it is done. */
fun DrawScope.pet(kind: String, p: Pal, work: Boolean, t: Float, hop: Float) {
    val w = size.width; val u = w / 24f; val body = when (kind) { "fox" -> Color(0xFFF08A4B); "cat" -> Color(0xFF8E9BB0); "owl" -> Color(0xFFB08968); else -> Color(0xFF7FA8C9) }; val pale = mix(body, Color.White, .72f); val dark = Color(0xFF1B222C)
    val dy = -hop * u * 6 + (if (work) kotlin.math.sin(t * 6.28f) * u * .5f else kotlin.math.sin(t * 6.28f) * u * .22f)
    fun oval(x: Float, y: Float, a: Float, b: Float, c: Color) = drawOval(c, Offset((x - a) * u, (y - b) * u + dy), Size(a * 2 * u, b * 2 * u))
    fun tri(vararg q: Float, c: Color) = drawPath(Path().apply { moveTo(q[0] * u, q[1] * u + dy); lineTo(q[2] * u, q[3] * u + dy); lineTo(q[4] * u, q[5] * u + dy); close() }, c)
    if (kind == "fox" || kind == "cat") { oval(18.6f, 17f, 3.1f, 1.9f, body); oval(20.6f, 16f, 1.4f, 1.3f, pale) }
    oval(12f, 17.2f, 5.4f, 4.6f, body); oval(12f, 18.4f, 3.1f, 3.1f, pale)
    when (kind) { "fox", "cat" -> { tri(5.6f, 9f, 6.4f, 2.6f, 10.6f, 6f, c = body); tri(18.4f, 9f, 17.6f, 2.6f, 13.4f, 6f, c = body); tri(6.9f, 7.4f, 7.1f, 4.4f, 9.2f, 6.2f, c = mix(body, dark, .45f)); tri(17.1f, 7.4f, 16.9f, 4.4f, 14.8f, 6.2f, c = mix(body, dark, .45f)) }; "owl" -> { tri(6f, 8f, 6.2f, 3.4f, 9.6f, 6f, c = body); tri(18f, 8f, 17.8f, 3.4f, 14.4f, 6f, c = body) }; else -> { drawLine(dark, Offset(12 * u, 5.4f * u + dy), Offset(12 * u, 2.6f * u + dy), u * .7f); drawCircle(p.second, u * 1.1f, Offset(12 * u, 2.4f * u + dy)) } }
    oval(12f, 10f, 6.6f, 5.4f, body); if (kind == "fox") oval(12f, 12.4f, 4.2f, 2.6f, pale); if (kind == "owl") { oval(9.4f, 9.6f, 2.5f, 2.5f, pale); oval(14.6f, 9.6f, 2.5f, 2.5f, pale) }; if (kind == "robot") drawRoundRect(dark, Offset(7.2f * u, 7.4f * u + dy), Size(9.6f * u, 4.8f * u), androidx.compose.ui.geometry.CornerRadius(2f * u))
    val eye = if (kind == "robot") p.accent else dark; val shut = !work && hop == 0f || t % 1f > .94f
    for (x in listOf(9.4f, 14.6f)) if (shut) drawLine(eye, Offset((x - 1f) * u, 10f * u + dy), Offset((x + 1f) * u, 10f * u + dy), u * .55f, androidx.compose.ui.graphics.StrokeCap.Round) else { oval(x, 9.6f, 1.05f, 1.2f, eye); oval(x + .35f, 9.2f, .35f, .4f, Color.White) }
    if (kind != "robot") oval(12f, 11.7f, .8f, .55f, if (kind == "owl") Color(0xFFE9B44C) else dark)
}

@Composable
fun PetView(kind: String, modifier: Modifier = Modifier) {
    if (kind == "none") return
    val p = pal; val work = Talk.working.isNotEmpty(); val a = rememberInfiniteTransition(label = "pet"); val t by a.animateFloat(0f, 1f, infiniteRepeatable(tween(if (work) 900 else 3600, easing = LinearEasing)), label = "t"); val hop = remember { Animatable(0f) }
    LaunchedEffect(work) { if (!work) { repeat(2) { hop.animateTo(1f, tween(170)); hop.animateTo(0f, tween(190)) } } }
    val still = !Prefs.petMoves || Prefs.petRest && remember { Prefs.app.getSystemService(android.os.PowerManager::class.java).isPowerSaveMode }
    if (kind.startsWith("/")) {
        val pic = remember(kind) { runCatching { android.graphics.BitmapFactory.decodeFile(kind)?.asImageBitmap() }.getOrNull() } ?: return
        androidx.compose.foundation.Image(pic, null, modifier.graphicsLayer { if (!still) translationY = kotlin.math.sin(t * 6.28f) * size.height * .03f - hop.value * size.height * .2f }, contentScale = androidx.compose.ui.layout.ContentScale.Fit)
    } else Canvas(modifier) { pet(kind, p, work, if (still) 0f else t, if (still) 0f else hop.value) }
}

/** The pet on Arin's own pages. It can be dragged; a tap opens the chat that is at work; holding it, or dragging it to the bottom, puts it away. */
@Composable
fun Pet() {
    if (Prefs.pet == "none" || FloatService.petShown) return
    var x by remember { mutableFloatStateOf(Prefs.raw("pet_x").toFloatOrNull() ?: .82f) }; var y by remember { mutableFloatStateOf(Prefs.raw("pet_y").toFloatOrNull() ?: .62f) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = with(LocalDensity.current) { (maxWidth - (Prefs.petSize + 2).dp).toPx() }; val h = with(LocalDensity.current) { (maxHeight - (Prefs.petSize + 2).dp).toPx() }
        PetView(Prefs.pet, Modifier.offset { IntOffset((x * w).roundToInt(), (y * h).roundToInt()) }.size(Prefs.petSize.dp).semantics { contentDescription = "Pet" }
            .pointerInput(Unit) { detectDragGestures(onDragEnd = { if (y >= .99f) { y = .62f; FloatService.choose("none"); Nav.say("The pet is put away. Settings, Pet brings it back.") } else { Prefs.raw("pet_x", "$x"); Prefs.raw("pet_y", "$y") } }) { c, d -> c.consume(); x = (x + d.x / w).coerceIn(0f, 1f); y = (y + d.y / h).coerceIn(0f, 1f) } }
            .pointerInput(Unit) { detectTapGestures(onLongPress = { Nav.confirm("Put the pet away?", "Settings, Pet brings it back.", "Put it away") { FloatService.choose("none") } }) { Talk.working.firstOrNull()?.let { Talk.show(it) } ?: Nav.say(listOf("Nothing to do. Shall we make something?", "I am here.", "All quiet.").random()) } })
    }
}

@Composable
fun PetPage() = Page("Pet") {
    Hint("It sleeps while nothing happens, wakes while the AI works, and hops when the work is done. Tap the one you have again, hold it on the screen, or drag it to the bottom, and it goes away.")
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { pets.forEach { (k, n) -> Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(pal.panel).border(1.dp, if (Prefs.pet == k) pal.accent else Color.Transparent, RoundedCornerShape(18.dp)).tap(n) { FloatService.choose(if (Prefs.pet == k) "none" else k) }.padding(10.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) { PetView(k, Modifier.size(56.dp)); T(n, 13f) } } }
    Spacer(Modifier.height(12.dp)); Panel { RowItem("No pet", trail = { if (Prefs.pet == "none") Icon24(Ico.check, pal.accent) }) { FloatService.choose("none") }; Line(16.dp); TogRow("Also over other apps", "Needs Android's permission to show over other apps", Prefs.petOver) { FloatService.pet(it) } }
}
