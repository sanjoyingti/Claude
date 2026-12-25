package com.arin.player.engine

import android.content.Context
import com.k2fsa.sherpa.onnx.AudioTagging
import com.k2fsa.sherpa.onnx.AudioTaggingConfig
import com.k2fsa.sherpa.onnx.AudioTaggingModelConfig

/** Recognises what a short piece of audio sounds like: type of sound to how sure (0..1). */
fun interface SoundTagger {
    fun tag(pcm: FloatArray): List<Pair<Int, Float>>
}

data class SoundKind(val voice: String, val sure: Float)

/**
 * Finds voices without words (a scream, a laugh, a moan) and writes them as they sound: "Ahhhhh!". Animals, music,
 * doors and all other sounds are left out.
 */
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
                val tags = tagger.tag(pcm.slice(t, t + WINDOW))
                val best = HashMap<String, Pair<SoundKind, Float>>()
                for ((type, p) in tags) {
                    val k = kinds[type] ?: continue
                    // several names for one thing (crying, a baby crying) make it surer
                    best[k.voice] = k to (best[k.voice]?.second ?: 0f) + p
                }
                // a barking dog also sounds a little like a shout: what the model is surer of counts
                val other = tags.filter { (type, _) -> type in OTHERS }.maxOfOrNull { it.second } ?: 0f
                fun need(k: SoundKind) = if (!map.exact || speech < 0.12f) k.sure else maxOf(k.sure * 1.7f, 0.25f)
                best.values.filter { (k, p) -> p >= need(k) && (p >= 0.4f || p > other) }
                    .maxByOrNull { (k, p) -> p / need(k) }?.let { heard += it.first to t }
            }
            t += STEP
        }
        return heard.groupBy { it.first.voice }.flatMap { (_, l) -> lines(l.first().first, l.map { it.second }, levels, end) }.sortedBy { it.startMs }
    }

    /**
     * Speech engines turn a bark or a laugh into a small word like "Yeah". True when somebody really says something
     * in [clip]; for a [cry] ("Ahh") any human voice will do.
     */
    fun isSaid(clip: FloatArray, cry: Boolean): Boolean {
        val tags = tagger.tag(levelled(clip))
        val speech = tags.filter { it.first in SPEECH }.maxOfOrNull { it.second } ?: 0f
        val voice = tags.filter { it.first in kinds }.sumOf { it.second.toDouble() }.toFloat()
        val other = tags.filter { it.first in OTHERS }.maxOfOrNull { it.second } ?: 0f
        return if (cry) maxOf(speech, voice) >= other else speech >= 0.1f || (speech * 2 >= other && speech * 2 >= voice)
    }

    private fun lines(k: SoundKind, times: List<Long>, levels: FloatArray, end: Long): List<Line> {
        val runs = ArrayList<LongRange>()
        for (t in times) {
            val r = runs.lastOrNull()
            if (r != null && t - r.last <= 2 * STEP) runs[runs.size - 1] = r.first..t else runs += t..t
        }
        return runs.mapNotNull { r ->
            // the sound is inside every window that heard it
            val from = if (r.first == r.last) r.first else r.first + STEP
            val a = onset(levels, maxOf(0, from - 500), minOf(end, from + if (r.first == r.last) WINDOW else STEP))
            val b = fade(levels, a, minOf(end, if (r.first == r.last) a + WINDOW else r.last + STEP + 800))
            Voices.text(k.voice, b - a)?.let { Line(a, b, it) }
        }
    }

    /** The moment from which on it stays quiet. */
    private fun fade(levels: FloatArray, from: Long, to: Long): Long {
        val a = (from / 20).toInt()
        val b = minOf((to / 20).toInt(), levels.size)
        var top = 0f
        for (i in a until b) top = maxOf(top, levels[i])
        var last = a
        for (i in a until b) if (levels[i] > top * 0.2f) last = i
        return maxOf(from + 300, (last + 1) * 20L)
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

        /** Speech in all its forms, whispering and singing. */
        private val SPEECH = (0..7).toSet() + 15 + (27..36)

        /** Hands, animals, things and machines; not music, which often plays under a voice. */
        private val OTHERS = (51..136).toSet() + (283..499).toSet() - setOf(58, 59)

        fun readKinds(text: String): Map<Int, SoundKind> = text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.associate {
            val p = it.trim().split('\t')
            p[0].toInt() to SoundKind(p[1], p[2].toFloat())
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
