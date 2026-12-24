package com.arin.player.engine

import kotlin.math.abs

/** Lossless FLAC, about half the size of WAV, so sending a part takes half the time. 16 bit, mono. */
object Flac {
    private const val BLOCK = 4096

    private class Bits(capacity: Int) {
        var buf = ByteArray(capacity)
        var size = 0
        private var acc = 0L
        private var n = 0

        fun put(value: Long, bits: Int) {
            var left = bits
            while (left > 0) {
                val take = minOf(left, 8 - n)
                acc = (acc shl take) or ((value ushr (left - take)) and ((1L shl take) - 1))
                n += take
                left -= take
                if (n == 8) {
                    if (size == buf.size) buf = buf.copyOf(size * 2)
                    buf[size++] = acc.toByte()
                    acc = 0
                    n = 0
                }
            }
        }

        fun unary(q: Int) {
            var left = q
            while (left >= 32) {
                put(0, 32)
                left -= 32
            }
            put(1, left + 1)
        }

        fun align() {
            if (n > 0) put(0, 8 - n)
        }
    }

    fun encode(pcm: FloatArray, rate: Int = SAMPLE_RATE): ByteArray {
        val x = IntArray(pcm.size) { (pcm[it].coerceIn(-1f, 1f) * 32767).toInt() }
        val out = Bits(pcm.size + 1024)
        "fLaC".forEach { out.put(it.code.toLong(), 8) }
        out.put(0x80, 8) // stream info, the only header block
        out.put(34, 24)
        out.put(BLOCK.toLong(), 16)
        out.put(BLOCK.toLong(), 16)
        out.put(0, 48)
        out.put(rate.toLong(), 20)
        out.put(0, 3)
        out.put(15, 5)
        out.put(x.size.toLong(), 36)
        repeat(4) { out.put(0, 32) }
        var frame = 0
        var at = 0
        while (at < x.size) {
            val n = minOf(BLOCK, x.size - at)
            frame(out, x, at, n, frame++)
            at += n
        }
        return out.buf.copyOf(out.size)
    }

    private fun frame(out: Bits, x: IntArray, at: Int, n: Int, number: Int) {
        val start = out.size
        out.put(0xFFF8, 16)
        out.put(0x7, 4) // block size follows in 16 bits
        out.put(0x0, 4) // sample rate as in the stream info
        out.put(0x0, 4) // mono
        out.put(0x4, 3) // 16 bit
        out.put(0, 1)
        utf8(out, number)
        out.put((n - 1).toLong(), 16)
        out.put(crc8(out.buf, start, out.size).toLong(), 8)

        // the simple predictor that leaves the least
        var best = 0
        var r = residual(x, at, n, 0)
        var least = r.sumOf { abs(it.toLong()) }
        for (order in 1..minOf(4, n - 1)) {
            val c = residual(x, at, n, order)
            val s = c.sumOf { abs(it.toLong()) }
            if (s < least) {
                least = s
                best = order
                r = c
            }
        }
        out.put((8L + best) shl 1, 8)
        for (i in 0 until best) out.put(x[at + i].toLong() and 0xFFFF, 16)
        val parts = if (n == BLOCK) 3 else 0
        out.put(0, 2)
        out.put(parts.toLong(), 4)
        val size = n shr parts
        for (p in 0 until (1 shl parts)) {
            val a = if (p == 0) 0 else p * size - best
            val b = (p + 1) * size - best
            var sum = 0L
            for (i in a until b) sum += (r[i] shl 1) xor (r[i] shr 31)
            var k = 0
            while (k < 14 && ((b - a).toLong() shl (k + 1)) <= sum) k++
            out.put(k.toLong(), 4)
            for (i in a until b) {
                val u = (r[i] shl 1) xor (r[i] shr 31)
                out.unary(u ushr k)
                if (k > 0) out.put((u and ((1 shl k) - 1)).toLong(), k)
            }
        }
        out.align()
        out.put(crc16(out.buf, start, out.size).toLong(), 16)
    }

    private fun residual(x: IntArray, at: Int, n: Int, order: Int) = IntArray(n - order) {
        val i = at + it + order
        when (order) {
            0 -> x[i]
            1 -> x[i] - x[i - 1]
            2 -> x[i] - 2 * x[i - 1] + x[i - 2]
            3 -> x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
            else -> x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
        }
    }

    private fun utf8(out: Bits, v: Int) {
        when {
            v < 0x80 -> out.put(v.toLong(), 8)
            v < 0x800 -> {
                out.put((0xC0 or (v shr 6)).toLong(), 8)
                out.put((0x80 or (v and 0x3F)).toLong(), 8)
            }
            else -> {
                out.put((0xE0 or (v shr 12)).toLong(), 8)
                out.put((0x80 or (v shr 6 and 0x3F)).toLong(), 8)
                out.put((0x80 or (v and 0x3F)).toLong(), 8)
            }
        }
    }

    private val table8 = IntArray(256) { var c = it; repeat(8) { c = if (c and 0x80 != 0) (c shl 1) xor 0x07 else c shl 1 }; c and 0xFF }
    private val table16 = IntArray(256) { var c = it shl 8; repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x8005 else c shl 1 }; c and 0xFFFF }

    private fun crc8(b: ByteArray, from: Int, to: Int): Int {
        var c = 0
        for (i in from until to) c = table8[c xor (b[i].toInt() and 0xFF)]
        return c
    }

    private fun crc16(b: ByteArray, from: Int, to: Int): Int {
        var c = 0
        for (i in from until to) c = ((c shl 8) xor table16[(c shr 8) xor (b[i].toInt() and 0xFF)]) and 0xFFFF
        return c
    }
}
