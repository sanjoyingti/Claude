package com.arin.player.engine

import android.content.Context
import com.k2fsa.sherpa.onnx.AudioTagging
import com.k2fsa.sherpa.onnx.AudioTaggingConfig
import com.k2fsa.sherpa.onnx.AudioTaggingModelConfig

/** Recognises what a short piece of audio sounds like: type of sound to how sure (0..1). */
fun interface SoundTagger {
    fun tag(pcm: FloatArray): List<Pair<Int, Float>>
}

/** [goesOn]: music, rain, an engine: shown for a moment when it starts, not all the time. */
data class SoundKind(val caption: String, val sure: Float, val goesOn: Boolean)

/** Finds everything that isn't speech and names it in English: [screaming], [door slams], [music]. */
class SoundCaptions(private val kinds: Map<Int, SoundKind>, private val tagger: SoundTagger, private val detector: SpeechDetector?) {

    /** Lines with times from the start of [raw]. */
    fun find(raw: FloatArray): List<Line> {
        val pcm = levelled(raw)
        val levels = frameLevels(pcm)
        val real = frameLevels(raw)
        val floor = real.sortedArray().let { if (it.isEmpty()) 0f else it[(it.size * 0.1).toInt()] }
        val end = pcm.durationMs()
        if (levels.isEmpty() || end < 400) return emptyList()
        val map = SpeechMap(pcm, detector)
        val heard = ArrayList<Pair<SoundKind, Long>>()
        var t = 0L
        while (t == 0L || t + WINDOW - STEP < end) {
            val a = (t / 20).toInt()
            val b = minOf(levels.size, a + (WINDOW / 20).toInt())
            var top = 0f
            for (i in a until b) top = maxOf(top, real[i])
            if (top > 0.02f || (top > 0.002f && top > 2.5f * floor)) {
                val speech = map.speechShare(t, minOf(t + WINDOW, end))
                val best = HashMap<SoundKind, Float>()
                for ((type, p) in tagger.tag(pcm.slice(t, t + WINDOW))) {
                    val k = kinds[type] ?: continue
                    val same = best.keys.firstOrNull { it.caption == k.caption } ?: k
                    best[same] = maxOf(best[same] ?: 0f, p)
                }
                fun need(k: SoundKind) = when {
                    !map.exact || speech < 0.12f -> k.sure
                    k.sure < 0.15f -> 0.25f // a voice, but no words
                    else -> maxOf(k.sure * 1.7f, 0.4f)
                }
                val sure = best.filter { (k, p) -> p >= need(k) }.entries.sortedByDescending { it.value / need(it.key) }.let { l -> l.filterIndexed { n, e -> n == 0 || (n == 1 && e.value >= 0.35f) } }.map { it.key }
                // a clear sound without a voice gets the most likely name, even when the model is less sure
                val chosen = sure.ifEmpty {
                    if (speech > 0.1f || top < 0.02f) emptyList()
                    else listOfNotNull(best.maxByOrNull { it.value / it.key.sure }?.takeIf { it.value >= it.key.sure * 0.5f }?.key)
                }
                chosen.forEach { heard += it to t }
            }
            t += STEP
        }
        return heard.groupBy { it.first.caption }.flatMap { (_, l) -> lines(l.first().first, l.map { it.second }, levels, end) }.sortedBy { it.startMs }
    }

    private fun lines(k: SoundKind, times: List<Long>, levels: FloatArray, end: Long): List<Line> {
        val runs = ArrayList<LongRange>()
        for (t in times) {
            val r = runs.lastOrNull()
            if (r != null && t - r.last <= 2 * STEP) runs[runs.size - 1] = r.first..t else runs += t..t
        }
        val out = ArrayList<Line>()
        var goneSince = Long.MIN_VALUE / 2
        for (r in runs) {
            // the sound is inside every window that heard it
            val from = if (r.first == r.last) r.first else r.first + STEP
            val a = onset(levels, maxOf(0, from - 500), minOf(end, from + if (r.first == r.last) WINDOW else STEP))
            val b = maxOf(a + 900, minOf(end, if (r.first == r.last) a + 1200 else r.last + STEP + 300))
            if (k.goesOn) {
                if (a - goneSince > QUIET_AGAIN) out += Line(a, minOf(b, a + SHOW_MS), "[${k.caption}]")
                goneSince = b
            } else {
                out += Line(a, b, "[${k.caption}]")
            }
        }
        return out
    }

    /** The moment in which it gets louder most suddenly. */
    private fun onset(levels: FloatArray, from: Long, to: Long): Long {
        val a = (from / 20).toInt()
        val b = minOf((to / 20).toInt(), levels.size)
        var best = a
        var most = 0f
        for (i in a until b) {
            var before = 0f
            var after = 0f
            for (k in 1..5) before += levels.getOrElse(i - k) { 0f }
            for (k in 0..4) after += levels.getOrElse(i + k) { 0f }
            if (after - before > most * 1.05f) {
                most = after - before
                best = i
            }
        }
        return best * 20L
    }

    companion object {
        private const val WINDOW = 2000L
        private const val STEP = 1000L
        private const val SHOW_MS = 4000L
        private const val QUIET_AGAIN = 15_000L

        fun readKinds(text: String): Map<Int, SoundKind> = text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.associate {
            val p = it.trim().split('\t')
            p[0].toInt() to SoundKind(p[1], p[2].toFloat(), p[3] == "c")
        }
    }
}

/** The small sound model inside the app (CED, 527 types of sound). */
class SoundModel(context: Context) : SoundTagger {
    private val assets = context.applicationContext.assets
    private var model: AudioTagging? = null

    @Synchronized
    override fun tag(pcm: FloatArray): List<Pair<Int, Float>> {
        val m = model ?: AudioTagging(
            assets,
            AudioTaggingConfig(AudioTaggingModelConfig(ced = "sounds.int8.onnx", numThreads = 1), "sound_labels.csv", 20),
        ).also { model = it }
        val s = m.createStream()
        try {
            s.acceptWaveform(pcm, SAMPLE_RATE)
            return m.compute(s, 20).map { it.index to it.prob }
        } finally {
            s.release()
        }
    }

    @Synchronized
    fun release() {
        runCatching { model?.release() }
        model = null
    }
}
