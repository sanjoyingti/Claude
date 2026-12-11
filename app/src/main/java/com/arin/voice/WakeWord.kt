package com.arin.voice

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * "Hey Arin" (owner's request, 2026-12-09): the owner's OWN wake word, heard entirely on the phone. A small English
 * speech-to-text model (kroko, Apache-2.0, ~57 MB, downloaded once) listens; when what it hears matches the wake phrase
 * — allowing for how names get written ("Arin" heard as "Aaron" or "Erin") — Arin wakes, and whatever was said after the
 * phrase ("Hey Arin, set an alarm for 6") goes straight to voice mode, so nothing has to be repeated.
 * Tested on spoken audio: wakes on "hey Arin" / "hi Arin" in different voices; not on "hey Karen", "hey, I ran", "hey there".
 */
object WakeWord {
    const val DEFAULT = "Hey Arin"
    private const val NAME = "sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06"
    private const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$NAME.tar.bz2"

    var status by mutableStateOf("")
        private set
    @Volatile var downloading = false
        private set

    private fun root(ctx: Context) = File(ctx.filesDir, "wake-asr")
    private fun dir(ctx: Context) = File(root(ctx), NAME)
    fun ready(ctx: Context) = File(dir(ctx), ".ready").exists()

    /** Downloads the listening model once (call on a background thread). */
    fun download(ctx: Context) {
        if (ready(ctx) || downloading) return
        downloading = true
        try {
            val root = root(ctx).apply { mkdirs() }
            val tmp = File(root, "$NAME.tar.bz2.part")
            status = "Downloading the wake-word listener…"
            val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
            http.newCall(Request.Builder().url(URL).build()).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}")
                val body = r.body ?: throw IllegalStateException("empty download")
                val total = body.contentLength()
                var done = 0L
                tmp.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var last = -1
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            if (total > 0) { val pct = (done * 100 / total).toInt(); if (pct != last) { last = pct; status = "Downloading the wake-word listener… $pct%" } }
                        }
                    }
                }
            }
            status = "Unpacking the wake-word listener…"
            dir(ctx).deleteRecursively()
            val rootPath = root.canonicalPath + File.separator
            TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(tmp.inputStream(), 256 * 1024))).use { tar ->
                while (true) {
                    val e = tar.nextEntry ?: break
                    val f = File(root, e.name)
                    if (!f.canonicalPath.startsWith(rootPath) || e.name.contains("test_wavs")) continue
                    if (e.isDirectory) { f.mkdirs(); continue }
                    f.parentFile?.mkdirs(); f.outputStream().use { tar.copyTo(it) }
                }
            }
            tmp.delete()
            if (!File(dir(ctx), "encoder.onnx").exists()) throw IllegalStateException("files missing")
            File(dir(ctx), ".ready").writeText("ok")
            status = ""
        } catch (e: Exception) {
            status = "Wake-word download failed (${e.message ?: "network"}). It retries by itself."
            throw e
        } finally {
            downloading = false
        }
    }

    /** The listener (null until the model is on the phone). */
    fun recognizer(ctx: Context): OnlineRecognizer? {
        if (!ready(ctx)) return null
        val d = dir(ctx).absolutePath
        val model = OnlineModelConfig().apply {
            transducer = OnlineTransducerModelConfig().apply { encoder = "$d/encoder.onnx"; decoder = "$d/decoder.onnx"; joiner = "$d/joiner.onnx" }
            tokens = "$d/tokens.txt"
            numThreads = 1
            provider = "cpu"
            debug = false
        }
        val cfg = OnlineRecognizerConfig().apply {
            featConfig = FeatureConfig().apply { sampleRate = 16000; featureDim = 80 }
            modelConfig = model
            enableEndpoint = true
            // A pause of ~0.8 s after speaking ends the sentence (the command after the wake phrase).
            endpointConfig = EndpointConfig().apply {
                rule1 = EndpointRule(false, 2.4f, 0f)
                rule2 = EndpointRule(true, 0.8f, 0f)
                rule3 = EndpointRule(false, 0f, 15f)
            }
            decodingMethod = "greedy_search"
        }
        return OnlineRecognizer(null, cfg)
    }

    // ---------------------------------------------------------------- matching the phrase

    private val vowels = setOf('a', 'e', 'i', 'o', 'u')
    private val soundMap = mapOf('c' to 'k', 'q' to 'k', 'x' to 'k', 'z' to 's', 'v' to 'f', 'd' to 't', 'b' to 'p')

    /** A rough "how it sounds" key: Arin, Aaron, Erin → "arn"; Hey, Hi, Hay → "h". */
    private fun key(word: String): String {
        val w = word.replace("ph", "f")
        if (w.isEmpty()) return ""
        val sb = StringBuilder().append(if (w[0] in vowels) 'a' else w[0])
        for (ch in w.drop(1)) {
            if (ch in vowels || ch == 'h' || ch == 'w' || ch == 'y') continue
            val c = soundMap[ch] ?: ch
            if (sb.last() != c) sb.append(c)
        }
        return sb.toString()
    }

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
        }
        return d[b.length]
    }

    private fun sameWord(heard: String, wanted: String) = key(heard) == key(wanted) || lev(heard, wanted) <= (if (wanted.length >= 5) 1 else 0)

    fun words(text: String): List<String> = text.lowercase().replace(Regex("[^a-z ]"), " ").split(' ').filter { it.isNotEmpty() }

    /** Where the wake phrase ends in [text] (word index after it), or null if it isn't there. */
    fun find(phrase: String, text: String): Int? {
        val p = words(phrase); val t = words(text)
        if (p.isEmpty()) return null
        val joined = p.joinToString("")
        for (i in t.indices) {
            if (i + p.size <= t.size && p.indices.all { k -> sameWord(t[i + k], p[k]) }) return i + p.size
            for (span in 1..3) if (i + span <= t.size && joined.length >= 6 && lev(t.subList(i, i + span).joinToString(""), joined) <= 1) return i + span
        }
        return null
    }

    /** What was said after the wake phrase ("set an alarm for six"), or "". */
    fun after(phrase: String, text: String): String = find(phrase, text)?.let { words(text).drop(it).joinToString(" ") }.orEmpty()

    fun problem(phrase: String): String? {
        val w = words(phrase)
        if (w.isEmpty()) return "Type a wake word in English letters, like \"Hey Arin\"."
        if (w.joinToString("").length < 4) return "Use a longer wake word (two words work best, like \"Hey Arin\")."
        return null
    }
}
