package com.arin.brain

import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.arin.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** The places of the file manager, and a bin that keeps deleted things for 30 days. */
object Files {
    val phone: File get() = Environment.getExternalStorageDirectory()
    val arin: File get() = File(Prefs.app.getExternalFilesDir(null), "Arin").apply { mkdirs() }
    val linux: File get() = Engine.file("/root")
    private val bin: File get() = File(Prefs.app.filesDir, "brain/bin").apply { mkdirs() }
    class Gone(val id: String, val from: String, val at: Long, val size: Long) { val name get() = from.substringAfterLast('/') }
    private fun list(): List<JSONObject> = runCatching { JSONArray(File(bin, "list.json").readText()).objects() }.getOrDefault(emptyList())
    fun gone() = list().map { Gone(it.optString("id"), it.optString("from"), it.optLong("at"), it.optLong("size")) }.sortedByDescending { it.at }
    private fun write(l: List<JSONObject>) = File(bin, "list.json").writeText(jarr(l).toString())
    fun size(f: File): Long = if (f.isFile) f.length() else runCatching { f.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)
    private fun move(a: File, b: File) { b.parentFile?.mkdirs(); if (!a.renameTo(b)) { if (!a.copyRecursively(b, true)) throw BrainError("${a.name} could not be copied"); a.deleteRecursively() } }
    @Synchronized fun bin(f: File) { val id = System.nanoTime().toString(36); val n = size(f); move(f, File(bin, id)); write(list() + json("id" to id, "from" to f.path, "at" to System.currentTimeMillis(), "size" to n)); clean() }
    @Synchronized fun back(g: Gone) { var to = File(g.from); if (to.exists()) to = File(to.parentFile, "restored-${to.name}"); move(File(bin, g.id), to); write(list().filter { it.optString("id") != g.id }) }
    @Synchronized fun forever(g: Gone) { File(bin, g.id).deleteRecursively(); write(list().filter { it.optString("id") != g.id }) }
    @Synchronized private fun clean() { val old = System.currentTimeMillis() - 30L * 86_400_000; list().filter { it.optLong("at") < old }.forEach { File(bin, it.optString("id")).deleteRecursively() }; write(list().filter { it.optLong("at") >= old }) }
    /** Waiting to be pasted: (files, true when they are moved). */
    var held by mutableStateOf<Pair<List<File>, Boolean>?>(null)
    fun paste(to: File) = onMain { val (l, cut) = held ?: return@onMain; held = null; Nav.say(if (cut) "Moving" else "Copying"); withContext(Dispatchers.IO) { runCatching { l.forEach { f -> var t = File(to, f.name); var i = 2; while (t.exists()) t = File(to, f.nameWithoutExtension + " ($i)" + if (f.extension.isEmpty()) "" else "." + f.extension).also { i++ }; if (cut) move(f, t) else if (!f.copyRecursively(t, true)) throw BrainError("${f.name} could not be copied") } } }.onSuccess { Nav.say("Done") }.onFailure { Nav.say(it.message ?: "It didn't work") } }
    fun icon(f: File) = when { f.isDirectory -> Ico.folder; Regex("(?i)jpe?g|png|gif|webp|heic|bmp|svg").matches(f.extension) -> Ico.image; Regex("(?i)mp4|mkv|webm|mov|3gp").matches(f.extension) -> Ico.movie; Regex("(?i)mp3|m4a|ogg|wav|flac|opus").matches(f.extension) -> Ico.wave; Regex("(?i)zip|tar|gz|7z|rar|apk|jar").matches(f.extension) -> Ico.box; Regex("(?i)kt|java|js|ts|py|html|css|json|xml|sh|c|cpp|rs|go").matches(f.extension) -> Ico.code; else -> Ico.file }
}

@Composable
fun FilesPage(arg: String) {
    val p = pal; var place by remember { mutableStateOf(if (arg.startsWith("/")) "path" else Prefs.raw("files_place").ifBlank { "arin" }) }; var at by remember { mutableStateOf(if (arg.startsWith("/")) File(arg) else null) }; var tick by remember { mutableIntStateOf(0) }; var q by remember { mutableStateOf<String?>(null) }; var sort by remember { mutableStateOf(Prefs.raw("files_sort").ifBlank { "name" }) }; var hidden by remember { mutableStateOf(false) }; var chosen by remember { mutableStateOf(setOf<File>()) }; var rows by remember { mutableStateOf<List<File>>(emptyList()) }
    val top = when (place) { "phone" -> Files.phone; "linux" -> Files.linux; "bin" -> null; "path" -> null; else -> Files.arin }; val dir = at ?: top
    LaunchedEffect(dir, tick, q, sort, hidden, Files.held, Nav.asking) { chosen = emptySet(); rows = withContext(Dispatchers.IO) { val d = dir ?: return@withContext emptyList(); val s = q; val l = if (!s.isNullOrBlank()) d.walkTopDown().onEnter { it == d || (!it.name.startsWith(".") && it.name != "node_modules") }.filter { it != d && it.name.contains(s, true) }.take(400).toList() else d.listFiles().orEmpty().toList(); l.filter { hidden || !it.name.startsWith(".") }.sortedWith(compareBy<File> { !it.isDirectory }.then(when (sort) { "new" -> compareByDescending { it.lastModified() }; "size" -> compareByDescending { if (it.isFile) it.length() else 0 }; else -> compareBy { it.name.lowercase() } })) } }
    fun up() { if (chosen.isNotEmpty()) { chosen = emptySet(); return }; val d = at; if (d != null) at = if (d == top || d.parentFile == null || d.parentFile == top) null else d.parentFile }
    androidx.activity.compose.BackHandler(at != null || q != null || chosen.isNotEmpty()) { if (q != null) q = null else up() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 60.dp).padding(start = if (at == null) 18.dp else 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (at != null) IconBtn(Ico.back, "Folder above") { up() }
            Head(if (chosen.isNotEmpty()) "${chosen.size} chosen" else at?.name?.ifBlank { "/" } ?: "Files", 21f, Modifier.weight(1f), lines = 1)
            if (chosen.isNotEmpty()) { IconBtn(Ico.share, "Share") { val l = chosen.toList(); onMain { val f = withContext(Dispatchers.IO) { if (l.any { it.isDirectory }) listOf(File(File(Prefs.app.cacheDir, "exports").apply { mkdirs() }, "files.zip").also { Zips.make(l, it) }) else l }; Out.share(f) } }; IconBtn(Ico.dots, "What to do with them") { val l = chosen.toList(); Nav.sheet { ManyMenu(l) { tick++ } } } }
            else { IconBtn(Ico.search, "Search files", if (q != null) p.accent else p.text) { q = if (q == null) "" else null }; if (place != "bin") IconBtn(Ico.plus, "New") { Nav.sheet { NewFile(dir) { tick++ } } }; IconBtn(Ico.dots, "Sort and more") { Nav.sheet { Column(Modifier.padding(8.dp)) { listOf("name" to "By name", "new" to "Newest first", "size" to "Largest first").forEach { (k, n) -> RowItem(n, trail = { if (sort == k) Icon24(Ico.check, p.accent) }) { sort = k; Prefs.raw("files_sort", k); Nav.closeSheet() } }; TogRow("Hidden files", "Names that begin with a dot", hidden) { hidden = it }; RowItem("What fills the phone", icon = Ico.chart, arrow = true) { Nav.go("storage") }; if (dir != null) RowItem("Terminal here", icon = Ico.term, arrow = true) { val r = Engine.root().path; if (dir.path.startsWith(r)) { Terms.wanted = "" to dir.path.removePrefix(r).ifBlank { "/" }; Nav.go("term") } else Nav.say("The terminal only sees Arin's Linux") } } } } }
        }
        if (at == null) Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp)) { listOf(Triple("phone", "Phone", Ico.phone), Triple("arin", "Arin", "M4 19L12 5l8 14M7.500 14h9"), Triple("linux", "Linux", Ico.term), Triple("bin", "Bin", Ico.bin)).forEach { (k, n, d) -> val on = place == k; Column(Modifier.weight(1f).clip(RoundedCornerShape(18.dp)).background(glassy(if (on) p.fill else p.panel)).border(1.dp, if (on) p.accent else p.line, RoundedCornerShape(18.dp)).tap(role = androidx.compose.ui.semantics.Role.Tab) { place = k; Prefs.raw("files_place", k); if (k == "phone") access { tick++ } }.padding(vertical = 13.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) { Icon24(d, if (on) p.accent else p.soft, 23.dp); T(n, 13f) } } }
        q?.let { Column(Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) { Field(it, { x -> q = x }, "Search in this folder and below", icon = Ico.search) } }
        Files.held?.let { (l, cut) -> Row(Modifier.fillMaxWidth().background(p.card).padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) { T("${l.size} to ${if (cut) "move" else "copy"}", 14f, modifier = Modifier.weight(1f)); T("Put here", 14f, p.accent, FontWeight.SemiBold, modifier = Modifier.tap { if (dir != null) { Files.paste(dir); tick++ } }.padding(14.dp)); IconBtn(Ico.x, "Don't", p.muted, 17.dp) { Files.held = null } } }
        if (place == "bin" && at == null) Bin(Modifier.weight(1f)) else LazyColumn(Modifier.weight(1f)) {
            if (place == "phone" && rows.isEmpty() && !may()) item { Empty(Ico.lock, "Arin may not see the phone's files yet", "Android asks you once.", "Allow it") { access { tick++ } } }
            else if (place == "linux" && !Engine.linuxReady()) item { Empty(Ico.term, "Arin's Linux is not installed yet", "", "Install it") { Nav.go("harnesses") } }
            else if (rows.isEmpty()) item { Empty(Ico.folder, if (q.isNullOrBlank()) "This folder is empty" else "Nothing found", "") }
            items(rows, key = { it.path }) { f -> val on = f in chosen
                Row(Modifier.fillMaxWidth().background(if (on) p.fill else androidx.compose.ui.graphics.Color.Transparent).tap(hold = { chosen = if (on) chosen - f else chosen + f }) { if (chosen.isNotEmpty()) chosen = if (on) chosen - f else chosen + f else if (f.isDirectory) { at = f; q = null } else open(f) }.heightIn(min = 60.dp).padding(start = 18.dp, end = 4.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                    Thumb(f); Column(Modifier.weight(1f)) { T(f.name, 15f, lines = 1); T(if (f.isDirectory) (f.list()?.size ?: 0).let { if (it == 1) "1 item" else "$it items" } else bytes(f.length()) + ", " + clock(f.lastModified()), 13f, p.muted, lines = 1) }
                    if (chosen.isEmpty()) IconBtn(Ico.dots, "More for ${f.name}", p.muted) { Nav.sheet { FileMenu(f) { tick++ } } } else if (on) Box(Modifier.padding(end = 14.dp)) { Icon24(Ico.check, p.accent) }
                } }
        }
        if (at == null && place == "phone" && q == null) Storage()
        BottomBar()
    }
}
private fun may() = if (android.os.Build.VERSION.SDK_INT >= 23) Prefs.app.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == 0 else true
private fun access(then: () -> Unit) = Nav.need(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) { then() }
fun open(f: File) { val r = Engine.root().path; if (f.extension.lowercase() == "zip") Nav.sheet { ZipSheet(f) } else if (f.path.startsWith(r) && f.length() < 3_000_000 && Out.looksText(f) && f.extension.lowercase() !in setOf("md", "svg", "csv")) Nav.go("code", "/" + f.path.removePrefix(r).trimStart('/')) else Nav.go("open", f.path) }

@Composable
private fun Thumb(f: File) {
    val pic by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, f.path) { if (Files.icon(f) == Ico.image && f.length() < 30_000_000) value = withContext(Dispatchers.IO) { runCatching { val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(f.path, o); var k = 1; while (minOf(o.outWidth, o.outHeight) / (k * 2) > 90) k *= 2; BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = k })?.asImageBitmap() }.getOrNull() } }
    val b = pic; if (b != null) androidx.compose.foundation.Image(b, null, Modifier.size(38.dp).clip(RoundedCornerShape(9.dp)), contentScale = ContentScale.Crop) else Box(Modifier.size(38.dp), Alignment.Center) { val p = pal; val i = Files.icon(f); Icon24(i, when (i) { Ico.folder -> p.accent; Ico.movie, Ico.wave -> p.warn; Ico.box -> p.amber; Ico.code -> p.blue; else -> p.soft }, 25.dp) }
}

@Composable
private fun Bin(m: Modifier) { var tick by remember { mutableIntStateOf(0) }; val l = remember(tick) { Files.gone() }
    LazyColumn(m) {
        if (l.isEmpty()) item { Empty(Ico.bin, "The bin is empty", "What you delete here stays for 30 days.") } else item { Row(Modifier.padding(horizontal = 18.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) { T("${bytes(l.sumOf { it.size })} in all", 13.5f, pal.muted, modifier = Modifier.weight(1f)); T("Empty the bin", 14f, pal.warn, FontWeight.Medium, modifier = Modifier.tap { Nav.confirm("Delete all of it for good?", "${l.size} things. This can't be undone.", "Delete", danger = true) { onMain { withContext(Dispatchers.IO) { l.forEach(Files::forever) }; tick++ } } }.padding(8.dp)) } }
        items(l, key = { it.id }) { g -> RowItem(g.name, "${bytes(g.size)}, from ${g.from.substringBeforeLast('/').takeLast(40)}", icon = Ico.file, tint = pal.muted, trail = { T("Restore", 14f, pal.accent, FontWeight.Medium, modifier = Modifier.tap { onMain { runCatching { withContext(Dispatchers.IO) { Files.back(g) } }.onSuccess { Nav.say("Back where it was") }.onFailure { Nav.say(it.message ?: "It didn't work") }; tick++ } }.padding(10.dp)); IconBtn(Ico.x, "Delete for good", pal.warn, 18.dp, 42.dp) { onMain { withContext(Dispatchers.IO) { Files.forever(g) }; tick++ } } }) }
    } }

@Composable
private fun Storage() {
    val p = pal; val s = remember { runCatching { StatFs(Files.phone.path) }.getOrNull() } ?: return; val all = s.totalBytes; val free = s.availableBytes; val mine by produceState(0L) { value = withContext(Dispatchers.IO) { Files.size(Prefs.app.filesDir) + Files.size(Files.arin) } }
    Panel(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), pad = 16.dp) { T("Phone storage", 14.5f); Spacer(Modifier.height(10.dp)); Row(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(p.panel3)) { val o = ((all - free - mine).toFloat() / all).coerceIn(.01f, 1f); Box(Modifier.fillMaxHeight().weight(o).background(p.blue)); Box(Modifier.fillMaxHeight().weight((mine.toFloat() / all).coerceAtLeast(.004f)).background(p.accent)); Box(Modifier.weight((free.toFloat() / all).coerceAtLeast(.01f))) }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { listOf("Used" to p.blue, "Arin" to p.accent).forEach { (n, c) -> Row(Modifier, Arrangement.spacedBy(6.dp), Alignment.CenterVertically) { Box(Modifier.size(8.dp).clip(CircleShape).background(c)); T(n, 13f, p.soft) } }; T("${bytes(free)} free", 13f, p.muted, modifier = Modifier.weight(1f)); T("Free up space", 13.5f, p.accent, FontWeight.Medium, modifier = Modifier.tap { Nav.go("storage") }) } }
}

@Composable
fun StoragePage() = Page("What fills the phone") {
    var root by remember { mutableStateOf<File?>(null) }; var l by remember { mutableStateOf<List<Pair<File, Long>>?>(null) }; var big by remember { mutableStateOf<List<File>>(emptyList()) }; val p = pal
    LaunchedEffect(root) { l = null; val r = root; withContext(Dispatchers.IO) { val k = if (r == null) listOf(Files.phone, Prefs.app.filesDir, Prefs.app.cacheDir, Files.arin) else r.listFiles().orEmpty().toList(); val x = k.map { it to Files.size(it) }.sortedByDescending { it.second }; if (r == null) big = Files.phone.walkTopDown().onEnter { it.name != "Android" }.filter { it.isFile && it.length() > 50_000_000 }.sortedByDescending { it.length() }.take(25).toList(); l = x } }
    fun nm(f: File) = when (f) { Files.phone -> "The phone's own files"; Prefs.app.filesDir -> "Arin: Linux, harnesses, chats"; Prefs.app.cacheDir -> "Arin: for a short time only"; Files.arin -> "Arin's folder"; else -> f.name }
    if (root != null) Chip("Back", icon = Ico.back) { root = root!!.parentFile.takeIf { root != Files.phone && root != Prefs.app.filesDir && root != Files.arin } }
    val x = l; if (x == null) Row(Modifier.padding(20.dp), Arrangement.spacedBy(12.dp)) { Busy(); T("Counting", 15f, p.muted) } else { val most = x.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1; Panel(Modifier.padding(top = 10.dp)) { x.take(60).forEachIndexed { i, (f, n) -> if (i > 0) Line(16.dp); Column(Modifier.fillMaxWidth().tap { if (f.isDirectory) root = f else Nav.sheet { FileMenu(f) { root = root } } }.padding(horizontal = 16.dp, vertical = 11.dp)) { Row { T(nm(f), 15f, lines = 1, modifier = Modifier.weight(1f)); T(bytes(n), 14f, p.muted) }; Box(Modifier.padding(top = 7.dp).fillMaxWidth((n.toFloat() / most).coerceIn(.01f, 1f)).height(4.dp).clip(CircleShape).background(p.accent)) } } } }
    if (root == null) { Spacer(Modifier.height(10.dp)); Btn("Delete what Arin keeps for a short time", Modifier.fillMaxWidth(), Kind.Line, Ico.bin) { onMain { val n = withContext(Dispatchers.IO) { val s = Files.size(Prefs.app.cacheDir); Prefs.app.cacheDir.listFiles()?.forEach { it.deleteRecursively() }; s }; Nav.say("${bytes(n)} freed") } }; if (big.isNotEmpty()) { Label("Large files"); Panel { big.forEachIndexed { i, f -> if (i > 0) Line(16.dp); RowItem(f.name, "${bytes(f.length())}, ${f.parent?.removePrefix(Files.phone.path)}", icon = Files.icon(f)) { Nav.sheet { FileMenu(f) {} } } } } } }
}

@Composable
fun FileMenu(f: File, then: () -> Unit) = Column(Modifier.padding(8.dp).verticalScroll(rememberScrollState())) {
    val p = pal; Head(f.name, 17f, Modifier.padding(horizontal = 14.dp, vertical = 4.dp)); fun shut(g: suspend () -> Unit) { Nav.closeSheet(); onMain { runCatching { g() }.onFailure { Nav.say(it.message ?: "It didn't work") }; then() } }
    if (f.isFile) { RowItem("Open with another app", icon = Ico.eye) { shut { Out.view(f) } }; RowItem("Ask the AI about it", icon = Ico.chat) { shut { Talk.new(""); Talk.bring(Talk.now, Uri.fromFile(f))?.let { Talk.now.draftFiles += it }; Nav.go("chat") } }; RowItem("Save in Downloads", icon = Ico.load) { shut { Nav.say(withContext(Dispatchers.IO) { Out.download(f) }) } } }
    RowItem("Share", if (f.isDirectory) "As a zip" else null, icon = Ico.share) { shut { val x = withContext(Dispatchers.IO) { if (f.isDirectory) File(File(Prefs.app.cacheDir, "exports").apply { mkdirs() }, f.name + ".zip").also { Zips.make(listOf(f), it) } else f }; Out.share(listOf(x)) } }
    RowItem("Copy", icon = Ico.copy) { shut { Files.held = listOf(f) to false } }; RowItem("Move", icon = Ico.bag) { shut { Files.held = listOf(f) to true } }
    RowItem("Copy into this chat's project", icon = Ico.folder) { shut { withContext(Dispatchers.IO) { val d = Engine.file(Talk.now.folder); d.mkdirs(); f.copyRecursively(File(d, f.name), true) }; Nav.say("It is in the project") } }
    RowItem("New name", icon = Ico.edit) { Nav.closeSheet(); Nav.prompt("New name", f.name) { n -> if (n.isNotBlank() && !n.contains('/')) { if (!f.renameTo(File(f.parentFile, n))) Nav.say("It could not be renamed"); then() } } }
    if (f.isDirectory && f.path.startsWith(Engine.root().path)) RowItem("Work in it", "A new chat in this folder", icon = Ico.hub) { Nav.closeSheet(); Talk.new("/" + f.path.removePrefix(Engine.root().path).trimStart('/')); Nav.go("chat") }
    RowItem("Copy its path", icon = Ico.link) { shut { Out.copy(f.path.removePrefix(Engine.root().path).let { if (it != f.path) "/" + it.trimStart('/') else it }) } }
    RowItem("Move to the bin", icon = Ico.bin, tint = p.warn) { shut { withContext(Dispatchers.IO) { Files.bin(f) }; Nav.say("In the bin for 30 days") } }
}
@Composable
private fun ManyMenu(l: List<File>, then: () -> Unit) = Column(Modifier.padding(8.dp)) { RowItem("Copy", icon = Ico.copy) { Nav.closeSheet(); Files.held = l to false }; RowItem("Move", icon = Ico.bag) { Nav.closeSheet(); Files.held = l to true }; RowItem("Pack into a zip", icon = Ico.box) { Nav.closeSheet(); Nav.prompt("Name of the zip", "files.zip") { n -> onMain { runCatching { withContext(Dispatchers.IO) { Zips.make(l, File(l[0].parentFile, n.removeSuffix(".zip") + ".zip")) } }.onFailure { Nav.say("It could not be packed") }; then() } } }; RowItem("Move to the bin", icon = Ico.bin, tint = pal.warn) { Nav.closeSheet(); onMain { runCatching { withContext(Dispatchers.IO) { l.forEach(Files::bin) } }.onSuccess { Nav.say("In the bin for 30 days") }.onFailure { Nav.say(it.message ?: "It didn't work") }; then() } } }
@Composable
private fun NewFile(d: File?, then: () -> Unit) = Column(Modifier.padding(8.dp)) {
    if (d == null) return@Column
    RowItem("New folder", icon = Ico.folder) { Nav.closeSheet(); Nav.prompt("Name of the folder") { if (it.isNotBlank()) { File(d, it).mkdirs(); then() } } }; RowItem("New file", icon = Ico.file) { Nav.closeSheet(); Nav.prompt("Name of the file", "note.txt") { if (it.isNotBlank()) { runCatching { File(d, it).createNewFile() }; then(); open(File(d, it)) } } }
    RowItem("Bring files here from other apps", icon = Ico.load) { Nav.closeSheet(); Nav.pick { l -> onMain { withContext(Dispatchers.IO) { l.forEach { u -> runCatching { Prefs.app.contentResolver.openInputStream(u)!!.use { i -> File(d, name(u)).outputStream().use { i.copyTo(it) } } } } }; then() } } }
}
@Composable
private fun ZipSheet(f: File) = Column(Modifier.padding(horizontal = 14.dp)) {
    val l by produceState<List<Pair<String, Long>>?>(null) { value = withContext(Dispatchers.IO) { runCatching { java.util.zip.ZipFile(f).use { z -> z.entries().asSequence().take(500).map { it.name to it.size }.toList() } }.getOrDefault(emptyList()) } }
    Head(f.name, 18f, lines = 1); LazyColumn(Modifier.heightIn(max = 360.dp).padding(vertical = 8.dp)) { items(l.orEmpty()) { (n, s) -> Row(Modifier.padding(6.dp)) { Mono(n, 12.5f, lines = 1, modifier = Modifier.weight(1f)); T(bytes(s), 12f, pal.muted) } } }
    Row(Modifier.padding(bottom = 14.dp), Arrangement.spacedBy(8.dp)) { Btn("Open with…", Modifier.weight(1f), Kind.Line) { Nav.closeSheet(); Out.view(f) }; Btn("Unpack here", Modifier.weight(1f)) { Nav.closeSheet(); onMain { runCatching { withContext(Dispatchers.IO) { Zips.open(f, File(f.parentFile, f.nameWithoutExtension)) } }.onSuccess { Nav.say("Unpacked into ${f.nameWithoutExtension}") }.onFailure { Nav.say("It could not be unpacked") } } } }
}

/** Shows a file: pictures, text with its layout, sound, films, tables. Everything else opens in another app. */
@Composable
fun OpenPage(path: String) {
    val f = File(path); val p = pal; val i = Files.icon(f)
    Column(Modifier.fillMaxSize()) {
        TopBar(f.name, bytes(f.length())) { IconBtn(Ico.share, "Share") { Out.share(listOf(f)) }; IconBtn(Ico.dots, "More") { Nav.sheet { FileMenu(f) { Nav.back() } } } }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                !f.exists() -> Empty(Ico.file, "This file is gone", "It was moved or deleted.")
                i == Ico.image && f.extension.lowercase() != "svg" -> { val b = remember(path) { runCatching { val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(path, o); var k = 1; while (maxOf(o.outWidth, o.outHeight) / k > 3000) k *= 2; BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = k })?.asImageBitmap() }.getOrNull() }; var z by remember { mutableFloatStateOf(1f) }; var o by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }; val st = androidx.compose.foundation.gestures.rememberTransformableState { a, m, _ -> z = (z * a).coerceIn(1f, 8f); o = if (z == 1f) androidx.compose.ui.geometry.Offset.Zero else o + m }; if (b != null) androidx.compose.foundation.Image(b, f.name, Modifier.fillMaxSize().transformable(st).graphicsLayer { scaleX = z; scaleY = z; translationX = o.x; translationY = o.y }) else Empty(Ico.image, "This picture can't be shown", "", "Open with another app") { Out.view(f) } }
                i == Ico.movie || i == Ico.wave -> AndroidView({ c -> android.widget.VideoView(c).apply { setMediaController(android.widget.MediaController(c).also { it.setAnchorView(this) }); setVideoPath(path); setOnPreparedListener { start() } } }, Modifier.fillMaxSize(), onRelease = { it.stopPlayback() })
                f.length() < 4_000_000 && Out.looksText(f) -> { val s = remember(path) { f.readText() }; Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) { when (f.extension.lowercase()) { "md" -> Rich(s); "csv" -> Rich("| " + s.lines().filter { it.isNotBlank() }.take(400).mapIndexed { n, r -> r.replace("|", "/").replace(",", " | ") + if (n == 0) " |\n" + "|---".repeat(r.count { it == ',' } + 1) else "" }.joinToString(" |\n| ") + " |"); else -> androidx.compose.foundation.text.selection.SelectionContainer { T(remember(s, p) { Hue.code(s, Hue.lang(f.name), p) }, Prefs.sizeCode, font = Fonts.of(Prefs.fontCode)) } } } }
                else -> Empty(i, f.name, "Arin can't show this kind of file itself.", if (f.extension == "apk") "Install it" else "Open with another app") { Out.view(f) }
            }
        }
        Spacer(Modifier.navigationBarsPadding())
    }
}

/** Arin's folders in Android's own file picker, so every app can open and save files there. */
class ArinDocuments : DocumentsProvider() {
    private val rootCols = arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID, DocumentsContract.Root.COLUMN_FLAGS, DocumentsContract.Root.COLUMN_TITLE, DocumentsContract.Root.COLUMN_SUMMARY, DocumentsContract.Root.COLUMN_DOCUMENT_ID, DocumentsContract.Root.COLUMN_ICON)
    private val docCols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_FLAGS, DocumentsContract.Document.COLUMN_SIZE)
    private fun roots() = listOf("arin" to Files.arin, "linux" to Files.linux).filter { it.second.exists() }
    override fun onCreate() = true
    private fun file(id: String): File { val r = roots().firstOrNull { it.first == id.substringBefore(':') }?.second ?: throw java.io.FileNotFoundException(id); val f = File(r, id.substringAfter(':', "")); if (!f.canonicalPath.startsWith(r.canonicalPath)) throw java.io.FileNotFoundException(id); return f }
    private fun id(f: File): String = roots().firstNotNullOf { (k, r) -> if (f.path == r.path) "$k:" else if (f.path.startsWith(r.path + "/")) "$k:" + f.path.removePrefix(r.path + "/") else null }
    override fun queryRoots(p: Array<out String>?): Cursor = MatrixCursor(p ?: rootCols).apply { roots().forEach { (k, _) -> newRow().add(DocumentsContract.Root.COLUMN_ROOT_ID, k).add(DocumentsContract.Root.COLUMN_TITLE, "Arin").add(DocumentsContract.Root.COLUMN_SUMMARY, if (k == "arin") "Arin's folder" else "Arin's Linux").add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, "$k:").add(DocumentsContract.Root.COLUMN_ICON, R.mipmap.ic_launcher).add(DocumentsContract.Root.COLUMN_FLAGS, DocumentsContract.Root.FLAG_SUPPORTS_CREATE or DocumentsContract.Root.FLAG_SUPPORTS_IS_CHILD or DocumentsContract.Root.FLAG_LOCAL_ONLY) } }
    private fun row(c: MatrixCursor, f: File) { c.newRow().add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, id(f)).add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, f.name).add(DocumentsContract.Document.COLUMN_SIZE, f.length()).add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, f.lastModified()).add(DocumentsContract.Document.COLUMN_MIME_TYPE, if (f.isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream").add(DocumentsContract.Document.COLUMN_FLAGS, (if (f.isDirectory) DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE else DocumentsContract.Document.FLAG_SUPPORTS_WRITE) or DocumentsContract.Document.FLAG_SUPPORTS_DELETE or DocumentsContract.Document.FLAG_SUPPORTS_RENAME) }
    override fun queryDocument(id: String, p: Array<out String>?): Cursor = MatrixCursor(p ?: docCols).apply { row(this, file(id)) }
    override fun queryChildDocuments(id: String, p: Array<out String>?, s: String?): Cursor = MatrixCursor(p ?: docCols).apply { file(id).listFiles().orEmpty().forEach { row(this, it) } }
    override fun openDocument(id: String, mode: String, s: CancellationSignal?): ParcelFileDescriptor = ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode))
    override fun createDocument(parent: String, mime: String, name: String): String { val d = file(parent); var f = File(d, name.replace('/', '_')); var i = 2; while (f.exists()) f = File(d, name.substringBeforeLast('.') + " ($i)" + name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }).also { i++ }; if (mime == DocumentsContract.Document.MIME_TYPE_DIR) f.mkdirs() else f.createNewFile(); return id(f) }
    override fun deleteDocument(id: String) { Files.bin(file(id)) }
    override fun renameDocument(id: String, name: String): String { val f = file(id); val t = File(f.parentFile, name.replace('/', '_')); f.renameTo(t); return id(t) }
    override fun isChildDocument(parent: String, doc: String) = runCatching { file(doc).path.startsWith(file(parent).path) }.getOrDefault(false)
}
