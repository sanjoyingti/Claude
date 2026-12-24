package com.arin.player.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** All speech models want 16 kHz mono. */
const val SAMPLE_RATE = 16000
const val SAMPLES_PER_MS = SAMPLE_RATE / 1000

fun FloatArray.durationMs(): Long = size.toLong() / SAMPLES_PER_MS

/** Samples between two times (ms from the start of this array); parts outside the array are silence. */
fun FloatArray.slice(fromMs: Long, toMs: Long): FloatArray {
    val from = (fromMs * SAMPLES_PER_MS).toInt()
    val out = FloatArray(((toMs - fromMs) * SAMPLES_PER_MS).toInt().coerceAtLeast(0))
    val a = maxOf(from, 0)
    val b = minOf(from + out.size, size)
    if (b > a) copyInto(out, a - from, a, b)
    return out
}

fun FloatArray.padded(ms: Int): FloatArray {
    val n = ms * SAMPLES_PER_MS
    return FloatArray(size + 2 * n).also { copyInto(it, n) }
}

fun rms(x: FloatArray, from: Int = 0, to: Int = x.size): Float {
    if (to <= from) return 0f
    var sum = 0.0
    for (i in from until to) sum += x[i].toDouble() * x[i]
    return sqrt(sum / (to - from)).toFloat()
}

/** Loudness of every 20 ms. */
fun frameLevels(pcm: FloatArray, frame: Int = 20 * SAMPLES_PER_MS): FloatArray =
    FloatArray(pcm.size / frame) { rms(pcm, it * frame, (it + 1) * frame) }

private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

/** Clean sample-rate change (windowed sinc), so high notes don't fold back into the speech range. */
fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
    if (from == to || x.isEmpty()) return x
    val g = gcd(from, to)
    val up = to / g
    val down = from / g
    val cutoff = minOf(1.0, to.toDouble() / from) * 0.95
    val half = ceil(12 / cutoff).toInt()
    val taps = 2 * half
    // one filter per output phase
    val table = Array(up) { phase ->
        val center = phase.toDouble() / up
        val h = DoubleArray(taps) { k ->
            val t = (k - half + 1) - center
            val w = if (abs(t) >= half) 0.0 else 0.5 + 0.5 * cos(PI * t / half)
            val s = if (abs(t) < 1e-9) cutoff else sin(PI * cutoff * t) / (PI * t)
            s * w
        }
        val sum = h.sum()
        FloatArray(taps) { (h[it] / sum).toFloat() }
    }
    val n = (x.size.toLong() * up / down).toInt()
    val out = FloatArray(n)
    for (i in 0 until n) {
        val pos = i.toLong() * down
        val base = (pos / up).toInt() - half + 1
        val h = table[(pos % up).toInt()]
        var acc = 0f
        val k0 = maxOf(0, -base)
        val k1 = minOf(taps, x.size - base)
        for (k in k0 until k1) acc += h[k] * x[base + k]
        out[i] = acc
    }
    return out
}

/**
 * Turns quiet moments up so whispered or distant speech is heard too, also right after loud scenes. Normal audio and
 * plain background noise are left alone.
 */
fun levelled(pcm: FloatArray): FloatArray {
    val levels = frameLevels(pcm)
    if (levels.isEmpty()) return pcm
    val noise = levels.sortedArray()[(levels.size * 0.15).toInt()]
    // one value for every 100 ms: the loudest moment within a second around it decides
    val step = 5
    val around = 50
    val nodes = levels.size / step + 2
    val raw = FloatArray(nodes) { n ->
        var top = 0f
        for (k in maxOf(0, n * step - around)..minOf(levels.size - 1, n * step + around)) top = maxOf(top, levels[k])
        if (top >= 0.05f || top < 0.0006f || top < 3 * noise) 1f else minOf(0.08f / top, 30f)
    }
    if (raw.all { it == 1f }) return pcm
    val smooth = FloatArray(nodes) { n ->
        var s = 0f
        for (k in -3..3) s += raw[(n + k).coerceIn(0, nodes - 1)]
        s / 7
    }
    val span = step * 20 * SAMPLES_PER_MS
    return FloatArray(pcm.size) {
        val n = (it / span).coerceAtMost(nodes - 2)
        val f = (it - n * span).toFloat() / span
        (pcm[it] * (smooth[n] + (smooth[n + 1] - smooth[n]) * f.coerceAtMost(1f))).coerceIn(-1f, 1f)
    }
}

object Wav {
    fun encode(pcm: FloatArray, rate: Int = SAMPLE_RATE): ByteArray {
        val bytes = pcm.size * 2
        val b = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(bytes)
        for (s in pcm) b.putShort((s.coerceIn(-1f, 1f) * 32767).toInt().toShort())
        return b.array()
    }
}
