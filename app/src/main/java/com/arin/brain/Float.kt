package com.arin.brain

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.IBinder
import android.provider.Settings as Droid
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import androidx.savedstate.*
import com.arin.design.ArinMark

/** The floating chat and the pet over other apps. Only while the owner has switched them on. */
class FloatService : Service(), LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
    private val life = LifecycleRegistry(this); private val saved = SavedStateRegistryController.create(this); override val viewModelStore = ViewModelStore(); override val lifecycle: Lifecycle get() = life; override val savedStateRegistry get() = saved.savedStateRegistry
    private var bubble: View? = null; private var panel: View? = null; private var pet: View? = null; private val wm get() = getSystemService(WindowManager::class.java)
    override fun onBind(i: Intent?): IBinder? = null
    override fun onCreate() { super.onCreate(); me = this; saved.performRestore(null); life.currentState = Lifecycle.State.RESUMED }
    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int { Talk.load(); draw(); return START_STICKY }
    override fun onDestroy() { listOf(bubble, panel, pet).forEach { v -> if (v != null) runCatching { wm.removeView(v) } }; life.currentState = Lifecycle.State.DESTROYED; if (me === this) me = null; petShown = false; super.onDestroy() }

    private fun draw() {
        if (!Droid.canDrawOverlays(this) || !Prefs.floating && !(Prefs.petOver && Prefs.pet != "none")) { stopSelf(); return }
        if (Prefs.floating && bubble == null) bubble = small("bubble", 58) { open() } else if (!Prefs.floating) { bubble?.let { runCatching { wm.removeView(it) } }; bubble = null }
        val wantPet = Prefs.petOver && Prefs.pet != "none"; if (wantPet && pet == null) pet = small("pet", Prefs.petSize + 4) { if (Prefs.floating) open() else startActivity(DoorActivity.intent("chat", Talk.now.id)) } else if (!wantPet) { pet?.let { runCatching { wm.removeView(it) } }; pet = null }
        petShown = pet != null
    }
    private fun view(c: @Composable () -> Unit) = ComposeView(this).apply { setViewTreeLifecycleOwner(this@FloatService); setViewTreeSavedStateRegistryOwner(this@FloatService); setViewTreeViewModelStoreOwner(this@FloatService); setContent { Dressed(rememberPal(), c) } }

    @SuppressLint("ClickableViewAccessibility")
    private fun small(what: String, dp: Int, tap: () -> Unit): View {
        val d = resources.displayMetrics; val s = (dp * d.density).toInt(); val lp = WindowManager.LayoutParams(s, s, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = Prefs.raw("float_${what}_x").toIntOrNull() ?: (d.widthPixels - s - 10); y = Prefs.raw("float_${what}_y").toIntOrNull() ?: (d.heightPixels / (if (what == "pet") 2 else 4)) }
        val v = view { if (what == "pet") PetView(Prefs.pet, Modifier.fillMaxSize()) else Box(Modifier.fillMaxSize().padding(4.dp).clip(CircleShape).background(pal.panel2).border(1.dp, pal.line2, CircleShape), Alignment.Center) { if (Talk.working.isNotEmpty()) Busy(28.dp) else ArinMark(26.dp, pal.accent, pal.second) } }
        var x0 = 0f; var y0 = 0f; var x = 0; var y = 0; var moved = false; var held = false; val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        fun away() { held = true; v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); if (what == "pet") choose("none") else set(false); android.widget.Toast.makeText(this, if (what == "pet") "The pet is put away. Settings, Pet brings it back." else "The floating chat is off. Settings, Floating chat brings it back.", android.widget.Toast.LENGTH_LONG).show() }
        val hold = Runnable { if (!moved && what == "pet") away() }
        v.contentDescription = if (what == "pet") "Arin's pet" else "Open the floating chat"
        v.setOnTouchListener { _, e -> when (e.action) { MotionEvent.ACTION_DOWN -> { x0 = e.rawX; y0 = e.rawY; x = lp.x; y = lp.y; moved = false; held = false; v.postDelayed(hold, 600) }; MotionEvent.ACTION_MOVE -> { val a = e.rawX - x0; val b = e.rawY - y0; if (!moved && Math.abs(a) + Math.abs(b) > slop) { moved = true; v.removeCallbacks(hold) }; if (moved && !held) { lp.x = x + a.toInt(); lp.y = y + b.toInt(); runCatching { wm.updateViewLayout(v, lp) } } }; MotionEvent.ACTION_CANCEL -> v.removeCallbacks(hold); MotionEvent.ACTION_UP -> if (held) v.removeCallbacks(hold) else if (moved) { if (lp.y > d.heightPixels - s * 2 && (what == "pet" || Math.abs(lp.x + s / 2 - d.widthPixels / 2) < s)) away() else { Prefs.raw("float_${what}_x", "${lp.x}"); Prefs.raw("float_${what}_y", "${lp.y}") } } else { v.removeCallbacks(hold); tap() } }; true }
        wm.addView(v, lp); return v
    }

    private fun open() {
        if (panel != null) return close(); val d = resources.displayMetrics
        val lp = WindowManager.LayoutParams(minOf(d.widthPixels - (20 * d.density).toInt(), (420 * d.density).toInt()), (d.heightPixels * .56f).toInt(), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP; y = (70 * d.density).toInt(); softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE }
        panel = view { FloatChat(::close) }.also { wm.addView(it, lp) }
    }
    private fun close() { panel?.let { runCatching { wm.removeView(it) } }; panel = null }

    companion object {
        private var me: FloatService? = null
        private fun allowed(then: () -> Unit) { val c = Prefs.app; if (Droid.canDrawOverlays(c)) then() else Nav.confirm("Allow Arin over other apps?", "Android opens its list. Choose Arin and switch it on, then come back and tap again.", "Open the list") { Nav.open(Intent(Droid.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + c.packageName))) } }
        fun set(on: Boolean) = if (on) allowed { Prefs.floating = true; go() } else { Prefs.floating = false; go() }
        /** True while the pet sits over other apps; Arin's own pages don't show a second one then. */
        var petShown by mutableStateOf(false)
            private set
        /** Another pet, or none at all: then it goes away everywhere, at once. */
        fun choose(kind: String) { Prefs.pet = kind; if (kind == "none") Prefs.petOver = false; go() }
        fun pet(on: Boolean) = if (on) allowed { if (Prefs.pet == "none") Prefs.pet = "fox"; Prefs.petOver = true; go() } else { Prefs.petOver = false; go() }
        private fun go() { val c = Prefs.app; if (me != null) me!!.draw() else if (Prefs.floating || Prefs.petOver) runCatching { c.startService(Intent(c, FloatService::class.java)) } }
        /** When Arin opens: what was switched on comes back. */
        fun again() { if (Droid.canDrawOverlays(Prefs.app)) go() }
    }
}

@Composable
private fun FloatChat(close: () -> Unit) {
    val p = pal; val c = Talk.now; var s by remember { mutableStateOf("") }; val st = rememberLazyListState(); LaunchedEffect(c) { Talk.open(c) }; LaunchedEffect(c.msgs.size, c.last?.text?.length) { if (c.msgs.isNotEmpty()) st.scrollToItem(c.msgs.lastIndex) }
    Column(Modifier.fillMaxSize().clip(RoundedCornerShape(24.dp)).background(p.bg).border(1.dp, p.line2, RoundedCornerShape(24.dp))) {
        Row(Modifier.fillMaxWidth().background(p.panel).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) { T(c.title, 15f, weight = FontWeight.Medium, lines = 1, modifier = Modifier.weight(1f)); IconBtn(Ico.edit, "New chat", size = 20.dp, box = 44.dp) { Talk.new("") }; IconBtn(Ico.full, "Open in Arin", size = 20.dp, box = 44.dp) { if (c in Talk.chats) Prefs.app.startActivity(DoorActivity.intent("chat", c.id)); close() }; IconBtn(Ico.x, "Close", size = 20.dp, box = 44.dp, onClick = close) }
        LazyColumn(Modifier.weight(1f).padding(horizontal = 12.dp), st, PaddingValues(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { items(c.msgs, key = { it.id }) { m -> if (m.mine) Box(Modifier.fillMaxWidth(), Alignment.CenterEnd) { Box(Modifier.padding(start = 40.dp).clip(RoundedCornerShape(16.dp)).background(p.bubble).padding(12.dp, 8.dp)) { T(m.text, 14f) } } else Column { if (m.full.isNotBlank()) Rich(m.full, 14f); m.lanes.lastOrNull()?.takeIf { m.state == "working" }?.let { T(it.who + ": " + it.note, 13f, p.muted) }; m.quests.filter { it.answer.isEmpty() }.forEach { q -> Panel(color = p.card, pad = 12.dp) { T(q.title, 14f); if (q.ref.isNotBlank()) Mono(q.ref, 12f, p.soft, lines = 4); Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(8.dp)) { (if (q.kind == "command") listOf("yes" to "Allow", "no" to "Don't") else q.options.map { it to it }).take(3).forEach { (k, n) -> Chip(n, k == "yes") { Talk.answer(c, q, k) } } } } }; if (m.state == "working" && m.text.isBlank() && m.lanes.isEmpty()) Busy() } } }
        Row(Modifier.fillMaxWidth().padding(8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) { if (AppTools.canSee()) IconBtn(Ico.eye, "Add what is on the screen", box = 42.dp, size = 20.dp) { s = (s + "\n\nOn my screen now:\n" + runCatching { com.arin.device.ArinAccessibility.instance?.readScreen()?.take(4000) }.getOrNull().orEmpty()).trim() }; Field(s, { s = it }, "Message", Modifier.weight(1f), max = 4); if (c.busy && s.isBlank()) IconBtn(Ico.stop, "Stop", p.bg, bg = p.text, box = 44.dp, size = 20.dp) { Talk.stop(c) } else IconBtn(Ico.up, "Send", p.onAccent, bg = p.accent, box = 44.dp, size = 20.dp) { Talk.send(c, s.trim()); s = "" } }
    }
}

@Composable
fun FloatingPage() = Page("Floating chat") {
    Hint("A small round button over other apps. Tap it for a chat, drag it where you like. Drag it to the bottom centre to put it away.")
    Panel { TogRow("Show the button", "Needs Android's permission to show over other apps", Prefs.floating) { FloatService.set(it) }; Line(16.dp); TogRow("Pet over other apps", null, Prefs.petOver) { FloatService.pet(it) }; Line(16.dp); RowItem("Ask about the screen", if (AppTools.canSee()) "Ready: the eye in the floating chat adds what is on the screen" else "Needs Arin's screen control", icon = Ico.eye, arrow = !AppTools.canSee()) { if (!AppTools.canSee()) Nav.go("arin-settings") } }
    Label("Other quick ways"); Panel { RowItem("Tile in Quick Settings", "Pull down twice, tap the pencil and drag “Ask Arin” up", icon = Ico.square); Line(16.dp); RowItem("Widget with chats and scripts", "Hold the home screen, Widgets, Arin", icon = Ico.pages); Line(16.dp); RowItem("Hold Arin's icon", "New chat, terminal, notes, mini apps", icon = Ico.phone) }
}

/** A Linux desktop with windows, shown in Arin's browser. */
@Composable
fun DesktopPage() = Page("Linux desktop") {
    val p = pal; var on by remember { mutableStateOf<Boolean?>(null) }; var there by remember { mutableStateOf(false) }; var busy by remember { mutableStateOf("") }; var log by remember { mutableStateOf("") }; var size by remember { mutableStateOf(Prefs.raw("desk_size").ifBlank { "1280x720" }) }
    LaunchedEffect(busy) { if (Engine.linuxReady()) runCatching { val s = Engine.sh("command -v jwm >/dev/null && command -v Xtigervnc >/dev/null && [ -d /usr/share/novnc ] && echo there; pgrep -f '[w]ebsockify.*6085' >/dev/null && echo on").second; there = "there" in s; on = Regex("(?m)^on$").containsMatchIn(s) } }
    fun go(w: String, f: suspend () -> Unit) { busy = w; onMain { runCatching { f() }.onFailure { Nav.say(it.message ?: "It didn't work") }; busy = "" } }
    Hint("Windows, a file manager, an editor and a terminal, drawn in Arin's Linux. Move the mouse with your finger; two fingers scroll.")
    if (!Engine.linuxReady()) Empty(Ico.screen, "Arin's Linux is not installed yet", "", "Install it") { Nav.go("harnesses") } else {
        Panel(pad = 16.dp) {
            if (busy.isNotEmpty()) { Row(Modifier, Arrangement.spacedBy(12.dp)) { Busy(); T(busy, 15f) }; if (log.isNotEmpty()) T(log, 13f, p.muted, lines = 3) }
            else if (!there) { T("It needs about 150 MB once.", 15f); Spacer(Modifier.height(10.dp)); Btn("Install the desktop", Modifier.fillMaxWidth()) { go("Installing") { val (c, o) = Engine.sh(Desk.INSTALL, timeout = 1800); if (c != 0) throw BrainError(o.trim().takeLast(300)) } } }
            else if (on == true) { Btn("Open the desktop", Modifier.fillMaxWidth(), icon = Ico.screen) { Nav.go("browser", Desk.URL) }; Spacer(Modifier.height(8.dp)); Btn("Switch it off", Modifier.fillMaxWidth(), Kind.Line) { go("Switching off") { Engine.sh(Desk.STOP) } } }
            else Btn("Start the desktop", Modifier.fillMaxWidth(), icon = Ico.play) { go("Starting") { Prefs.raw("desk_size", size); val (c, o) = Engine.sh(Desk.start(size), timeout = 60); if (c != 0) throw BrainError(o.trim().takeLast(300)); Nav.go("browser", Desk.URL) } }
        }
        Label("Size of the screen"); Seg(listOf("1280x720" to "Wide", "720x1280" to "Tall", "1920x1080" to "Large"), size) { size = it }
        Label("What the AI can do with it"); Hint("Programs with windows can be tested there: tell a harness to start them with DISPLAY=:5.")
    }
}
object Desk {
    const val URL = "http://localhost:6085/vnc.html?autoconnect=true&resize=scale&reconnect=true"
    /** Light programs that don't need the large desktop packages which Arin's Linux leaves out on purpose. */
    const val INSTALL = "export DEBIAN_FRONTEND=noninteractive; apt-get update -q >/dev/null 2>&1; apt-get install -y --no-install-recommends jwm xterm xfe tigervnc-standalone-server novnc websockify x11-xserver-utils fonts-dejavu-core 2>&1 | tail -3 && command -v jwm && command -v Xtigervnc"
    /** The numbers of its programs are kept in a file: looking for them by name would also find the shell that starts them. */
    const val STOP = "[ -f ~/.arin/desk.pids ] && kill $(cat ~/.arin/desk.pids) 2>/dev/null; rm -f ~/.arin/desk.pids; true"
    fun start(size: String) = "$STOP; rm -f /tmp/.X5-lock /tmp/.X11-unix/X5; mkdir -p ~/.arin; [ -f ~/.jwmrc ] || cat > ~/.jwmrc <<'J'\n<?xml version=\"1.0\"?><JWM><RootMenu onroot=\"123\"><Program label=\"Terminal\">xterm -bg '#12161D' -fg '#E6EDF3' -fa Monospace -fs 11</Program><Program label=\"Files\">xfe</Program><Program label=\"Editor\">xfw</Program><Restart label=\"Draw again\"/></RootMenu><Tray x=\"0\" y=\"-1\" height=\"34\"><TrayButton label=\"Menu\">root:1</TrayButton><TrayButton label=\"Terminal\">exec:xterm -bg '#12161D' -fg '#E6EDF3' -fa Monospace -fs 11</TrayButton><TrayButton label=\"Files\">exec:xfe</TrayButton><TaskList maxwidth=\"220\"/><Clock format=\"%H:%M\"><Button mask=\"123\">exec:xterm</Button></Clock></Tray><WindowStyle><Font>DejaVu Sans-11</Font><Foreground>#9AA4B2</Foreground><Background>#1C222B</Background><Outline>#262E39</Outline><Active><Foreground>#E6EDF3</Foreground><Background>#14524E</Background><Outline>#2EC4B6</Outline></Active></WindowStyle><TrayStyle><Font>DejaVu Sans-11</Font><Background>#151A22</Background><Foreground>#E6EDF3</Foreground><Active><Foreground>#FFFFFF</Foreground><Background>#14524E</Background></Active></TrayStyle><MenuStyle><Font>DejaVu Sans-12</Font><Background>#1C222B</Background><Foreground>#E6EDF3</Foreground><Active><Foreground>#FFFFFF</Foreground><Background>#14524E</Background></Active></MenuStyle><Desktops width=\"1\" height=\"1\"><Background type=\"solid\">#0E1117</Background></Desktops><FocusModel>click</FocusModel></JWM>\nJ\n" +
        "setsid nohup Xtigervnc :5 -geometry $size -depth 24 -SecurityTypes None -localhost=1 -AlwaysShared >/tmp/desk.log 2>&1 < /dev/null & X=\$!; echo \$X > ~/.arin/desk.pids; sleep 3; DISPLAY=:5 setsid nohup jwm >/tmp/jwm.log 2>&1 < /dev/null & sleep 1; DISPLAY=:5 setsid nohup xterm -bg '#12161D' -fg '#E6EDF3' -fa Monospace -fs 11 >/dev/null 2>&1 < /dev/null & setsid nohup websockify --web /usr/share/novnc 127.0.0.1:6085 127.0.0.1:5905 >/tmp/novnc.log 2>&1 < /dev/null & echo \$! >> ~/.arin/desk.pids; sleep 2; kill -0 \$X 2>/dev/null || { tail -5 /tmp/desk.log; exit 1; }"
}
