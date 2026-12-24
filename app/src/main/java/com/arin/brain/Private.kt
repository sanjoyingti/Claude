package com.arin.brain

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Private Space: notes, passwords, two-step codes and files. Everything is locked with a key that only the owner's PIN (and, if
 * wanted, the fingerprint) opens. No AI and no harness can read it. Forgotten PIN = nobody can open it, Arin neither.
 */
object Vault {
    class Item(val id: String, val kind: String, val name: String, val a: String, val b: String, val c: String, val at: Long) { fun json() = json("id" to id, "kind" to kind, "name" to name, "a" to a, "b" to b, "c" to c, "at" to at) }
    private val dir get() = File(Prefs.app.filesDir, "brain/private").apply { mkdirs() }
    private var key: ByteArray? = null
    var open by mutableStateOf(false); val items = mutableStateListOf<Item>()
    val made get() = File(dir, "head.json").exists()
    val finger get() = File(dir, "finger").exists()
    private fun rnd(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP); private fun raw(s: String) = Base64.decode(s, Base64.NO_WRAP)
    private fun fromPin(pin: String, salt: ByteArray): SecretKey = SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(pin.toCharArray(), salt, 210_000, 256)).encoded, "AES")
    private fun seal(k: SecretKey, d: ByteArray): ByteArray { val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, k); return c.iv + c.doFinal(d) }
    private fun unseal(k: SecretKey, d: ByteArray): ByteArray { val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, d, 0, 12)); return c.doFinal(d, 12, d.size - 12) }
    fun make(pin: String) { val k = rnd(32); val s = rnd(16); File(dir, "head.json").writeText(json("salt" to b64(s), "key" to b64(seal(fromPin(pin, s), k))).toString()); key = k; items.clear(); write(); open = true }
    fun unlock(pin: String): Boolean = runCatching { val h = JSONObject(File(dir, "head.json").readText()); key = unseal(fromPin(pin, raw(h.getString("salt"))), raw(h.getString("key"))); read(); true }.getOrDefault(false)
    fun newPin(pin: String) { val s = rnd(16); File(dir, "head.json").writeText(json("salt" to b64(s), "key" to b64(seal(fromPin(pin, s), key!!))).toString()) }
    private fun read() { val l = JSONArray(String(unseal(SecretKeySpec(key, "AES"), File(dir, "items").readBytes()))).objects(); onMain { items.clear(); items += l.map { Item(it.optString("id"), it.optString("kind"), it.optString("name"), it.optString("a"), it.optString("b"), it.optString("c"), it.optLong("at")) }; open = true } }
    private fun write() { File(dir, "items").writeBytes(seal(SecretKeySpec(key, "AES"), jarr(items.map { it.json() }).toString().toByteArray())) }
    fun put(i: Item) { items.removeAll { it.id == i.id }; items += i; write() }
    fun drop(i: Item) { items.remove(i); File(dir, i.id).delete(); write() }
    fun lock() { key?.fill(0); key = null; items.clear(); open = false }
    /** A file is locked in; the open one can then be deleted. */
    fun hide(name: String, d: ByteArray) { val id = java.util.UUID.randomUUID().toString().take(8); File(dir, id).writeBytes(seal(SecretKeySpec(key, "AES"), d)); onMain { put(Item(id, "file", name, bytes(d.size.toLong()), "", "", System.currentTimeMillis())) } }
    fun show(i: Item): ByteArray = unseal(SecretKeySpec(key, "AES"), File(dir, i.id).readBytes())
    fun away() { lock(); dir.deleteRecursively() }

    // ---- fingerprint: the key is kept a second time, locked by the phone's own safe
    private const val NAME = "arin-private"
    private fun phoneKey(new: Boolean): SecretKey { val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }; if (!new) return ks.getKey(NAME, null) as SecretKey; return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes("GCM").setEncryptionPaddings("NoPadding").setUserAuthenticationRequired(true).build()) }.generateKey() }
    fun fingerOn() = touch("Use your fingerprint for Private Space", runCatching { Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, phoneKey(true)) } }.getOrElse { return Nav.say("Set up a fingerprint in Android first") }) { c -> File(dir, "finger").writeBytes(c.iv + c.doFinal(key!!)); Nav.say("Done") }
    fun fingerOff() { File(dir, "finger").delete() }
    fun fingerOpen() { val d = runCatching { File(dir, "finger").readBytes() }.getOrNull() ?: return; touch("Open Private Space", runCatching { Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, phoneKey(false), GCMParameterSpec(128, d, 0, 12)) } }.getOrElse { fingerOff(); return Nav.say("Your fingerprints changed, so use the PIN once") }) { c -> key = c.doFinal(d, 12, d.size - 12); read() } }
    private fun touch(title: String, c: Cipher, then: (Cipher) -> Unit) {
        val a = Nav.activity.get() ?: return; if (Build.VERSION.SDK_INT < 28) return Nav.say("This needs Android 9")
        android.hardware.biometrics.BiometricPrompt.Builder(a).setTitle(title).setNegativeButton("Use the PIN", a.mainExecutor) { _, _ -> }.build().authenticate(android.hardware.biometrics.BiometricPrompt.CryptoObject(c), android.os.CancellationSignal(), a.mainExecutor, object : android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() { override fun onAuthenticationSucceeded(r: android.hardware.biometrics.BiometricPrompt.AuthenticationResult) { runCatching { then(r.cryptoObject!!.cipher!!) }.onFailure { Nav.say("It didn't work") } } })
    }

    // ---- two-step codes (RFC 6238)
    private fun b32(s: String): ByteArray { val t = s.uppercase().filter { it in "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567" }; var v = 0L; var n = 0; val o = java.io.ByteArrayOutputStream(); for (c in t) { v = (v shl 5) or "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(c).toLong(); n += 5; if (n >= 8) { n -= 8; o.write((v shr n).toInt() and 255); v = v and ((1L shl n) - 1) } }; return o.toByteArray() }
    fun code(secret: String, at: Long = System.currentTimeMillis(), digits: Int = 6, step: Int = 30, alg: String = "SHA1"): String = runCatching { val m = Mac.getInstance("Hmac$alg"); m.init(SecretKeySpec(b32(secret), "RAW")); val h = m.doFinal(java.nio.ByteBuffer.allocate(8).putLong(at / 1000 / step).array()); val o = h.last().toInt() and 15; val v = ((h[o].toInt() and 127) shl 24) or ((h[o + 1].toInt() and 255) shl 16) or ((h[o + 2].toInt() and 255) shl 8) or (h[o + 3].toInt() and 255); (v % Math.pow(10.0, digits.toDouble()).toInt()).toString().padStart(digits, '0') }.getOrDefault("------")
}

@Composable
fun PrivatePage() {
    val p = pal; var pin by remember { mutableStateOf("") }; var again by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }; var bad by remember { mutableStateOf(false) }; var kind by remember { mutableStateOf("all") }
    DisposableEffect(Unit) { onDispose { Vault.lock() } }
    LaunchedEffect(Unit) { if (Vault.made && Vault.finger) Vault.fingerOpen() }
    if (!Vault.open) { Page("Private Space") {
        Column(Modifier.fillMaxWidth().padding(vertical = 34.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) { Box(Modifier.size(76.dp).clip(CircleShape).background(p.panel), Alignment.Center) { Icon24(Ico.lock, p.amber, 34.dp) }; Head(if (Vault.made) "Your PIN" else "Choose a PIN or a password", 20f); T(if (Vault.made) "Only you can open this." else "Notes, passwords, codes and files, locked on this phone. No AI can read them.", 14.5f, p.muted, align = androidx.compose.ui.text.style.TextAlign.Center) }
        fun go() { if (busy) return; if (!Vault.made && (pin.length < 4 || pin != again)) { Nav.say(if (pin.length < 4) "Use at least 4 letters or digits" else "Both must be the same"); return }; busy = true; val x = pin; pin = ""; again = ""; onMain { val ok = withContext(Dispatchers.Default) { if (Vault.made) Vault.unlock(x) else { withContext(Dispatchers.Main) { Vault.make(x) }; true } }; busy = false; bad = !ok } }
        Field(pin, { pin = it }, "PIN or password", secret = true, onDone = { if (Vault.made) go() }); if (!Vault.made) { Spacer(Modifier.height(8.dp)); Field(again, { again = it }, "Once more", secret = true, onDone = ::go); Hint("Write it down somewhere safe. If you forget it, nobody can open this again, not even Arin.") }
        if (bad) Hint("That was not the right one.", p.warn); Spacer(Modifier.height(8.dp)); Btn(if (busy) "Opening" else if (Vault.made) "Open" else "Lock it with this", Modifier.fillMaxWidth(), on = !busy && pin.isNotBlank(), onClick = ::go)
        if (Vault.made) { Spacer(Modifier.height(8.dp)); if (Vault.finger) Btn("Use the fingerprint", Modifier.fillMaxWidth(), Kind.Line) { Vault.fingerOpen() }; T("I forgot it", 14f, p.muted, modifier = Modifier.tap { Nav.confirm("Start over?", "Everything in Private Space is deleted. Without the PIN nobody can read it any more.", "Delete all of it", danger = true) { Vault.away() } }.padding(14.dp)) }
    }; return }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }; LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    Page("Private Space", actions = { IconBtn(Ico.plus, "Add") { Nav.sheet { Column(Modifier.padding(8.dp)) { RowItem("Password", icon = Ico.lock) { Nav.closeSheet(); Nav.sheet { VaultEdit("login", null) } }; RowItem("Two-step code", "The key that a site shows beside its square picture", icon = Ico.clock) { Nav.closeSheet(); Nav.sheet { VaultEdit("code", null) } }; RowItem("Note", icon = Ico.note) { Nav.closeSheet(); Nav.sheet { VaultEdit("note", null) } }; RowItem("File or photo", "A locked copy. You can delete the open one afterwards", icon = Ico.file) { Nav.closeSheet(); Nav.pick { l -> onMain { l.forEach { u -> withContext(Dispatchers.IO) { runCatching { Vault.hide(name(u), Prefs.app.contentResolver.openInputStream(u)!!.use { it.readBytes() }) }.onFailure { Nav.say("That file is too large") } } } } } } } } }; IconBtn(Ico.dots, "More") { Nav.sheet { Column(Modifier.padding(8.dp)) { RowItem("Another PIN", icon = Ico.edit) { Nav.closeSheet(); Nav.prompt("New PIN or password") { if (it.length >= 4) { Vault.newPin(it); Nav.say("Changed") } else Nav.say("Use at least 4 letters or digits") } }; TogRow("Open with my fingerprint", null, Vault.finger) { if (it) { Nav.closeSheet(); Vault.fingerOn() } else Vault.fingerOff() }; RowItem("Lock it now", icon = Ico.lock) { Nav.closeSheet(); Vault.lock() } } } } }) {
        Row(Modifier.padding(bottom = 10.dp), Arrangement.spacedBy(8.dp)) { listOf("all" to "All", "login" to "Passwords", "code" to "Codes", "note" to "Notes", "file" to "Files").forEach { (k, n) -> Chip(n, kind == k) { kind = k } } }
        val l = Vault.items.filter { kind == "all" || it.kind == kind }.sortedBy { it.name.lowercase() }
        if (l.isEmpty()) Empty(Ico.lock, "Nothing here yet", "Add something with +.") else Panel { l.forEachIndexed { i, x -> if (i > 0) Line(16.dp)
            if (x.kind == "code") RowItem(x.name, x.b.ifBlank { null }, icon = Ico.clock, tint = p.amber, trail = { val c = Vault.code(x.a, now); T(c.take(3) + " " + c.drop(3), 20f, if (30 - now / 1000 % 30 < 6) p.warn else p.text, FontWeight.SemiBold, Fonts.of(Prefs.fontCode)); T("${30 - now / 1000 % 30}", 12.5f, p.muted) }, hold = { Nav.sheet { VaultEdit("code", x) } }) { Out.copy(Vault.code(x.a, now)) }
            else RowItem(x.name, when (x.kind) { "login" -> x.a; "file" -> x.a; else -> x.a.take(80) }, icon = when (x.kind) { "login" -> Ico.lock; "file" -> Ico.file; else -> Ico.note }, tint = p.amber, trail = { if (x.kind == "login") T("Copy", 14f, p.accent, FontWeight.Medium, modifier = Modifier.tap("Copy the password") { Out.copy(x.b) }.padding(8.dp)) }) { if (x.kind == "file") Nav.sheet { Column(Modifier.padding(8.dp)) { RowItem("Open", icon = Ico.eye) { Nav.closeSheet(); onMain { val f = withContext(Dispatchers.IO) { File(File(Prefs.app.cacheDir, "exports").apply { mkdirs() }, x.name).apply { writeBytes(Vault.show(x)) } }; Nav.open(android.content.Intent(android.content.Intent.ACTION_VIEW).setDataAndType(Out.uri(f), Out.mime(f)).addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)); delay(120_000); f.delete() } }; RowItem("Take it out", "Saves an open copy in Downloads", icon = Ico.load) { Nav.closeSheet(); onMain { Nav.say(withContext(Dispatchers.IO) { val f = File(Prefs.app.cacheDir, x.name).apply { writeBytes(Vault.show(x)) }; Out.download(f).also { f.delete() } }) } }; RowItem("Delete", icon = Ico.bin, tint = p.warn) { Nav.closeSheet(); Vault.drop(x) } } } else Nav.sheet { VaultEdit(x.kind, x) } } } }
    }
}
@Composable
private fun VaultEdit(kind: String, x: Vault.Item?) = Column(Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
    var n by remember { mutableStateOf(x?.name.orEmpty()) }; var a by remember { mutableStateOf(x?.a.orEmpty()) }; var b by remember { mutableStateOf(x?.b.orEmpty()) }; var c by remember { mutableStateOf(x?.c.orEmpty()) }; var see by remember { mutableStateOf(false) }
    Head(when (kind) { "login" -> "Password"; "code" -> "Two-step code"; else -> "Note" }, 20f); Field(n, { n = it }, if (kind == "note") "Title" else "Site or app")
    when (kind) { "login" -> { Field(a, { a = it }, "User name or e-mail"); Field(b, { b = it }, "Password", secret = !see, mono = true, trail = { IconBtn(Ico.eye, "Show it", pal.muted, 20.dp, 40.dp) { see = !see }; IconBtn(Ico.again, "Make a strong one", pal.accent, 20.dp, 40.dp) { val r = java.security.SecureRandom(); b = (1..18).map { "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789-_!%+"[r.nextInt(62)] }.joinToString(""); see = true } }); Field(c, { c = it }, "Remark", min = 2) }; "code" -> { Field(a, { s -> a = s; if (s.startsWith("otpauth://")) runCatching { val u = android.net.Uri.parse(s); a = u.getQueryParameter("secret").orEmpty(); b = u.path.orEmpty().trim('/').substringAfter(':'); if (n.isBlank()) n = u.getQueryParameter("issuer") ?: u.path.orEmpty().trim('/').substringBefore(':') } }, "Key, or the whole otpauth:// address", mono = true); Field(b, { b = it }, "Account") }; else -> Field(a, { a = it }, "Text", min = 7) }
    Row(Modifier.padding(bottom = 12.dp), Arrangement.spacedBy(10.dp)) { if (x != null) Btn("Delete", Modifier.weight(1f), Kind.Warn) { Vault.drop(x); Nav.closeSheet() }; Btn("Save", Modifier.weight(1.4f), on = n.isNotBlank()) { Vault.put(Vault.Item(x?.id ?: java.util.UUID.randomUUID().toString().take(8), kind, n.trim(), a.trim(), b.trim(), c.trim(), System.currentTimeMillis())); Nav.closeSheet() } }
}

/** One file with everything of the new pages, and Arin's own backup beside it. */
@Composable
fun BackupPage() = Page("Backup") {
    var busy by remember { mutableStateOf("") }; var projects by remember { mutableStateOf(true) }; var says by remember { mutableStateOf("") }; val p = pal
    Hint("Chats, notes, teams, skills, themes, mini apps, Private Space (still locked), settings and, if you want, your projects. API keys and logins are left out.")
    Panel { TogRow("Also my project folders", "Without packages that can be fetched again", projects) { projects = it } }
    Spacer(Modifier.height(12.dp)); Btn(if (busy.isEmpty()) "Make a backup" else busy, Modifier.fillMaxWidth(), on = busy.isEmpty(), icon = Ico.load) { busy = "Packing"; onMain { runCatching { val f = withContext(Dispatchers.IO) { Talk.saveAll(); delay(300); Backup.make(projects) }; says = withContext(Dispatchers.IO) { Out.download(f) }; Out.share(listOf(f)) }.onFailure { says = it.message ?: "It didn't work" }; busy = "" } }
    Spacer(Modifier.height(8.dp)); Btn("Bring one back", Modifier.fillMaxWidth(), Kind.Line, Ico.again, on = busy.isEmpty()) { Nav.pick("*/*", false) { u -> Nav.confirm("Bring this backup back?", "What is in the backup replaces what is on the phone now. Arin closes afterwards; open it again.", "Bring it back") { busy = "Unpacking"; onMain { val ok = withContext(Dispatchers.IO) { runCatching { Backup.back(u.first()) } }; busy = ""; ok.onSuccess { says = "It is back. Arin closes now."; delay(1500); android.os.Process.killProcess(android.os.Process.myPid()) }.onFailure { says = it.message ?: "That is not a backup of Arin" } } } } }
    if (says.isNotEmpty()) Hint(says, p.accent)
    Label("Arin's own backup"); Panel { RowItem("Chats and files of Arin's own pages", "Arin's backup, as before", icon = Ico.box) { busy = "Arin's own backup"; onMain { says = runCatching { com.arin.settings.ArinFolder.backup(Prefs.app) }.getOrElse { it.message ?: "It didn't work" }; busy = "" } } }
}
object Backup {
    private val secret = setOf("plugins")
    fun make(projects: Boolean): File {
        val out = File(File(Prefs.app.cacheDir, "exports").apply { mkdirs() }, "Arin-backup-" + java.text.SimpleDateFormat("yyyy-MM-dd-HHmm", java.util.Locale.US).format(System.currentTimeMillis()) + ".zip"); val base = File(Prefs.app.filesDir, "brain")
        java.util.zip.ZipOutputStream(out.outputStream().buffered()).use { z ->
            fun put(n: String, f: File) { z.putNextEntry(java.util.zip.ZipEntry(n)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
            z.putNextEntry(java.util.zip.ZipEntry("arin.json")); val all = Prefs.app.getSharedPreferences("arin_brain", 0).all.filterKeys { it !in secret }; z.write(json("arin" to 415, "prefs" to JSONObject().apply { all.forEach { (k, v) -> put(k, json("t" to v!!::class.java.simpleName, "v" to if (v is Float) v.toDouble() else v)) } }).toString().toByteArray()); z.closeEntry()
            base.walkTopDown().onEnter { it.name != "bin" }.filter { it.isFile }.forEach { put("brain/" + it.relativeTo(base).path, it) }
            val pr = Engine.file(Proj.HOME); if (projects && Engine.linuxReady() && pr.exists()) pr.walkTopDown().onEnter { it.name !in setOf("node_modules", ".gradle", "build", "__pycache__", ".venv") }.filter { it.isFile }.forEach { put("projects/" + it.relativeTo(pr).path, it) }
        }
        return out
    }
    fun back(u: android.net.Uri) {
        val z = File(Prefs.app.cacheDir, "back.zip"); Prefs.app.contentResolver.openInputStream(u)!!.use { i -> z.outputStream().use { i.copyTo(it) } }; val t = File(Prefs.app.cacheDir, "back").apply { deleteRecursively() }; Zips.open(z, t); val h = JSONObject(File(t, "arin.json").readText())
        val e = Prefs.app.getSharedPreferences("arin_brain", 0).edit(); val pr = h.getJSONObject("prefs"); pr.keys().forEach { k -> val x = pr.getJSONObject(k); when (x.optString("t")) { "String" -> e.putString(k, x.optString("v")); "Boolean" -> e.putBoolean(k, x.optBoolean("v")); "Integer" -> e.putInt(k, x.optInt("v")); "Float" -> e.putFloat(k, x.optDouble("v").toFloat()); "Long" -> e.putLong(k, x.optLong("v")) } }; e.commit()
        File(t, "brain").takeIf { it.exists() }?.copyRecursively(File(Prefs.app.filesDir, "brain"), true); if (Engine.linuxReady()) File(t, "projects").takeIf { it.exists() }?.copyRecursively(Engine.file(Proj.HOME).apply { mkdirs() }, true); t.deleteRecursively(); z.delete()
    }
}
