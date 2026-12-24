package com.arin.brain

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arin.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// ------------------------------------------------------------------------------------------------ colours

fun mix(a: Color, b: Color, t: Float) = lerp(a, b, t)
fun hex(s: String): Color = runCatching { Color(android.graphics.Color.parseColor(s.trim().let { if (it.startsWith("#")) it else "#$it" })) }.getOrDefault(Color.Gray)
fun Color.css(): String = String.format("#%06X", toArgb() and 0xFFFFFF)
private fun onOf(c: Color) = if (c.luminance() > 0.24f) mix(c, Color.Black, 0.86f) else Color.White

/** One theme. Four colours are chosen, the rest follows from them, so a theme made by the AI is always readable. */
@Immutable
class Pal(val name: String, val dark: Boolean, val bg: Color, val accent: Color, val second: Color, given: Color? = null, exact: Boolean = false) {
    private val far = if (dark) Color.White else Color.Black
    val text = given ?: if (dark) mix(Color.White, bg, 0.07f) else mix(Color.Black, accent, 0.12f)
    val panel = if (exact) Color(0xFF151A22) else if (dark) mix(bg, far, 0.045f) else mix(bg, Color.White, 0.85f)
    val panel2 = if (exact) Color(0xFF1C222B) else if (dark) mix(bg, far, 0.08f) else mix(bg, far, 0.045f)
    val panel3 = if (exact) Color(0xFF242B35) else if (dark) mix(bg, far, 0.13f) else mix(bg, far, 0.09f)
    val line = if (exact) Color(0xFF262E39) else mix(bg, far, if (dark) 0.12f else 0.10f)
    val line2 = if (exact) Color(0xFF39424F) else mix(bg, far, if (dark) 0.24f else 0.22f)
    val soft = if (exact) Color(0xFFB4BDC9) else mix(text, bg, 0.22f)
    val muted = if (exact) Color(0xFF9AA4B2) else mix(text, bg, 0.34f)
    val fill = if (exact) Color(0xFF123B3A) else mix(bg, accent, if (dark) 0.24f else 0.17f)
    val fill2 = if (exact) Color(0xFF14524E) else mix(bg, accent, if (dark) 0.36f else 0.30f)
    val bubble = if (exact) Color(0xFF173B3D) else mix(bg, accent, if (dark) 0.22f else 0.17f)
    val card = if (exact) Color(0xFF221E3D) else mix(bg, second, if (dark) 0.17f else 0.12f)
    val card2 = if (exact) Color(0xFF3A3069) else mix(bg, second, if (dark) 0.34f else 0.28f)
    val onAccent = if (exact) Color(0xFF03211F) else onOf(accent)
    val onSecond = onOf(second)
    val ok = if (dark) Color(0xFF9BCB6B) else Color(0xFF3B7A1E)
    val warn = if (dark) Color(0xFFF0A98F) else Color(0xFFB23B1E)
    val amber = if (dark) Color(0xFFE9B44C) else Color(0xFF8A5A00)
    val blue = if (dark) Color(0xFF6BB8F0) else Color(0xFF1B66B0)
    val code = if (dark) mix(bg, Color.Black, 0.22f) else mix(bg, Color.White, 0.55f)
    fun hand(h: String): Color = (when (h) { "claude" -> Color(0xFFF08A6B); "codex" -> Color(0xFF6BB8F0); "opencode" -> Color(0xFF9BCB6B); "dsh" -> Color(0xFF8B9CF6); "agy" -> Color(0xFFE9B44C); else -> accent }).let { if (dark || h == "arin" || h == "") it else mix(it, Color.Black, 0.30f) }
    fun json() = json("name" to name, "dark" to dark, "bg" to bg.css(), "accent" to accent.css(), "second" to second.css(), "text" to text.css())
}

object Themes {
    private fun d(n: String, bg: Long, a: Long, s: Long) = Pal(n, true, Color(bg), Color(a), Color(s))
    private fun l(n: String, bg: Long, a: Long, s: Long) = Pal(n, false, Color(bg), Color(a), Color(s))
    val builtIn = listOf(
        Pal("Porcelain", false, Color(0xFFF7F7FA), Color(0xFFB45F06), Color(0xFF2F66C9), Color(0xFF1C1C22)), l("First Light", 0xFFF6F8FA, 0xFF0B7A6E, 0xFF6A5AE0), l("Snowline", 0xFFEEF3FC, 0xFF2560B8, 0xFFC27420), l("Lagoon", 0xFFE4F4F6, 0xFF0E6C80, 0xFFC63F50),
        l("Marigold", 0xFFFFF6DC, 0xFF9A5410, 0xFF2A7364), l("Orchid", 0xFFFAECF6, 0xFF9A2579, 0xFF2F6CC2), l("Moss", 0xFFEFF5E6, 0xFF46731C, 0xFFB44E14),
        l("Paper", 0xFFFBF7F0, 0xFF7A4B2A, 0xFF35617F), l("Rose Dawn", 0xFFFFF0F0, 0xFFB3304A, 0xFF3F64A8), l("Clear Sky", 0xFFEAF6FF, 0xFF0A62A0, 0xFFB95518),
        l("Mint", 0xFFECFBF3, 0xFF0B7146, 0xFF6F45C2), l("Lavender", 0xFFF3F0FE, 0xFF5B45C8, 0xFFAF4470), l("Dune", 0xFFF7F1E6, 0xFF805300, 0xFF0C6D76),
        Pal("Night Peak", true, Color(0xFF0E1117), Color(0xFF2EC4B6), Color(0xFF8B7CF6), Color(0xFFE6EDF3), exact = true),
        d("Deep Sea", 0xFF04161F, 0xFF4FC3DC, 0xFFE9B44C), d("Ember", 0xFF1B0F0A, 0xFFF08A6B, 0xFF7CC4B0), d("Pine", 0xFF0B160D, 0xFF7FCB8A, 0xFFE9B44C),
        d("Plum", 0xFF170F1D, 0xFFC39BF5, 0xFF6BB8F0), d("Graphite", 0xFF151515, 0xFFE2E2E2, 0xFFF08A6B), d("True Black", 0xFF000000, 0xFF2EC4B6, 0xFF8B7CF6),
        d("Cocoa", 0xFF17110D, 0xFFD9A066, 0xFF8FBF9F), d("Storm", 0xFF10151C, 0xFF86A8E7, 0xFFF0C36B), d("Cherry", 0xFF1A0B10, 0xFFFF8098, 0xFF8FD3FF),
        d("Neon", 0xFF0A0A14, 0xFF50F0C0, 0xFFFF7AD9), d("Aurora", 0xFF0A1418, 0xFF7CF0B0, 0xFFB59CFF),
    )
    /** Themes the owner made or let the AI make. */
    val own = mutableStateListOf<Pal>()
    /** A theme that is only being tried on. */
    var trying by mutableStateOf<Pal?>(null)
    fun load() { if (own.isEmpty()) own += JSONArray(Prefs.raw("themes_own").ifBlank { "[]" }).objects().map(::of) }
    fun of(j: JSONObject) = Pal(j.optString("name", "Mine"), j.optBoolean("dark", true), hex(j.optString("bg", "#0E1117")), hex(j.optString("accent", "#2EC4B6")), hex(j.optString("second", "#8B7CF6")), j.optString("text").takeIf { it.isNotBlank() }?.let(::hex))
    fun keep(p: Pal) { own.removeAll { it.name == p.name }; own += p; save() }
    fun drop(p: Pal) { own.removeAll { it.name == p.name }; save() }
    private fun save() = Prefs.raw("themes_own", jarr(own.map { it.json() }).toString())
    fun all() = builtIn + own
    fun find(n: String) = all().firstOrNull { it.name == n } ?: builtIn.first { it.name == "Night Peak" }
}

val LocalPal = staticCompositionLocalOf { Themes.builtIn[12] }
val pal: Pal @Composable @ReadOnlyComposable get() = LocalPal.current

// ------------------------------------------------------------------------------------------------ fonts

object Fonts {
    val lexend = FontFamily(Font(R.font.lexend_regular, FontWeight.Normal), Font(R.font.lexend_medium, FontWeight.Medium), Font(R.font.lexend_semibold, FontWeight.SemiBold))
    val jet = FontFamily(Font(R.font.jetbrains_mono, FontWeight.Normal), Font(R.font.jetbrains_mono_bold, FontWeight.Bold))
    fun dir() = File(Prefs.app.filesDir, "brain/fonts").apply { mkdirs() }
    /** Font files the owner added. */
    fun mine(): List<String> = dir().listFiles().orEmpty().map { it.name }.sorted()
    val names get() = listOf("Roboto", "Lexend", "JetBrains Mono", "Serif", "Cursive") + mine()
    private val made = HashMap<String, FontFamily>()
    fun of(n: String): FontFamily = when (n) {
        "Lexend" -> lexend; "JetBrains Mono" -> jet; "Serif" -> FontFamily.Serif; "Cursive" -> FontFamily.Cursive; "Roboto", "" -> FontFamily.Default
        else -> made.getOrPut(n) { runCatching { FontFamily(Font(File(dir(), n).takeIf { it.exists() }!!)) }.getOrDefault(FontFamily.Default) }
    }
}

// ------------------------------------------------------------------------------------------------ icons (drawn by hand, 24 x 24)

object Ico {
    const val menu = "M4 7h16M4 12h11M4 17h16"; const val back = "M14 5l-7 7 7 7"; const val next = "M9 5l7 7-7 7"; const val down = "M6 9l6 6 6-6"; const val up = "M12 19V5M6 11l6-6 6 6"
    const val edit = "M12 4H6a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-6M9 15l1-4 8-8 3 3-8 8z"; const val plus = "M12 5v14M5 12h14"; const val x = "M6 6l12 12M18 6L6 18"; const val check = "M5 12.5l4.500 4.500L19 7"
    const val search = "M4.500 11a6.500 6.500 0 1 0 13 0a6.500 6.500 0 1 0-13 0M16 16l4.500 4.500"; const val mic = "M12 3a3 3 0 0 1 3 3v5a3 3 0 0 1-6 0V6a3 3 0 0 1 3-3zM5 11a7 7 0 0 0 14 0M12 18v3"
    const val wave = "M4 10v4M8 7v10M12 4v16M16 8v8M20 10v4"; const val dots = "M12 5.500h.01M12 12h.01M12 18.500h.01"; const val stop = "M7 7h10v10H7z"; const val chat = "M4 5h16v11H10l-4 4v-4H4z"
    const val code = "M8 7l-5 5 5 5M16 7l5 5-5 5"; const val term = "M4 7l5 5-5 5M12 18h8"; const val folder = "M3 18V6h6l2 3h10v9z"; const val pages = "M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 17a3 3 0 1 0 6 0a3 3 0 1 0-6 0"
    const val box = "M4 8l8-4 8 4v8l-8 4-8-4zM4 8l8 4 8-4M12 12v8"; const val game = "M7 8h10a4 4 0 0 1 4 4v1a4 4 0 0 1-7 2.600h-4A4 4 0 0 1 3 13v-1a4 4 0 0 1 4-4zM8 10.500v3M6.500 12h3M16 12h.01"
    const val movie = "M4 6h16v12H4zM10 9.500l5 2.500-5 2.500z"; const val mini = "M5 5h6v6H5zM14 5h5v6h-5zM5 14h6v5H5zM16.500 14v5M14 16.500h5"; const val play = "M7 4l12 8-12 8z"
    const val git = "M6 8v8M18 10c0 4-6 4-12 6M4 6a2 2 0 1 0 4 0a2 2 0 1 0-4 0M4 18a2 2 0 1 0 4 0a2 2 0 1 0-4 0M16 8a2 2 0 1 0 4 0a2 2 0 1 0-4 0"
    const val globe = "M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0M3 12h18M12 3c3 3 3 15 0 18c-3-3-3-15 0-18"; const val file = "M5 4h9l5 5v11H5zM14 4v5h5M9 14h6"; const val bag = "M4 7h16v12H4zM9 7V4h6v3M4 12h16"
    const val screen = "M3 5h18v11H3zM9 20h6M12 16v4"; const val team = "M9 11a3.500 3.500 0 1 0 0-7a3.500 3.500 0 0 0 0 7zM2.500 20c0-4 3-6 6.500-6s6.500 2 6.500 6M16 4.500a3.500 3.500 0 0 1 0 6.500M18 14.500c2 .8 3.500 2.600 3.500 5.500"
    const val hub = "M12 3v4M12 17v4M3 12h4M17 12h4M8 12a4 4 0 1 0 8 0a4 4 0 1 0-8 0"; const val star = "M12 3l2.200 6.800L21 12l-6.800 2.200L12 21l-2.200-6.800L3 12l6.800-2.200z"; const val plug = "M9 4v4M15 4v4M6 8h12v4a6 6 0 0 1-12 0zM12 18v3"
    const val book = "M4 5h5a3 3 0 0 1 3 3v12a3 3 0 0 0-3-2H4zM20 5h-5a3 3 0 0 0-3 3v12a3 3 0 0 1 3-2h5z"; const val mark = "M6 4h12v16l-6-4-6 4z"; const val undo = "M4 9h10a5 5 0 0 1 0 10H8M8 5L4 9l4 4"
    const val note = "M5 4h14v16H5zM9 9h6M9 13h6M9 17h3"; const val lock = "M6 11h12v9H6zM8.500 11V8a3.500 3.500 0 0 1 7 0v3M12 15v2"; const val float = "M4 5h11v8H8l-4 3zM11 17h5l4 3v-9h-2"
    const val wifi = "M5 12a10 10 0 0 1 14 0M8 15.500a6 6 0 0 1 8 0M12 19h.01M2 8.500a15 15 0 0 1 20 0"; const val shield = "M12 3l7 3v5c0 5-3 8-7 10c-4-2-7-5-7-10V6z"; const val load = "M12 4v10M8 10l4 4 4-4M5 19h14"
    const val again = "M20 12a8 8 0 1 1-2.300-5.600M20 4v4h-4"; const val paint = "M12 3a9 9 0 1 0 0 18c1.600 0 2-1 1.600-2.200-.5-1.600.4-2.800 2-2.800H18a3 3 0 0 0 3-3c0-5.500-4-10-9-10zM8 10h.01M12 7.500h.01M16 10h.01"
    const val tune = "M4 7h9M19 7h1M4 17h1M11 17h9M13.400 7a2.600 2.600 0 1 0 5.200 0a2.600 2.600 0 1 0-5.200 0M5.400 17a2.600 2.600 0 1 0 5.200 0a2.600 2.600 0 1 0-5.200 0"
    const val link = "M10 14a4 4 0 0 0 5.700 0l3-3A4 4 0 0 0 13 5.300l-1 1M14 10a4 4 0 0 0-5.700 0l-3 3A4 4 0 0 0 11 18.700l1-1"; const val tree = "M5 5h5M5 12h5M10 12h9M10 5v14h9M10 19h9"
    const val addUser = "M10 11a3.500 3.500 0 1 0 0-7a3.500 3.500 0 0 0 0 7zM3.500 20c0-4 3-6 6.500-6 1.500 0 2.800.3 4 1M18 13v7M14.500 16.500h7"; const val bin = "M5 7h14M9 7V4h6v3M7 7l1 13h8l1-13M10 11v5M14 11v5"
    const val phone = "M8 3h8v18H8zM11 18h2"; const val copy = "M9 9h11v11H9zM5 15H4V4h11v1"; const val share = "M12 15V4M8 8l4-4 4 4M5 13v7h14v-7"; const val pin = "M9 4h6l-1 6 3 3H7l3-3zM12 13v7"
    const val eye = "M2.500 12s3.500-6.500 9.500-6.500 9.500 6.500 9.500 6.500-3.500 6.500-9.500 6.500S2.500 12 2.500 12zM9.300 12a2.700 2.700 0 1 0 5.400 0a2.700 2.700 0 1 0-5.400 0"; const val bell = "M6 17V11a6 6 0 0 1 12 0v6l1.500 2h-15zM10 21h4"
    const val clock = "M3.500 12a8.500 8.500 0 1 0 17 0a8.500 8.500 0 1 0-17 0M12 7v5l3.500 2"; const val chart = "M4 20V4M4 20h16M8 16v-5M12 16V7M16 16v-3"; const val help = "M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0M9.500 9.500a2.500 2.500 0 1 1 3.500 2.300c-.8.4-1 .9-1 1.700M12 16.800h.01"
    const val full = "M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5"; const val image = "M4 5h16v14H4zM4 16l5-5 4 4 2.500-2.500L20 17M15 9h.01"; const val battery = "M3 8h15v8H3zM21 11v2M6 11v2M9 11v2"
    const val heart = "M12 20S4 15 4 9.500A4 4 0 0 1 12 8a4 4 0 0 1 8 1.500C20 15 12 20 12 20z"; const val bolt = "M13 3L5 14h6l-1 7 8-11h-6z"; const val at = "M8 12a4 4 0 1 0 8 0a4 4 0 1 0-8 0M16 8v5a2.500 2.500 0 0 0 5 0v-1a9 9 0 1 0-3.500 7.100"
    const val flag = "M6 21V4h12l-2.500 4L18 12H6"; const val door = "M5 21V3h10v18M15 8h4v13H3M11.500 12h.01"; const val info = "M3 12a9 9 0 1 0 18 0a9 9 0 1 0-18 0M12 11v5.500M12 7.500h.01"; const val square = "M5 5h14v14H5z"
    const val thumb = "M7 11v9H4v-9zM7 12l4-8c1.700 0 2.500 1.200 2.200 2.800L12.800 9H19c1.200 0 1.800 1 1.500 2.200l-1.600 7c-.3 1.100-1 1.800-2.200 1.800H7"; const val thumbDown = "M7 13V4H4v9zM7 12l4 8c1.700 0 2.500-1.200 2.200-2.800L12.800 15H19c1.200 0 1.800-1 1.500-2.200l-1.600-7C18.600 4.700 17.900 4 16.700 4H7"
    const val sdcard = "M7 3h8l4 4v14H5V5zM9 6v3M12 6v3"; const val moon = "M19 14.500A7.500 7.500 0 0 1 9.500 5 7.500 7.500 0 1 0 19 14.500z"; const val rocket = "M12 3c4 2.500 5 7 4 12h-8C7 10 8 5.500 12 3zM8 12l-3 3v3l3-2M16 12l3 3v3l-3-2M10.500 19l1.500 2 1.500-2M12 9h.01"
}

private val paths = HashMap<String, Path>()

@Composable
fun Icon24(d: String, color: Color = pal.text, size: Dp = 24.dp, stroke: Float = 1.9f, modifier: Modifier = Modifier) {
    val p = remember(d) { paths.getOrPut(d) { PathParser().parsePathString(d).toPath() } }
    Canvas(modifier.size(size)) { scale(this.size.width / 24f, Offset.Zero) { drawPath(p, color, style = Stroke(if (d == Ico.dots) 3.4f else stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)) } }
}

/** Arin's mountains: the drawing of the new-chat page, the terminal's greeting and the theme cards. */
@Composable
fun Peaks(p: Pal, modifier: Modifier = Modifier, stroke: Float = 3f, back: Boolean = true) = Canvas(modifier) {
    val w = size.width; val h = size.height; val s = stroke * density
    fun line(pts: List<Pair<Float, Float>>, c: Color, k: Float) = drawPath(Path().apply { pts.forEachIndexed { i, (x, y) -> if (i == 0) moveTo(x * w, y * h) else lineTo(x * w, y * h) } }, c, style = Stroke(k, cap = StrokeCap.Round, join = StrokeJoin.Round))
    if (back) line(listOf(-.01f to .99f, .12f to .79f, .265f to .95f, .435f to .64f, .615f to .94f, .815f to .67f, 1.01f to .96f), mix(p.bg, p.accent, .42f), s * .82f)
    line(listOf(-.01f to .87f, .18f to .54f, .305f to .73f, .50f to .23f, .672f to .64f, .79f to .43f, 1.01f to .82f), p.accent, s)
    if (back) {
        val r = w * .165f
        drawArc(mix(p.bg, p.second, .45f), 190f, 150f, false, Offset(w * .515f - r, h * .28f - r * .94f), androidx.compose.ui.geometry.Size(r * 2, r * 2), style = Stroke(s * .6f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(s * 1.5f, s * 2.6f))))
        drawCircle(p.second, w * .026f, Offset(w * .672f, h * .20f))
    }
}

// ------------------------------------------------------------------------------------------------ building blocks

@Composable
fun T(s: String, size: Float = 15f, color: Color = pal.text, weight: FontWeight = FontWeight.Normal, font: FontFamily? = null, modifier: Modifier = Modifier, lines: Int = Int.MAX_VALUE, align: TextAlign? = null, height: Float = 1.42f) =
    Text(Tr.of(s), modifier, color, size.sp, letterSpacing = 0.sp, fontWeight = weight, fontFamily = font ?: Fonts.of(Prefs.fontApp), maxLines = lines, overflow = TextOverflow.Ellipsis, textAlign = align, lineHeight = (size * height).sp)

@Composable
fun T(s: AnnotatedString, size: Float = 15f, color: Color = pal.text, font: FontFamily? = null, modifier: Modifier = Modifier, lines: Int = Int.MAX_VALUE, height: Float = 1.42f) =
    Text(s, modifier, color, size.sp, letterSpacing = 0.sp, fontFamily = font ?: Fonts.of(Prefs.fontApp), maxLines = lines, overflow = TextOverflow.Ellipsis, lineHeight = (size * height).sp)

@Composable
fun Head(s: String, size: Float = 23f, modifier: Modifier = Modifier, color: Color = pal.text, lines: Int = 2) = T(s, size, color, FontWeight.SemiBold, Fonts.of(Prefs.fontHead), modifier.semantics { heading() }, lines, height = 1.25f)

@Composable
fun Label(s: String, color: Color = pal.muted, modifier: Modifier = Modifier) = T(s, 14f, color, FontWeight.Medium, modifier = modifier.padding(start = 4.dp, top = 18.dp, bottom = 8.dp).semantics { heading() })

@Composable
fun Mono(s: String, size: Float = 13f, color: Color = pal.text, modifier: Modifier = Modifier, lines: Int = Int.MAX_VALUE) = T(s, size, color, font = Fonts.of(Prefs.fontCode), modifier = modifier, lines = lines, height = 1.5f)

/** A tap that shows it was felt. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.tap(label: String? = null, hold: (() -> Unit)? = null, role: Role = Role.Button, enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val m = if (label != null) this.semantics { contentDescription = label } else this
    return if (hold == null) m.clickable(enabled = enabled, onClickLabel = label, role = role, onClick = onClick) else m.combinedClickable(enabled = enabled, role = role, onLongClick = hold, onClick = onClick)
}

@Composable
fun IconBtn(d: String, label: String, tint: Color = pal.text, size: Dp = 24.dp, box: Dp = 48.dp, bg: Color = Color.Transparent, hold: (() -> Unit)? = null, onClick: () -> Unit) =
    Box(Modifier.size(box).clip(CircleShape).background(bg).tap(label, hold, onClick = onClick), Alignment.Center) { Icon24(d, tint, size) }

enum class Kind { Fill, Line, Violet, VioletLine, Soft, Warn }

@Composable
fun Btn(s: String, modifier: Modifier = Modifier, kind: Kind = Kind.Fill, icon: String? = null, on: Boolean = true, radius: Dp = 24.dp, height: Dp = 46.dp, onClick: () -> Unit) {
    val p = pal
    val (bg, fg) = when (kind) {
        Kind.Fill -> p.accent to p.onAccent; Kind.Violet -> p.second to p.onSecond; Kind.Soft -> p.panel3 to p.text; Kind.Warn -> Color.Transparent to p.warn
        Kind.Line, Kind.VioletLine -> Color.Transparent to p.text
    }
    val shape = RoundedCornerShape(radius)
    Row(modifier.heightIn(min = height).clip(shape).background(if (on) bg else p.panel2).then(when (kind) { Kind.Line -> Modifier.border(1.dp, p.line2, shape); Kind.VioletLine -> Modifier.border(1.dp, mix(p.card, p.second, .55f), shape); Kind.Warn -> Modifier.border(1.dp, mix(p.bg, p.warn, .5f), shape); else -> Modifier })
        .tap(enabled = on, onClick = onClick).padding(horizontal = 18.dp, vertical = 8.dp), Arrangement.Center, Alignment.CenterVertically) {
        if (icon != null) { Icon24(icon, if (on) fg else p.muted, 18.dp); Spacer(Modifier.width(8.dp)) }
        T(s, 15f, if (on) fg else p.muted, FontWeight.SemiBold, lines = 2, align = TextAlign.Center)
    }
}

@Composable
fun Chip(s: String, on: Boolean = false, icon: String? = null, modifier: Modifier = Modifier, line: Boolean = false, hold: (() -> Unit)? = null, onClick: () -> Unit) {
    val p = pal; val shape = RoundedCornerShape(20.dp)
    Row(modifier.heightIn(min = 36.dp).clip(shape).background(if (on) (if (line) p.fill else p.accent) else p.panel2).then(if (line) Modifier.border(1.dp, if (on) p.accent else p.line2, shape) else Modifier)
        .tap(hold = hold, onClick = onClick).semantics { selected = on }.padding(horizontal = 14.dp, vertical = 7.dp), Arrangement.spacedBy(7.dp), Alignment.CenterVertically) {
        val fg = if (on && !line) p.onAccent else p.text
        if (icon != null) Icon24(icon, fg, 16.dp)
        T(s, 13.5f, fg, FontWeight.Medium, lines = 1)
    }
}

/** One of a few choices, side by side. */
@Composable
fun <X> Seg(all: List<Pair<X, String>>, now: X, modifier: Modifier = Modifier, strong: Boolean = false, pick: (X) -> Unit) {
    val p = pal
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (p.dark) mix(p.panel, p.bg, .55f) else p.panel2).padding(4.dp), Arrangement.spacedBy(4.dp)) {
        all.forEach { (v, s) ->
            val on = v == now
            Box(Modifier.weight(1f).heightIn(min = 44.dp).clip(RoundedCornerShape(13.dp)).background(if (on) (if (strong) p.fill2 else p.panel3) else Color.Transparent).tap(role = Role.Tab) { pick(v) }.semantics { selected = on }.padding(horizontal = 6.dp, vertical = 6.dp), Alignment.Center) {
                T(s, 14f, if (on) p.text else p.soft, FontWeight.Medium, lines = 2, align = TextAlign.Center)
            }
        }
    }
}

@Composable
fun Tog(on: Boolean, label: String, onChange: (Boolean) -> Unit) {
    val p = pal; val x by animateDpAsState(if (on) 21.dp else 3.dp, label = "switch")
    Box(Modifier.size(56.dp, 44.dp).semantics { contentDescription = label; stateDescription = if (on) "On" else "Off" }.clickable(remember { MutableInteractionSource() }, null, role = Role.Switch) { onChange(!on) }, Alignment.Center) {
        Box(Modifier.size(46.dp, 28.dp).clip(CircleShape).background(if (on) p.accent else p.panel3)) { Box(Modifier.offset(x, 3.dp).size(22.dp).clip(CircleShape).background(if (on) p.onAccent else p.muted)) }
    }
}

@Composable
fun glassy(c: Color): Color = if (Prefs.glass <= 0f || Prefs.wallpaper == "none") c else c.copy(alpha = 1f - Prefs.glass)

@Composable
fun Panel(modifier: Modifier = Modifier, color: Color = pal.panel, pad: Dp = 0.dp, radius: Dp = 18.dp, border: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    val s = RoundedCornerShape(radius)
    Column(modifier.fillMaxWidth().clip(s).background(glassy(color)).then(if (border != null) Modifier.border(1.dp, border, s) else Modifier).padding(pad), content = content)
}

@Composable
fun Line(pad: Dp = 0.dp) = Box(Modifier.fillMaxWidth().padding(horizontal = pad).height(1.dp).background(pal.line))

@Composable
fun RowItem(title: String, sub: String? = null, value: String? = null, icon: String? = null, tint: Color = pal.accent, dot: Color? = null, arrow: Boolean = false, hold: (() -> Unit)? = null, trail: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null) {
    val p = pal
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).then(if (onClick != null) Modifier.tap(hold = hold, onClick = onClick) else Modifier).padding(horizontal = 16.dp, vertical = 9.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        if (icon != null) Icon24(icon, tint, 22.dp)
        if (dot != null) Box(Modifier.size(10.dp).clip(CircleShape).background(dot))
        Column(Modifier.weight(1f)) { T(title, 15.5f, lines = 3); if (!sub.isNullOrBlank()) T(sub, 13f, p.muted, lines = 5) }
        if (!value.isNullOrBlank()) T(value, 13.5f, p.muted, lines = 1, modifier = Modifier.widthIn(max = 150.dp))
        trail?.invoke()
        if (arrow) Icon24(Ico.next, p.muted, 18.dp)
    }
}

@Composable
fun TogRow(title: String, sub: String? = null, on: Boolean, onChange: (Boolean) -> Unit) = RowItem(title, sub, trail = { Tog(on, title, onChange) }, onClick = { onChange(!on) })

@Composable
fun Field(v: String, on: (String) -> Unit, hint: String, modifier: Modifier = Modifier, mono: Boolean = false, min: Int = 1, max: Int = if (min > 1) 14 else 1, secret: Boolean = false, type: KeyboardType = KeyboardType.Text, icon: String? = null, color: Color = pal.panel2, onDone: (() -> Unit)? = null, trail: (@Composable () -> Unit)? = null) {
    val p = pal
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(glassy(color)).heightIn(min = 50.dp).padding(horizontal = 14.dp, vertical = 5.dp), Arrangement.spacedBy(10.dp), if (max > 1) Alignment.Top else Alignment.CenterVertically) {
        if (icon != null) Icon24(icon, p.muted, 20.dp, modifier = Modifier.align(Alignment.CenterVertically))
        Box(Modifier.weight(1f).heightIn(min = 40.dp).padding(vertical = if (max > 1) 9.dp else 0.dp), if (max > 1) Alignment.TopStart else Alignment.CenterStart) {
            if (v.isEmpty()) T(hint, 15f, p.muted, lines = if (max > 1) 6 else 1, font = if (mono) Fonts.of(Prefs.fontCode) else null)
            BasicTextField(v, on, Modifier.fillMaxWidth().semantics { contentDescription = hint }, textStyle = TextStyle(p.text, 15.sp, fontFamily = Fonts.of(if (mono) Prefs.fontCode else Prefs.fontApp), lineHeight = 21.sp), cursorBrush = SolidColor(p.accent),
                singleLine = max == 1, minLines = min, maxLines = max, visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else type, imeAction = if (max == 1 && onDone != null) ImeAction.Done else ImeAction.Default, autoCorrectEnabled = !mono), keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }))
        }
        trail?.invoke()
    }
}

/** A value on a line from low to high. */
@Composable
fun Slide(v: Float, range: ClosedFloatingPointRange<Float>, label: String, show: String, on: (Float) -> Unit) {
    val p = pal
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { T(label, 15f); T(show, 13.5f, p.muted) }
        androidx.compose.material3.Slider(v, on, valueRange = range, colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent, inactiveTrackColor = p.panel3), modifier = Modifier.semantics { contentDescription = label })
    }
}

// ------------------------------------------------------------------------------------------------ pages

@Composable
fun TopBar(title: String, sub: String? = null, back: (() -> Unit)? = { Nav.back() }, actions: @Composable RowScope.() -> Unit = {}) = Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 60.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
    if (back != null) IconBtn(Ico.back, "Back", onClick = back) else Spacer(Modifier.width(12.dp))
    Column(Modifier.weight(1f).padding(vertical = 6.dp)) { Head(title, 21f, lines = 1); if (sub != null) T(sub, 13f, pal.accent, lines = 1) }
    actions()
}

/** The frame of an ordinary page: a title, things to do, and a list that scrolls. */
@Composable
fun Page(title: String, sub: String? = null, bar: Boolean = false, back: (() -> Unit)? = { Nav.back() }, actions: @Composable RowScope.() -> Unit = {}, foot: (@Composable ColumnScope.() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxSize()) {
    TopBar(title, sub, back, actions)
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp), content = { content(); Spacer(Modifier.height(24.dp)) })
    if (foot != null) Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), content = foot)
    if (bar) BottomBar() else Spacer(Modifier.navigationBarsPadding().imePadding())
}

@Composable
fun Hint(s: String, color: Color = pal.muted) = T(s, 13.5f, color, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))

@Composable
fun Empty(icon: String, title: String, text: String, btn: String? = null, act: () -> Unit = {}) = Column(Modifier.fillMaxWidth().padding(vertical = 56.dp, horizontal = 24.dp), Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally) {
    Icon24(icon, pal.accent, 38.dp, 1.6f); Head(title, 19f); T(text, 14.5f, pal.muted, align = TextAlign.Center); if (btn != null) Btn(btn, onClick = act)
}

/** Arin's version, as Android knows it. */
fun version(): String = runCatching { Prefs.app.packageManager.getPackageInfo(Prefs.app.packageName, 0).versionName }.getOrNull().orEmpty().substringBefore('-')

/** Turning ring: something is going on. */
@Composable
fun Busy(size: Dp = 18.dp, color: Color = pal.accent) {
    val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "busy")
    val a by t.animateFloat(0f, 360f, androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(1100, easing = androidx.compose.animation.core.LinearEasing)), label = "turn")
    val v = pal.second
    Canvas(Modifier.size(size)) {
        val s = this.size.width * .13f
        drawArc(color, a, 260f, false, Offset(s, s), androidx.compose.ui.geometry.Size(this.size.width - 2 * s, this.size.height - 2 * s), style = Stroke(s, cap = StrokeCap.Round))
        val r = this.size.width / 2 - s; val g = Math.toRadians((a - 45).toDouble())
        drawCircle(v, s * 1.05f, Offset(center.x + (r * Math.cos(g)).toFloat(), center.y + (r * Math.sin(g)).toFloat()))
    }
}

@Composable
fun rememberCtx() = LocalContext.current
