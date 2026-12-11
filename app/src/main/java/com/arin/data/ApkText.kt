package com.arin.data

import java.io.Writer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Reads an APK as text, so the model (and the Web AI sites it asks) can study an app: the decoded AndroidManifest.xml,
 * the app's other XML (layouts, network-security config…), its readable asset files, its classes (from the DEX files,
 * app code first, libraries summarised), the web addresses in its code, and the list of everything inside.
 * Pure Kotlin, no tools needed. Editing and rebuilding the APK is REA's job (built-in Linux).
 */
object ApkText {
    fun write(z: ZipFile, w: Writer, maxEntryBytes: Long) {
        val entries = z.entries().toList().filter { !it.isDirectory }
        fun bytes(n: String, max: Int = 8 * 1024 * 1024): ByteArray? =
            z.getEntry(n)?.takeIf { it.size in 0..max.toLong() }?.let { e -> z.getInputStream(e).use { it.readBytes() } }

        w.write("APK contents (${entries.size} files). Binary XML is decoded below; code is listed by class.\n")

        // 1. The manifest: package, version, SDKs, permissions, components, cleartext/network settings.
        bytes("AndroidManifest.xml")?.let { b ->
            w.write("\n<file name=\"AndroidManifest.xml\" decoded=\"true\">\n")
            w.write(runCatching { Axml.decode(b) }.getOrElse { "(couldn't decode: ${it.message})" })
            w.write("\n</file>\n")
        }

        // 2. The app's own XML resources (decoded), most useful first, within a budget.
        var budget = 400_000
        val xmls = entries.filter { it.name.startsWith("res/") && it.name.endsWith(".xml") }
            .sortedBy { e -> when { "/xml" in e.name -> 0; "/layout" in e.name -> 1; "/values" in e.name -> 2; else -> 3 } }
        for (e in xmls) {
            if (budget <= 0) { w.write("\n(more XML resources not shown: the budget for this file is used up)\n"); break }
            val b = bytes(e.name, 1_000_000) ?: continue
            val text = runCatching { if (Axml.isBinary(b)) Axml.decode(b) else String(b) }.getOrNull() ?: continue
            if (text.length > 60_000) continue
            w.write("\n<file name=\"${e.name}\" decoded=\"true\">\n$text\n</file>\n"); budget -= text.length
        }

        // 3. The app's strings (resources.arsc string pool), a sample.
        bytes("resources.arsc", 40 * 1024 * 1024)?.let { b ->
            val strings = runCatching { Axml.firstStringPool(b) }.getOrDefault(emptyList())
                .filter { it.isNotBlank() && !it.startsWith("res/") }.distinct()
            if (strings.isNotEmpty()) {
                w.write("\n<file name=\"resources.arsc\" part=\"strings\" count=\"${strings.size}\">\n")
                strings.take(1500).forEach { w.write(it.replace("\n", "\\n").take(300)); w.write("\n") }
                if (strings.size > 1500) w.write("…(${strings.size - 1500} more)\n")
                w.write("</file>\n")
            }
        }

        // 4. Classes and web addresses from the DEX code.
        val classes = mutableListOf<String>(); val urls = linkedSetOf<String>()
        // Read dex one at a time, cap each (a big app has several multi-MB dex files), and degrade on low memory instead
        // of crashing the whole app: a huge APK still gets analyzed as far as memory allows.
        var dexSkipped = 0
        for (e in entries.filter { it.name.matches(Regex("classes\\d*\\.dex")) }) {
            try {
                val b = bytes(e.name, 24 * 1024 * 1024)
                if (b == null) { dexSkipped++; continue }
                runCatching { Dex.read(b, classes, urls) }
            } catch (o: OutOfMemoryError) {
                dexSkipped++  // the ByteArray is now unreferenced; carry on with what was read
            }
        }
        if (dexSkipped > 0) w.write("\n(note: $dexSkipped code file(s) were too large to list fully on this phone)\n")
        if (classes.isNotEmpty()) {
            val lib = Regex("^(android|androidx|kotlin|kotlinx|java|javax|com\\.google|org\\.jetbrains|okhttp3|okio|retrofit2|dagger|io\\.reactivex|org\\.intellij|com\\.squareup|org\\.json|_COROUTINE)\\.")
            val (libs, own) = classes.distinct().partition { lib.containsMatchIn(it) }
            w.write("\n<classes count=\"${classes.size}\">\nApp code (${own.size} classes):\n")
            own.sorted().take(4000).forEach { w.write(it); w.write("\n") }
            if (own.size > 4000) w.write("…(${own.size - 4000} more)\n")
            w.write("Libraries (${libs.size} classes): ")
            w.write(libs.groupingBy { it.split('.').take(2).joinToString(".") }.eachCount().entries.sortedByDescending { it.value }
                .take(40).joinToString { "${it.key} (${it.value})" })
            w.write("\n</classes>\n")
        }
        if (urls.isNotEmpty()) w.write("\n<urls>\n${urls.take(300).joinToString("\n")}\n</urls>\n")

        // 5. Readable files (assets, configs): as text.
        entries.filter { !it.name.endsWith(".xml") && !it.name.endsWith(".dex") && it.name != "resources.arsc" && !it.name.startsWith("META-INF/") }
            .forEach { e ->
                val head = z.getInputStream(e).use { s -> ByteArray(4096).let { b -> b.copyOf(s.read(b).coerceAtLeast(0)) } }
                if (head.isEmpty() || head.any { it.toInt() == 0 }) return@forEach
                w.write("\n<file name=\"${e.name}\">\n")
                z.getInputStream(e).bufferedReader().use { r ->
                    val buf = CharArray(64 * 1024); var total = 0L
                    while (total < maxEntryBytes) { val n = r.read(buf); if (n < 0) break; w.write(buf, 0, n); total += n }
                    if (total >= maxEntryBytes) w.write("\n…(cut here: too long)")
                }
                w.write("\n</file>\n")
            }

        w.write("\nAll files:\n")
        entries.forEach { w.write("- ${it.name} (${Attachments.readableSize(it.size)})\n") }
    }
}

/** Android's binary XML (AXML) and string pools. */
internal object Axml {
    fun isBinary(b: ByteArray) = b.size > 8 && b[0].toInt() == 0x03 && b[1].toInt() == 0x00

    private fun le(b: ByteArray): ByteBuffer = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

    /** A string pool chunk at [at]. */
    fun pool(b: ByteArray, at: Int): List<String> {
        val bb = le(b)
        val headerSize = bb.getShort(at + 2).toInt() and 0xFFFF
        val count = bb.getInt(at + 8)
        val flags = bb.getInt(at + 16)
        val stringsStart = bb.getInt(at + 20)
        val utf8 = flags and 0x100 != 0
        return List(count) { i ->
            runCatching {
                var p = at + stringsStart + bb.getInt(at + headerSize + i * 4)
                if (utf8) {
                    p += if (b[p].toInt() and 0x80 != 0) 2 else 1          // length in characters
                    var len = b[p].toInt() and 0xFF
                    if (len and 0x80 != 0) { len = ((len and 0x7F) shl 8) or (b[p + 1].toInt() and 0xFF); p += 2 } else p += 1
                    String(b, p, len, Charsets.UTF_8)
                } else {
                    var len = bb.getShort(p).toInt() and 0xFFFF
                    if (len and 0x8000 != 0) { len = ((len and 0x7FFF) shl 16) or (bb.getShort(p + 2).toInt() and 0xFFFF); p += 4 } else p += 2
                    String(b, p, len * 2, Charsets.UTF_16LE)
                }
            }.getOrDefault("")
        }
    }

    /** The first string pool in a resource table (resources.arsc): the app's string values. */
    fun firstStringPool(b: ByteArray): List<String> {
        val bb = le(b)
        val headerSize = bb.getShort(2).toInt() and 0xFFFF
        var p = headerSize
        while (p + 8 <= b.size) {
            val type = bb.getShort(p).toInt() and 0xFFFF
            if (type == 0x0001) return pool(b, p)
            p += bb.getInt(p + 4).takeIf { it > 0 } ?: return emptyList()
        }
        return emptyList()
    }

    private val androidAttrs = mapOf(
        0x01010000 to "theme", 0x01010001 to "label", 0x01010002 to "icon", 0x01010003 to "name", 0x01010006 to "permission",
        0x0101000f to "debuggable", 0x01010010 to "exported", 0x01010024 to "value", 0x01010027 to "scheme", 0x01010028 to "host",
        0x0101020c to "minSdkVersion", 0x01010270 to "targetSdkVersion", 0x0101021b to "versionCode", 0x0101021c to "versionName",
        0x010104ec to "usesCleartextTraffic", 0x01010527 to "networkSecurityConfig", 0x01010280 to "allowBackup",
        0x0101001e to "screenOrientation", 0x0101026c to "authorities", 0x0101000e to "enabled",
    )

    fun decode(b: ByteArray): String {
        val bb = le(b)
        var strings = emptyList<String>()
        var resIds = IntArray(0)
        val prefixes = HashMap<String, String>()
        val pendingNs = mutableListOf<Pair<String, String>>()
        val out = StringBuilder()
        var depth = 0
        fun str(i: Int) = if (i < 0 || i >= strings.size) "" else strings[i]
        var p = bb.getShort(2).toInt() and 0xFFFF
        while (p + 8 <= b.size) {
            val type = bb.getShort(p).toInt() and 0xFFFF
            val headerSize = bb.getShort(p + 2).toInt() and 0xFFFF
            val size = bb.getInt(p + 4)
            if (size <= 0) break
            when (type) {
                0x0001 -> strings = pool(b, p)
                0x0180 -> resIds = IntArray((size - headerSize) / 4) { bb.getInt(p + headerSize + it * 4) }
                0x0100 -> { val pre = str(bb.getInt(p + 16)); val uri = str(bb.getInt(p + 20)); prefixes[uri] = pre; pendingNs += pre to uri }
                0x0102 -> {
                    val name = str(bb.getInt(p + 20))
                    val attrStart = bb.getShort(p + 24).toInt() and 0xFFFF
                    val attrSize = bb.getShort(p + 26).toInt() and 0xFFFF
                    val count = bb.getShort(p + 28).toInt() and 0xFFFF
                    out.append("  ".repeat(depth)).append('<').append(name)
                    pendingNs.forEach { (pre, uri) -> out.append(" xmlns:").append(pre).append("=\"").append(uri).append('"') }
                    pendingNs.clear()
                    for (k in 0 until count) {
                        val a = p + 16 + attrStart + k * attrSize
                        val ns = bb.getInt(a); val ni = bb.getInt(a + 4); val raw = bb.getInt(a + 8)
                        val dataType = b[a + 15].toInt() and 0xFF; val data = bb.getInt(a + 16)
                        var an = str(ni)
                        if (an.isEmpty() && ni in resIds.indices) an = androidAttrs[resIds[ni]] ?: "attr_0x%08x".format(resIds[ni])
                        val pre = if (ns != -1) prefixes[str(ns)]?.let { "$it:" } ?: "" else ""
                        val v = if (raw != -1) str(raw) else when (dataType) {
                            0x01 -> "@0x%08x".format(data); 0x02 -> "?0x%08x".format(data); 0x03 -> str(data)
                            0x04 -> java.lang.Float.intBitsToFloat(data).toString()
                            0x10 -> data.toString(); 0x11 -> "0x%x".format(data); 0x12 -> (data != 0).toString()
                            else -> "0x%x".format(data)
                        }
                        out.append(' ').append(pre).append(an).append("=\"").append(v.replace("\"", "&quot;")).append('"')
                    }
                    out.append(">\n"); depth++
                }
                0x0103 -> { depth = (depth - 1).coerceAtLeast(0); out.append("  ".repeat(depth)).append("</").append(str(bb.getInt(p + 20))).append(">\n") }
                0x0104 -> out.append("  ".repeat(depth)).append(str(bb.getInt(p + 16))).append('\n')
            }
            p += size
        }
        return out.toString()
    }
}

/** Class names and web addresses from a DEX file. */
internal object Dex {
    fun read(b: ByteArray, classes: MutableList<String>, urls: MutableSet<String>) {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        val stringCount = bb.getInt(0x38); val stringOff = bb.getInt(0x3C)
        val typeOff = bb.getInt(0x44)
        val classCount = bb.getInt(0x60); val classOff = bb.getInt(0x64)
        fun string(i: Int): String {
            var p = bb.getInt(stringOff + i * 4)
            while (b[p].toInt() and 0x80 != 0) p++          // skip the uleb128 length
            p++
            var end = p; while (end < b.size && b[end].toInt() != 0) end++
            return String(b, p, end - p, Charsets.UTF_8)
        }
        for (k in 0 until classCount) {
            val typeIdx = bb.getInt(classOff + k * 32)
            val desc = string(bb.getInt(typeOff + typeIdx * 4))
            if (desc.startsWith("L") && desc.endsWith(";")) classes += desc.substring(1, desc.length - 1).replace('/', '.')
        }
        val url = Regex("""https?://[^\s"'<>]{4,200}""")
        for (i in 0 until stringCount) {
            if (urls.size >= 300) break
            val s = runCatching { string(i) }.getOrNull() ?: continue
            if (s.length < 300 && (s.startsWith("http://") || s.startsWith("https://"))) url.find(s)?.let { urls += it.value }
        }
    }
}
