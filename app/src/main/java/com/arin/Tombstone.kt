package com.arin

/**
 * Android hands a native crash over as a "tombstone" in a binary format (protobuf), not text. This reads the parts that
 * say what went wrong — the signal, the abort message, the cause, the crashed thread's full stack, the other threads'
 * tops and the last log lines — into plain text for Logs. Null if it isn't a tombstone it can read.
 */
object Tombstone {
    private class Reader(val b: ByteArray, var p: Int = 0, val end: Int = b.size) {
        fun more() = p < end
        fun varint(): Long {
            var r = 0L; var s = 0
            while (true) { val x = b[p++].toInt() and 0xFF; r = r or ((x and 0x7F).toLong() shl s); if (x < 0x80) return r; s += 7 }
        }
        /** (field, wire type, value or sub-reader). */
        fun next(): Triple<Int, Int, Any> {
            val key = varint(); val field = (key ushr 3).toInt(); val wt = (key and 7).toInt()
            return when (wt) {
                0 -> Triple(field, wt, varint())
                1 -> { p += 8; Triple(field, wt, 0L) }
                2 -> { val len = varint().toInt(); val r = Reader(b, p, p + len); p += len; Triple(field, wt, r) }
                5 -> { p += 4; Triple(field, wt, 0L) }
                else -> throw IllegalStateException("wire type $wt")
            }
        }
        fun str() = String(b, p, end - p, Charsets.UTF_8)
    }

    private class Frame(var pc: Long = 0, var fn: String = "", var off: Long = 0, var file: String = "")
    private class Thread(var id: Long = 0, var name: String = "", val frames: MutableList<Frame> = mutableListOf())

    fun read(bytes: ByteArray): String? = runCatching {
        val r = Reader(bytes)
        var tid = 0L; var signal = ""; var code = ""; var fault: Long? = null; var abort = ""
        val causes = mutableListOf<String>(); val threads = mutableListOf<Thread>(); val logs = mutableListOf<String>()
        var fingerprint = ""
        while (r.more()) {
            val (f, _, v) = r.next()
            when (f) {
                2 -> fingerprint = (v as Reader).str()
                6 -> tid = v as Long
                10 -> { val s = v as Reader; var hasFault = false; var addr = 0L
                    while (s.more()) { val (sf, _, sv) = s.next(); when (sf) { 2 -> signal = (sv as Reader).str(); 4 -> code = (sv as Reader).str(); 8 -> hasFault = (sv as Long) != 0L; 9 -> addr = sv as Long } }
                    if (hasFault) fault = addr }
                14 -> abort = (v as Reader).str()
                15 -> { val c = v as Reader; while (c.more()) { val (cf, _, cv) = c.next(); if (cf == 1) causes += (cv as Reader).str() } }
                16 -> { val e = v as Reader; while (e.more()) { val (ef, _, ev) = e.next(); if (ef == 2) threads += thread(ev as Reader) } }
                18 -> { val lb = v as Reader
                    while (lb.more()) { val (lf, _, lv) = lb.next()
                        if (lf == 2) { val m = lv as Reader; var tag = ""; var msg = ""; var prio = 0L; var ts = ""
                            while (m.more()) { val (mf, _, mv) = m.next(); when (mf) { 1 -> ts = (mv as Reader).str(); 4 -> prio = mv as Long; 5 -> tag = (mv as Reader).str(); 6 -> msg = (mv as Reader).str() } }
                            logs += "$ts ${"VDIWEF".getOrElse((prio - 2).toInt()) { '?' }} $tag: $msg" } } }
            }
        }
        if (signal.isEmpty() && threads.isEmpty()) return null
        buildString {
            append("Signal: $signal${if (code.isNotEmpty()) " ($code)" else ""}${fault?.let { ", fault address 0x%x".format(it) } ?: ""}\n")
            if (abort.isNotBlank()) append("Abort message: $abort\n")
            causes.forEach { append("Cause: $it\n") }
            if (fingerprint.isNotBlank()) append("Build: $fingerprint\n")
            val crashed = threads.firstOrNull { it.id == tid }
            fun frames(t: Thread, max: Int) = t.frames.take(max).mapIndexed { i, fr ->
                val fn = if (fr.fn.isNotEmpty()) " (${fr.fn}+${fr.off})" else ""
                "  #%02d pc 0x%x  %s%s".format(i, fr.pc, fr.file, fn)
            }.joinToString("\n")
            if (crashed != null) append("\nCrashed thread: ${crashed.name} (tid ${crashed.id})\n${frames(crashed, 64)}\n")
            threads.filter { it !== crashed }.take(12).forEach { append("\nThread ${it.name} (tid ${it.id}):\n${frames(it, 6)}\n") }
            if (threads.size > 13) append("\n…${threads.size - 13} more threads\n")
            if (logs.isNotEmpty()) append("\nLast log lines:\n" + logs.takeLast(80).joinToString("\n") + "\n")
        }
    }.getOrNull()

    private fun thread(r: Reader): Thread {
        val t = Thread()
        while (r.more()) {
            val (f, _, v) = r.next()
            when (f) {
                1 -> t.id = v as Long
                2 -> t.name = (v as Reader).str()
                4 -> { val fr = Frame(); val x = v as Reader
                    while (x.more()) { val (ff, _, fv) = x.next(); when (ff) { 2 -> fr.pc = fv as Long; 4 -> fr.fn = (fv as Reader).str(); 5 -> fr.off = fv as Long; 6 -> fr.file = (fv as Reader).str() } }
                    t.frames += fr }
            }
        }
        return t
    }
}
