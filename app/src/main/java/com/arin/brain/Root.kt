package com.arin.brain

import android.app.Activity
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.arin.MainActivity
import com.arin.app.Launch
import com.arin.chat.ChatViewModel
import com.arin.design.ArinExtras
import com.arin.design.ArinMark
import com.arin.design.LocalArinExtras
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/** Work that must go on when a page closes. */
val bg: CoroutineScope get() = com.arin.ArinApp.scope
fun onMain(f: suspend CoroutineScope.() -> Unit) = com.arin.ArinApp.scope.launch(Dispatchers.Main, block = f)

/** Which page of the new look is open, and everything that lies over a page: the menu, a sheet, a question, a short message. */
object Nav {
    class At(val id: String, val arg: String = "", val key: Long = System.nanoTime())
    var activity = WeakReference<MainActivity>(null)
    val stack = mutableStateListOf(At("chat"))
    val now get() = stack.last()
    var menu by mutableStateOf(false)
    private val tabs = setOf("chat", "code", "term", "files", "pages")
    val sheets = mutableStateListOf<@Composable () -> Unit>()
    class Ask(val title: String, val text: String, val yes: String, val no: String, val danger: Boolean, val field: String?, val hint: String, val lines: Int, val act: (String) -> Unit)
    var asking by mutableStateOf<Ask?>(null)
    var toast by mutableStateOf("")
        private set

    fun go(id: String, arg: String = "") {
        menu = false; sheets.clear()
        if (id in tabs) { val first = stack.first(); stack.clear(); stack += if (id == "chat") At("chat", arg) else first.takeIf { it.id == "chat" } ?: At("chat"); if (id != "chat") stack += At(id, arg) }
        else stack += At(id, arg)
    }
    fun back(): Boolean = when {
        asking != null -> { asking = null; true }
        sheets.isNotEmpty() -> { sheets.removeAt(sheets.lastIndex); true }
        menu -> { menu = false; true }
        stack.size > 1 -> { stack.removeAt(stack.lastIndex); true }
        else -> false
    }
    fun sheet(c: @Composable () -> Unit) { sheets += c }
    fun closeSheet() { if (sheets.isNotEmpty()) sheets.removeAt(sheets.lastIndex) }
    fun confirm(title: String, text: String = "", yes: String = "Yes", no: String = "Cancel", danger: Boolean = false, act: () -> Unit) { asking = Ask(title, text, yes, no, danger, null, "", 1) { act() } }
    fun prompt(title: String, value: String = "", hint: String = "", text: String = "", yes: String = "Save", lines: Int = 1, act: (String) -> Unit) { asking = Ask(title, text, yes, "Cancel", false, value, hint, lines, act) }
    fun say(s: String) { onMain { toast = s } }
    fun clearToast() { toast = "" }

    // ---- pictures and files picked by the owner
    private var picked: ((List<android.net.Uri>) -> Unit)? = null
    private var launcher: androidx.activity.result.ActivityResultLauncher<Intent>? = null
    private var granted: ((Boolean) -> Unit)? = null
    private var perms: androidx.activity.result.ActivityResultLauncher<Array<String>>? = null
    var folderAsked: ((android.net.Uri) -> Unit)? = null

    fun ready(a: ComponentActivity) {
        val reg = a.activityResultRegistry
        launcher = reg.register("brain-pick", ActivityResultContracts.StartActivityForResult()) { r ->
            val d = r.data; val out = ArrayList<android.net.Uri>()
            d?.clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let(out::add) } ?: d?.data?.let(out::add)
            if (r.resultCode == Activity.RESULT_OK) { val f = picked; picked = null; f?.invoke(out) }
        }
        perms = reg.register("brain-perms", ActivityResultContracts.RequestMultiplePermissions()) { m -> val f = granted; granted = null; f?.invoke(m.values.all { it }) }
    }
    fun pick(mime: String = "*/*", many: Boolean = true, then: (List<android.net.Uri>) -> Unit) {
        picked = then
        runCatching { launcher!!.launch(Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many)) }.onFailure { say("No app on this phone can open files") }
    }
    fun result(i: Intent, then: (List<android.net.Uri>) -> Unit) { picked = then; runCatching { launcher!!.launch(i) }.onFailure { say("This phone can't open that") } }
    fun need(vararg p: String, then: (Boolean) -> Unit) {
        val c = Prefs.app
        if (p.all { c.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED }) return then(true)
        granted = then
        runCatching { perms!!.launch(arrayOf(*p)) }.onFailure { then(false) }
    }
    fun open(i: Intent): Boolean = runCatching { (activity.get() ?: Prefs.app).startActivity(if (activity.get() == null) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else i); true }.getOrElse { say("No app on this phone can open that"); false }
}

/** The new look steps aside when Arin's own screen has something to show: voice mode, a wake word, a reply's notification. */
object Overlay {
    var aside by mutableStateOf(false)
    private var seen = 0
    /** What came in from outside for the new look: words and files for the message box. */
    val given = mutableStateListOf<Pair<String, List<android.net.Uri>>>()

    fun attach(a: MainActivity) {
        Nav.ready(a); Talk.load(); Timers.rearm(); Pins.menu(); FloatService.again()
        take(a.intent, a.lastNonConfigurationInstance == null)
        a.addOnNewIntentListener { take(it, true) }
        seen = Launch.count
    }

    private fun take(i: Intent?, fresh: Boolean) {
        if (i == null || !fresh || Prefs.look != "new") return
        when (i.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION") val uris = if (i.action == Intent.ACTION_SEND) listOfNotNull(i.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)) else i.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM).orEmpty()
                given += i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty() to uris
                Nav.go("chat"); aside = false
            }
            Launch.ACTION_NEW_CHAT -> { Talk.new(); Nav.go("chat"); aside = false }
            Launch.ACTION_VOICE, Launch.ACTION_WAKE -> aside = true
            DoorActivity.OPEN -> { aside = false; DoorActivity.open(i) }
            else -> if (i.hasExtra(com.arin.app.ReplyService.EXTRA_CHAT_ID)) aside = true
        }
    }

    /** Arin's own screen lies under the new look, so a screen reader must not read both. */
    fun sync(a: Activity) {
        val content = a.findViewById<ViewGroup>(android.R.id.content) ?: return
        val hide = Prefs.look == "new" && !aside
        for (n in 0 until content.childCount) content.getChildAt(n).let { v ->
            if (v.tag == null) v.importantForAccessibility = if (hide) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
    }
}

@Composable
fun rememberPal(): Pal {
    val dark = isSystemInDarkTheme()
    return Themes.trying ?: Themes.find(if (Prefs.followPhone && !dark) Prefs.lightTheme else Prefs.theme)
}

/** Everything the new pages and Arin's own pages need around them: colours, letters, sizes. */
@Composable
fun Dressed(p: Pal, content: @Composable () -> Unit) {
    val s = if (p.dark) darkColorScheme() else lightColorScheme()
    val scheme = s.copy(primary = p.accent, onPrimary = p.onAccent, primaryContainer = p.fill, onPrimaryContainer = p.text, secondary = p.second, onSecondary = p.onSecond, secondaryContainer = p.card, onSecondaryContainer = p.text, tertiary = p.blue, background = p.bg, onBackground = p.text, surface = p.bg, onSurface = p.text,
        surfaceVariant = p.panel2, onSurfaceVariant = p.muted, surfaceContainer = p.panel, surfaceContainerLow = p.panel, surfaceContainerLowest = p.bg, surfaceContainerHigh = p.panel2, surfaceContainerHighest = p.panel3, outline = p.line2, outlineVariant = p.line, error = p.warn, surfaceTint = p.accent)
    val d = LocalDensity.current
    CompositionLocalProvider(LocalPal provides p, LocalDensity provides Density(d.density, d.fontScale * Prefs.sizeApp), LocalArinExtras provides ArinExtras(p.bubble, p.text, p.code, p.muted)) {
        MaterialTheme(scheme, Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(24.dp))) { CompositionLocalProvider(LocalContentColor provides p.text, content = content) }
    }
}

@Composable
fun BrainRoot(vm: ChatViewModel) {
    val p = rememberPal()
    val a = Nav.activity.get()
    val needsYou = com.arin.movie.Perchance.needsYou || com.arin.movie.Perchance.watching
    val classic = Prefs.look == "classic" || Overlay.aside || needsYou || Launch.voicePending
    LaunchedEffect(Launch.voicePending) { if (Launch.voicePending) Overlay.aside = true }
    val night = isSystemInDarkTheme()
    LaunchedEffect(classic, p, a) {
        val act = Nav.activity.get() ?: return@LaunchedEffect
        Overlay.sync(act)
        WindowCompat.getInsetsController(act.window, act.window.decorView).apply { val light = if (classic) !night else !p.dark; isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
        if (Prefs.keepScreen) act.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    Dressed(p) { if (classic) ClassicDoor() else NewLook(vm, p) }
}

/** The way back from Arin's own screen: one small button at the edge, which can be moved up and down. */
@Composable
private fun ClassicDoor() {
    var y by remember { mutableFloatStateOf(0f) }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.align(Alignment.CenterEnd).offset { IntOffset(0, y.roundToInt()) }.padding(end = 4.dp).size(44.dp).clip(CircleShape).background(pal.panel2)
            .semantics { contentDescription = "Back to the new look" }
            .pointerInput(Unit) { detectDragGestures { c, d -> c.consume(); y += d.y } }
            .pointerInput(Unit) { detectTapGestures { Overlay.aside = false; Prefs.look = "new"; Nav.activity.get()?.let(Overlay::sync) } }, Alignment.Center) { ArinMark(24.dp, pal.accent, pal.second) }
    }
}

@Composable
private fun NewLook(vm: ChatViewModel, p: Pal) {
    Vm.vm = vm
    val at = Nav.now; val kept = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    // Arin's own chat can open its builder or Movie Maker by itself: the new look shows them too.
    val b = vm.openBuild; LaunchedEffect(b) { if (b) Nav.go("build") }
    val m = vm.openMovie; LaunchedEffect(m) { if (m) Nav.go("movie") }
    BackHandler { if (!Nav.back()) Nav.activity.get()?.moveTaskToBack(true) }
    Box(Modifier.fillMaxSize().background(p.bg).pointerInput(Unit) { detectTapGestures { } }) {
        Wallpaper(p)
        AnimatedContent(at, transitionSpec = { fadeIn(androidx.compose.animation.core.tween(140)) togetherWith fadeOut(androidx.compose.animation.core.tween(90)) }, contentKey = { it.key }, label = "page") { to -> kept.SaveableStateProvider(to.key) { Box(Modifier.fillMaxSize()) { Pages(vm, to) } } }
        Pet()
        AnimatedVisibility(Nav.menu, enter = fadeIn(), exit = fadeOut()) { Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .55f)).pointerInput(Unit) { detectTapGestures { Nav.menu = false } }) }
        AnimatedVisibility(Nav.menu, enter = slideInHorizontally { -it }, exit = slideOutHorizontally { -it }) { SideMenu(vm) }
        Nav.sheets.forEach { s -> Sheet { s() } }
        Nav.asking?.let { AskBox(it) }
        Box(Modifier.fillMaxSize().statusBarsPadding().padding(top = 60.dp), Alignment.TopCenter) { com.arin.selffix.InstallProgressPill() }
        Toast()
    }
}

/** A sheet that comes up from the bottom, over the page. */
@Composable
private fun Sheet(content: @Composable () -> Unit) {
    val p = pal
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .55f)).pointerInput(Unit) { detectTapGestures { Nav.closeSheet() } }.statusBarsPadding(), Alignment.BottomCenter) {
        var pull by remember { mutableFloatStateOf(0f) }
        Column(Modifier.graphicsLayer { translationY = pull }.widthIn(max = 640.dp).fillMaxWidth().padding(top = 28.dp).clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)).background(p.panel).pointerInput(Unit) { detectTapGestures { } }.navigationBarsPadding().imePadding()) {
            Box(Modifier.fillMaxWidth().height(26.dp).pointerInput(Unit) { detectDragGestures(onDragEnd = { if (pull > 160) Nav.closeSheet() else pull = 0f }) { c, d -> c.consume(); pull = (pull + d.y).coerceAtLeast(0f) } }, Alignment.Center) { Box(Modifier.size(40.dp, 4.dp).clip(CircleShape).background(p.line2)) }
            content()
        }
    }
}

@Composable
private fun AskBox(a: Nav.Ask) {
    val p = pal
    var v by remember(a) { mutableStateOf(a.field.orEmpty()) }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .6f)).pointerInput(Unit) { detectTapGestures { Nav.asking = null } }.systemBarsPadding().imePadding().padding(22.dp), Alignment.Center) {
        Column(Modifier.widthIn(max = 460.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(p.panel2).pointerInput(Unit) { detectTapGestures { } }.padding(20.dp), Arrangement.spacedBy(12.dp)) {
            Head(a.title, 19f, lines = 4)
            if (a.text.isNotBlank()) Column(Modifier.weight(1f, false).verticalScroll(rememberScrollState())) { T(a.text, 14.5f, p.soft) }
            if (a.field != null) Field(v, { v = it }, a.hint, min = a.lines, color = p.panel3, onDone = { Nav.asking = null; a.act(v.trim()) })
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp)) {
                Btn(a.no, Modifier.weight(1f), Kind.Line) { Nav.asking = null }
                Btn(a.yes, Modifier.weight(1f), if (a.danger) Kind.Warn else Kind.Fill) { Nav.asking = null; a.act(v.trim()) }
            }
        }
    }
}

@Composable
private fun Toast() {
    val s = Nav.toast
    LaunchedEffect(s) { if (s.isNotEmpty()) { delay(2200L + s.length * 45L); Nav.clearToast() } }
    if (s.isNotEmpty()) Box(Modifier.fillMaxSize().navigationBarsPadding().imePadding().padding(bottom = 96.dp, start = 22.dp, end = 22.dp), Alignment.BottomCenter) {
        Box(Modifier.clip(RoundedCornerShape(18.dp)).background(pal.text).tap { Nav.clearToast() }.padding(horizontal = 18.dp, vertical = 12.dp)) { T(s, 14f, pal.bg, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
fun BottomBar() {
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    if (typing) { Spacer(Modifier.imePadding()); return }
    if (!Prefs.bottomBar) { Spacer(Modifier.navigationBarsPadding()); return }
    val p = pal
    Column(Modifier.fillMaxWidth().background(glassy(p.bg))) {
        Line()
        Row(Modifier.fillMaxWidth().navigationBarsPadding().height(58.dp)) {
            listOf(Triple("chat", "Chat", Ico.chat), Triple("code", "Code", Ico.code), Triple("term", "Terminal", Ico.term), Triple("files", "Files", Ico.folder), Triple("pages", "All pages", Ico.pages)).forEach { (id, name, d) ->
                val on = Nav.now.id == id; val c = if (on) p.accent else p.muted
                Column(Modifier.weight(1f).fillMaxHeight().tap(role = androidx.compose.ui.semantics.Role.Tab) { if (!on) Nav.go(id) }.semantics { selected = on }, Arrangement.spacedBy(3.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) { Icon24(d, c, 22.dp); T(name, 12f, c, if (on) FontWeight.Medium else FontWeight.Normal, lines = 1) }
            }
        }
    }
}

/** Arin's own view model, for its own pages shown inside the new look. */
object Vm { var vm: ChatViewModel? = null }

@Composable
private fun Wallpaper(p: Pal) {
    val w = Prefs.wallpaper
    if (w == "none") return
    if (w == "peaks") { Peaks(p, Modifier.fillMaxSize().graphicsLayer { alpha = 1f - Prefs.wallpaperDim }, 3f); return }
    val pic = remember(w) { runCatching { android.graphics.BitmapFactory.decodeFile(w)?.asImageBitmap() }.getOrNull() } ?: return
    androidx.compose.foundation.Image(pic, null, Modifier.fillMaxSize(), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
    Box(Modifier.fillMaxSize().background(p.bg.copy(alpha = Prefs.wallpaperDim)))
}

/** One of Arin's own pages, just as it is, in the colours of the new look. */
@Composable
fun OldPage(vm: ChatViewModel, tab: String, content: @Composable () -> Unit) {
    DisposableEffect(tab) { vm.enterModelTab(tab); onDispose { vm.enterModelTab("chat") } }
    CompositionLocalProvider(com.arin.selffix.LocalAiHelperVm provides vm, com.arin.selffix.LocalHelperTab provides tab) { Surface(Modifier.fillMaxSize(), color = pal.bg, contentColor = pal.text) { content() } }
}

@Composable
private fun Pages(vm: ChatViewModel, at: Nav.At) {
    val back: () -> Unit = { Nav.back() }
    val settings: () -> Unit = { Nav.go("arin-settings") }
    when (at.id) {
        "chat" -> ChatPage(vm)
        "code" -> CodePage(at.arg)
        "term" -> TerminalPage(at.arg)
        "files" -> FilesPage(at.arg)
        "pages" -> AllPages()
        // Arin's own pages
        // Arin's own chat is always there, under the new look: it steps aside, and the small button at the edge comes back.
        "old" -> LaunchedEffect(Unit) { Overlay.aside = true; Nav.back() }
        "arin-settings" -> OldPage(vm, "settings") { com.arin.settings.SettingsScreen(vm, back, false) }
        "cc-settings" -> OldPage(vm, "settings") { com.arin.settings.SettingsScreen(vm, back, true) }
        "projects" -> OldPage(vm, "chat") { com.arin.project.ProjectsScreen(vm, back) { Nav.go("project", it.id) } }
        "project" -> OldPage(vm, "chat") { com.arin.project.ProjectScreen(vm, projectId = at.arg, onBack = back, onOpenChat = { Nav.go("old") }) }
        "build" -> OldPage(vm, "build") { com.arin.builder.BuildScreen(vm, androidx.lifecycle.viewmodel.compose.viewModel<com.arin.builder.BuildViewModel>(), back, settings) }
        "logs" -> OldPage(vm, "logs") { com.arin.app.LogsScreen(back, vm) }
        "free" -> OldPage(vm, "freetokens") { com.arin.free.FreeTokensScreen(vm, back) }
        "cc" -> OldPage(vm, "claude-code") { com.arin.claudecode.ClaudeCodeScreen(vm, back) { Nav.go("cc-settings") } }
        "movie" -> OldPage(vm, "movie") { com.arin.movie.MovieMakerScreen(vm, back) }
        "security" -> OldPage(vm, "security") { com.arin.security.SecurityScreen(vm, back) }
        "webai" -> OldPage(vm, "webai") { com.arin.webai.WebAiScreen(back, vm.askWeb) { vm.toggleAskWeb(it) } }
        "update" -> OldPage(vm, "arin-update") { com.arin.selffix.ArinUpdateScreen(vm, back) }
        "games" -> OldPage(vm, "games") { com.arin.games.GamesScreen(vm, back) }
        else -> NewPages(vm, at)
    }
}
