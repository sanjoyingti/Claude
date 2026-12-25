package com.arin.player.engine

import com.arin.player.data.CloudProvider
import com.arin.player.data.Cue
import com.arin.player.data.Languages
import com.arin.player.data.SavedSubtitles
import com.arin.player.data.SubtitleCache
import com.arin.player.data.UndoStep
import com.arin.player.data.Word
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Audio in which "speech" is a loud tone and a script says what is spoken when. */
private class Scene(val durationMs: Long, val lines: List<Triple<Long, Long, String>>) {
    val pcm = FloatArray((durationMs * SAMPLES_PER_MS).toInt()).also { a ->
        for ((s, e, _) in lines) for (i in (s * 16).toInt() until (e * 16).toInt()) a[i] = 0.2f * sin(2 * PI * 300 * i / 16000).toFloat()
        for (i in a.indices) a[i] += 0.001f * sin(i * 0.7).toFloat()
    }
    val detector = SpeechDetector { p -> FloatArray(p.size / 512) { if (rms(p, it * 512, (it + 1) * 512) > 0.02f) 0.95f else 0.02f } }
}

/** Hears the script, but leaves out some lines the first [misses] times. */
private class Forgetful(val scene: Scene, val skip: Set<String>, val misses: Int, override val id: String = "a") : Transcriber {
    override val label = id
    var calls = 0
    override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult {
        calls++
        val map = SpeechMap(pcm, scene.detector)
        // recognises each line by its length, which is unique in the scene
        val lines = map.spans(0, pcm.durationMs(), 100).mapNotNull { r ->
            val text = scene.lines.minByOrNull { (s, e, _) -> abs((e - s) - (r.last - r.first)) }!!.third
            if (text in skip && calls <= misses) null else Line(r.first, r.last, text, listOf(Word(r.first, r.last, text)))
        }
        return ChunkResult("EN", lines)
    }

    override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? = null
}

private class Host(val list: List<Transcriber>, val tr: List<LineTranslator> = emptyList()) : PipelineHost {
    override fun candidates() = list
    override fun world(): Transcriber? = null
    override fun translators(lang: String) = tr
    override fun limitReached(engineId: String, waitMs: Long) {}
    override fun mainLanguage(): String? = null
    override fun status(text: String) {}
}

class SubtitleLogicTest {
    private val scene = Scene(
        30_000,
        listOf(
            Triple(1000L, 3000L, "One"), Triple(4000L, 4500L, "Yes"), Triple(9000L, 12000L, "Three"),
            Triple(15000L, 16000L, "Four"), Triple(28000L, 29300L, "Last"),
        ),
    )

    private fun run(host: Host) = runBlocking { Pipeline(host, scene.detector, Languages.AUTO).run(scene.pcm, 60_000, 60_000, 90_000) }

    @Test fun skippedSpeechIsFoundAgain() {
        val r = run(Host(listOf(Forgetful(scene, setOf("Yes", "Four"), 1))))
        assertEquals(listOf("One", "Yes", "Three", "Four", "Last"), r.lines.map { it.text })
        r.lines.zip(scene.lines).forEach { (l, s) -> assertTrue("${l.startMs}", abs(l.startMs - 60_000 - s.first) < 150) }
    }

    @Test fun secondEngineHelpsWhenTheFirstNeverHearsIt() {
        val r = run(Host(listOf(Forgetful(scene, setOf("Four"), 99), Forgetful(scene, emptySet(), 0, "b"))))
        assertEquals(5, r.lines.size)
    }

    @Test fun madeUpLinesInSilenceAreDropped() {
        val t = object : Transcriber {
            override val id = "x"
            override val label = "x"
            override suspend fun transcribe(pcm: FloatArray, how: Listen) =
                ChunkResult("EN", listOf(Line(20_700, 22_700, "Thank you."), Line(1_700, 3_700, "One"), Line(5_000, 6_000, "[Music]")))
            override suspend fun audioToEnglish(pcm: FloatArray): ChunkResult? = null
        }
        val texts = run(Host(listOf(t))).lines.map { it.text }
        assertTrue("One" in texts && "Thank you." !in texts && "[Music]" !in texts)
    }

    @Test fun missingTranslationIsNeverShownInTheOriginalLanguage() {
        val t = object : Transcriber by Forgetful(scene, emptySet(), 0) {
            override suspend fun transcribe(pcm: FloatArray, how: Listen) = Forgetful(scene, emptySet(), 0).transcribe(pcm, how).copy(lang = "HI")
        }
        val tr = object : LineTranslator {
            override suspend fun toEnglish(lines: List<String>, language: String) = lines.map { if (it == "Four") "" else "en-$it" }
        }
        val r = run(Host(listOf(t), listOf(tr))).lines
        assertEquals(listOf("en-One", "en-Yes", "en-Three", "Four", "en-Last"), r.map { it.text })
        // it waits for its translation, and is not shown until then
        assertEquals(listOf("Four"), toCues(r, "HI").filter { it.pending }.map { it.text })
    }

    @Test fun wordsMissingFromTheWordListDontLoseTheSentence() {
        fun seg(s: Double, e: Double, t: String) = JSONObject().put("start", s).put("end", e).put("text", t)
        val segs = listOf(seg(0.0, 1.0, " Hello there."), seg(1.0, 2.0, " Lost line."), seg(2.0, 3.0, " Bye now."))
        val words = listOf(Word(0, 400, "Hello"), Word(400, 900, "there."), Word(2000, 2300, "Bye"), Word(2300, 2900, "now."))
        val lines = whisperLines(segs, words, "EN")
        assertEquals(listOf("Hello there.", "Lost line.", "Bye now."), lines.map { it.text })
        assertEquals(2, lines[2].words.size)
    }

    @Test fun shortNeighboursAllStay() {
        val cues = toCues(listOf(Line(0, 200, "A"), Line(100, 300, "B"), Line(5000, 6000, "C")), "EN")
        assertEquals(3, cues.size)
        assertTrue(cues.all { it.endMs - it.startMs >= 600 })
    }

    private fun cue(s: Long, t: String) = Cue(s, s + 1000, t, "EN")

    @Test fun sentenceOnTheBorderAppearsOnce() {
        val s = SubtitleStore(2, null)
        s.commitPiece(0, 0, 60_000, listOf(cue(1000, "a first line"), cue(59_700, "on the border here")), 0)
        s.commitPiece(1, 60_000, 120_000, listOf(cue(59_300, "On the border here."), cue(70_000, "later on")), 0)
        assertEquals(3, s.cues.size)
        // and when only the neighbour heard it, it is still used
        val u = SubtitleStore(2, null)
        u.commitPiece(0, 0, 60_000, listOf(cue(60_100, "only heard by one")), 0)
        u.commitPiece(1, 60_000, 120_000, listOf(cue(70_000, "later on")), 0)
        assertEquals(1, u.cues.count { it.text == "later on" })
    }

    @Test fun deleteRemakeAndUndo() {
        val s = SubtitleStore(1, null)
        s.commitPiece(0, 0, 60_000, listOf(cue(1000, "good"), cue(10_000, "wrong"), cue(20_000, "fine")), 0)
        s.clear(9_000L..12_000L, "again")
        assertEquals(2, s.cues.size)
        s.commitRange(9_000L..12_000L, listOf(cue(10_000, "right")))
        assertEquals(listOf("good", "right", "fine"), s.cues.map { it.text })
        s.commitPiece(0, 0, 60_000, listOf(cue(1000, "good"), cue(10_000, "wrong"), cue(20_000, "fine")), 0, redo = true)
        assertEquals("the automatic pass leaves the user's part alone", listOf("good", "right", "fine"), s.cues.map { it.text })
        assertEquals("again", s.undo()?.label)
        assertEquals(listOf("good", "wrong", "fine"), s.cues.map { it.text })
        assertNull(s.undo())
    }

    @Test fun startOverCanBeUndoneAndLateResultsAreIgnored() {
        val s = SubtitleStore(2, null)
        s.commitPiece(0, 0, 60_000, listOf(cue(1000, "old")), 0)
        s.startOver("all")
        s.commitPiece(1, 60_000, 120_000, listOf(cue(70_000, "too late")), 0)
        assertTrue(s.cues.isEmpty() && s.done.none { it })
        s.undo()
        assertEquals(listOf("old"), s.cues.map { it.text })
        assertEquals(listOf(true, false), s.done.toList())
    }

    @Test fun everythingSurvivesClosingTheApp() {
        val c = SubtitleCache(Files.createTempDirectory("subs").toFile())
        val k = c.key("v", 5)
        val saved = SavedSubtitles(
            setOf(0, 2), listOf(Cue(1, 2, "x", "HI", listOf(Word(1, 2, "x")))), listOf(3L..4L),
            listOf(UndoStep("u", 1, 2, listOf(cue(1, "y")), setOf(1), listOf(5L..6L))),
        )
        c.save(k, saved)
        assertEquals(saved, c.load(k))
    }

    @Test fun resamplingKeepsSpeechAndRemovesHiss() {
        fun tone(hz: Int) = FloatArray(48000) { sin(2 * PI * hz * it / 48000).toFloat() }
        assertEquals(0.707f, rms(resample(tone(1000), 48000, 16000), 1000, 15000), 0.02f)
        assertTrue(rms(resample(tone(12000), 48000, 16000), 1000, 15000) < 0.01f)
        assertEquals(16000, resample(FloatArray(44100), 44100, 16000).size)
    }

    @Test fun nativeOutputIsRead() {
        val r = parseWhisper("en\nS\t0\t2000\t0.01\t-0.2\t Hello big world.\nT\t100\t Hello\nT\t700\t big\nT\t1200\t wor\nT\t1300\tld.\n", false)
        assertEquals("EN", r.lang)
        assertEquals("Hello big world.", r.lines.single().text)
        assertEquals(listOf(100L, 700L, 1200L), r.lines.single().words.map { it.startMs })
    }

    @Test fun bunchedWordsAreSharedOut() {
        val w = listOf("Ask", "what", "you", "can", "do").map { Word(1000, 1080, it) } + Word(5000, 5300, "now.")
        assertTrue(LineBuilder.bunched(w))
        val s = LineBuilder.spread(w)
        assertEquals(w.map { it.text }, s.map { it.text })
        assertTrue(!LineBuilder.bunched(s) && s[4].endMs in 2000..5000 && s[5].startMs == 5000L)
    }

    @Test fun usedUpLimitIsReportedAtOnce() = runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(429).setHeader("retry-after", "37"))
        server.start()
        val t = System.nanoTime()
        val e = runCatching { postWithRetry(server.url("/x").toString(), "k", okhttp3.FormBody.Builder().build()) }.exceptionOrNull() as CloudException
        assertEquals(37_000L, e.waitMs)
        assertTrue(System.nanoTime() - t < 3_000_000_000L)
        server.shutdown()
    }

    @Test fun otherEngineGoesOnWhenALimitIsUsedUp() {
        val full = object : Transcriber by Forgetful(scene, emptySet(), 0) {
            override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult = throw CloudException(429, "Free limit reached", 600_000)
        }
        assertEquals(5, run(Host(listOf(full, Forgetful(scene, emptySet(), 0, "b")))).lines.size)
    }

    /** A pretend Groq whose main models are used up. */
    @Test fun groqGoesOnWithItsSecondModels() {
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val before = http
        http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val body = okio.Buffer().also { chain.request().body!!.writeTo(it) }.readString(Charsets.ISO_8859_1)
            val model = listOf("whisper-large-v3-turbo", "whisper-large-v3", "gpt-oss-120b", "gpt-oss-20b").first { it in body }
            asked += model
            val used = model == "whisper-large-v3" || model == "gpt-oss-120b"
            val text = if ("oss" in model) {
                val en = JSONArray(listOf("Good morning.", "Thanks a lot."))
                JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", JSONObject().put("en", en).toString())))).toString()
            } else {
                fun seg(s: Double, e: Double, t: String) = JSONObject().put("start", s).put("end", e).put("text", t).put("avg_logprob", -0.2)
                fun word(s: Double, e: Double, t: String) = JSONObject().put("start", s).put("end", e).put("word", t)
                JSONObject().put("language", "Hindi")
                    .put("segments", JSONArray().put(seg(0.7, 2.7, "namaste sab")).put(seg(4.5, 6.5, "bahut dhanyavaad")))
                    .put("words", JSONArray().put(word(0.8, 1.5, "namaste")).put(word(1.6, 2.7, "sab")).put(word(4.6, 5.3, "bahut")).put(word(5.4, 6.5, "dhanyavaad"))).toString()
            }
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(if (used) 429 else 200).message("x").header("retry-after", "900")
                .body(okhttp3.ResponseBody.create(null, if (used) "{}" else text)).build()
        }.build()
        try {
            val two = Scene(100_000, listOf(Triple(20_000L, 22_000L, "a"), Triple(80_000L, 82_000L, "b")))
            val host = Host(listOf(CloudTranscriber(CloudProvider.GROQ, "k")), listOf(ChatTranslator(CloudProvider.GROQ, "k")))
            val t = System.nanoTime()
            val r = runBlocking { Pipeline(host, two.detector, Languages.AUTO).run(two.pcm, 0, 0, 100_000) }
            assertTrue("no waiting", System.nanoTime() - t < 5_000_000_000L)
            assertEquals(listOf("Good morning.", "Thanks a lot."), r.lines.map { it.text })
            // the minute of silence was cut out, the times are still those of the video
            assertTrue("${r.lines.map { it.startMs }}", abs(r.lines[0].startMs - 20_000) < 700 && abs(r.lines[1].startMs - 80_000) < 700)
            assertEquals(1, asked.count { it == "whisper-large-v3" })
            assertTrue("few requests: $asked", asked.size <= 5)
        } finally {
            http = before
        }
    }

    @Test fun busyTranslatorDoesNotMeanListeningAgain() = runBlocking {
        val ear = Forgetful(scene, emptySet(), 0)
        val t = object : Transcriber by ear {
            override suspend fun transcribe(pcm: FloatArray, how: Listen) = ear.transcribe(pcm, how).copy(lang = "HI")
        }
        var busy = true
        val tr = object : LineTranslator {
            override suspend fun toEnglish(lines: List<String>, language: String) = if (busy) throw CloudException(429, "x") else lines.map { "en-$it" }
        }
        val p = Pipeline(Host(listOf(t), listOf(tr)), scene.detector, Languages.AUTO)
        val first = p.run(scene.pcm, 0, 0, 30_000).lines
        assertTrue(first.all { it.lang == "?HI" })
        val calls = ear.calls
        busy = false
        val again = p.toEnglish(first, first.indices.toList(), "HI")
        assertEquals("en-One", again.lines.first().text)
        assertTrue(again.missing.isEmpty())
        assertEquals(calls, ear.calls)
    }

    @Test fun originalLettersAreNeverShown() {
        val s = SubtitleStore(1, SavedSubtitles(setOf(0), listOf(Cue(1000, 2000, "助けて", "JA"), Cue(3000, 4000, "Help", "JA"), Cue(5000, 6000, "[speaking Japanese]", "JA"))))
        assertEquals(listOf("Help"), s.cues.filter { !it.pending }.map { it.text })
        assertTrue("the piece with the empty line is made again", !s.done[0])
        val waiting = s.cues.single { it.pending }
        assertEquals("?JA", waiting.lang)
        s.replace(listOf(waiting), listOf(waiting.copy(text = "Help me", lang = "JA")))
        assertEquals(listOf("Help me", "Help"), s.cues.map { it.text })
    }

    @Test fun japaneseModelWritesAndTheOtherOneFillsIn() = runBlocking {
        fun chars(t: String) = Tokens("<|ja|>", t, Array(t.length) { t[it].toString() }, FloatArray(t.length) { it * 0.1f })
        var m = 0
        var n = 0
        val f = FastTranscriber(null, HashSet(), { chars(listOf("これわてすと", "ちゃんときこえてる")[m++]) }, { if (n++ == 0) chars("これはテスト") else chars("") })
        val r = f.transcribe(FloatArray(16 * 8000), Listen(null, 0, listOf(500L..2500L, 5000L..7000L)))
        assertEquals(listOf("これはテスト", "ちゃんときこえてる"), r.lines.map { it.text })
    }

    @Test fun theSameWordsTwiceAreBothKept() {
        val twice = Scene(20_000, listOf(Triple(3000L, 4000L, "Stop"), Triple(5200L, 6200L, "Stop")))
        val ear = object : Transcriber by Forgetful(twice, emptySet(), 0, "fast") {
            override val mixed = true
            var n = 0
            override suspend fun transcribe(pcm: FloatArray, how: Listen): ChunkResult {
                val r = Forgetful(twice, emptySet(), 0).transcribe(pcm, how)
                return if (n++ == 0) r.copy(lines = r.lines.take(1)) else r
            }
        }
        val r = runBlocking { Pipeline(Host(listOf(ear)), twice.detector, Languages.AUTO).run(twice.pcm, 0, 0, 20_000) }
        assertEquals(2, r.lines.size)
    }

    @Test fun flacHasTheRightFrame() {
        val f = Flac.encode(scene.pcm)
        assertEquals("fLaC", String(f, 0, 4))
        assertTrue(f.size < scene.pcm.size * 2)
        System.getenv("FLAC_OUT")?.let { java.io.File(it).writeBytes(f); java.io.File("$it.wav").writeBytes(Wav.encode(scene.pcm)) }
    }

    @Test fun wholeSentencesAreTranslatedAndStayWithTheVoice() {
        val lines = listOf(Line(1000, 3000, "私は昨日"), Line(3300, 5000, "学校へ行きました。"), Line(9000, 10_000, "はい。"))
        assertEquals(listOf(0..1, 2..2), English.sentences(lines, true))
        val short = English.place("I went to school yesterday.", lines.take(2)).single()
        assertEquals(1000L to 5000L, short.startMs to short.endMs)
        val long = English.place("Yesterday I went to the school on the other side of the river because my friend asked me to.", lines.take(2))
        assertEquals(2, long.size)
        assertEquals(listOf(1000L, 3300L), long.map { it.startMs })
        assertEquals(5000L, long.last().endMs)
        assertNull(English.accept("学校へ行きました"))
        assertEquals("I went to school", English.accept("I went to 学 school"))
    }

    @Test fun fastEngineNeverWaitsForTheSlowOne() {
        val fast = object : Transcriber by Forgetful(scene, setOf("Four"), 99, "fast") {
            override val mixed = true
        }
        val slow = Forgetful(scene, emptySet(), 0, "local")
        assertEquals(4, run(Host(listOf(fast, slow))).lines.size)
        assertEquals(0, slow.calls)
    }

    @Test fun fastEngineWordsKeepTheirSpaces() {
        fun text(lang: String, vararg t: String) =
            LineBuilder.fromWords(FastTranscriber.words(Array(t.size) { t[it] }, FloatArray(t.size) { it * 0.3f }, lang, 9000), lang).joinToString("|") { it.text }
        assertEquals("And so my fellow", text("JA", "And", " so", " my", " fel", "low"))
        assertEquals("presented with 50 pieces.", text("EN", " presented", " with", "50", " pieces", "."))
        assertEquals("学校へ。", text("JA", "学", "校", "へ", "。"))
    }

    @Test fun soundsAreNamedAtTheRightMoment() {
        val pcm = FloatArray(16 * 30_000)
        fun noise(from: Int, to: Int) { for (i in from * 16 until to * 16) pcm[i] = if (i % 3 == 0) 0.3f else -0.2f }
        noise(10_300, 10_900)
        noise(18_000, 22_000)
        val kinds = SoundCaptions.readKinds("14\tscream\t0.14")
        val r = SoundCaptions(kinds, { p -> if (rms(p) > 0.01f) listOf(14 to 0.6f, 0 to 0.9f) else emptyList() }, { p -> FloatArray(p.size / 512) }).find(pcm)
        assertEquals(listOf("Ahhh!", "Ahhhhhhhhhh!"), r.map { it.text })
        assertTrue("$r", abs(r[0].startMs - 10_300) <= 100 && abs(r[1].startMs - 18_000) <= 100 && abs(r[1].endMs - 22_000) < 1200)
    }

    @Test fun otherSoundsAreLeftOut() {
        val pcm = FloatArray(16 * 10_000) { if (it in 48_000..80_000) (if (it % 3 == 0) 0.3f else -0.2f) else 0f }
        val kinds = SoundCaptions.readKinds("14\tscream\t0.14")
        fun find(vararg tags: Pair<Int, Float>) = SoundCaptions(kinds, { p -> if (rms(p) > 0.01f) tags.toList() else emptyList() }, null).find(pcm)
        assertTrue(find(75 to 0.9f).isEmpty())
        assertTrue("a dog that sounds a bit like a scream", find(75 to 0.6f, 14 to 0.2f).isEmpty())
        assertEquals(1, find(137 to 0.6f, 14 to 0.3f).size)
    }

    @Test fun voicesAreWrittenAsTheySound() {
        assertEquals("Ahhhhh...", Voices.spoken("ああ…", 1000))
        assertEquals("Ahhhhhhh!", Voices.spoken("ああああー！", 1700))
        assertEquals("Ah, ah, ah...", Voices.spoken("あ、あ、あっ。", 1500))
        assertEquals("Hahaha!", Voices.spoken("はははっ！", 1100))
        assertEquals("Ohh...", Voices.spoken("Oh.", 400))
        for (word in listOf("うん", "ええ", "はい", "いい", "いや", "は", "あの", "I", "a", "Okay.", "home")) assertNull(word, Voices.spoken(word, 800))
    }

    @Test fun wordsWinOverTheSameSound() {
        val s = SubtitleStore(1, null)
        s.commitSounds(0, 0, 60_000, listOf(Cue(5000, 6500, "Ahhhhh!", Cue.VOICE), Cue(20_000, 21_000, "Hahaha!", Cue.VOICE)), 0)
        s.commitPiece(0, 0, 60_000, listOf(cue(5000, "Help me!").copy(endMs = 6500)), 0)
        assertEquals(listOf("Help me!", "Hahaha!"), s.cues.map { it.text })
    }

    @Test fun soundsStayBesideTheWords() {
        val s = SubtitleStore(1, null)
        s.commitSounds(0, 0, 60_000, listOf(Cue(12_000, 14_000, "Ahhhhh!", Cue.VOICE)), 0)
        s.commitPiece(0, 0, 60_000, listOf(cue(5200, "who is there"), cue(20_000, "me")), 0)
        assertEquals(3, s.cues.size)
        s.clear(4000L..15_000L, "x")
        s.commitSounds(0, 0, 60_000, listOf(Cue(12_000, 14_000, "Ahhhhh!", Cue.VOICE)), 0)
        assertEquals("a part the user emptied stays empty", listOf("me"), s.cues.map { it.text })
    }

    @Test fun typedTimesAreRead() {
        assertEquals(98_000L, com.arin.player.ui.TypedTime("", "1", "38").ms)
        assertEquals(3_723_500L, com.arin.player.ui.TypedTime("1", "2", "3,5").ms)
        assertEquals(5_000L, com.arin.player.ui.TypedTime("", "", "5.").ms)
        assertEquals(0L, com.arin.player.ui.TypedTime("", "", "").ms)
        assertEquals(com.arin.player.ui.TypedTime("1", "02", "03.5"), com.arin.player.ui.TypedTime.of(3_723_540, true))
        assertEquals(com.arin.player.ui.TypedTime("", "2", "09.0"), com.arin.player.ui.TypedTime.of(129_000, false))
        assertNull(com.arin.player.ui.rangeProblem(98_000, 113_000, 150_000))
        assertNotNull(com.arin.player.ui.rangeProblem(98_000, 90_000, 150_000))
        assertNotNull(com.arin.player.ui.rangeProblem(98_000, 200_000, 150_000))
        assertNotNull(com.arin.player.ui.rangeProblem(160_000, 170_000, 150_000))
    }

    @Test fun cloudSpeaksWhisperAndChat() = runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        val body = JSONObject().put("ok", true).toString()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(500))
        server.enqueue(okhttp3.mockwebserver.MockResponse().setBody(body))
        server.start()
        val sent = okhttp3.FormBody.Builder().add("a", "b").build()
        assertEquals(body, postWithRetry(server.url("/x").toString(), "key", sent))
        assertEquals("Bearer key", server.takeRequest().getHeader("Authorization"))
        assertNotNull(CloudProvider.GROQ.transcribeUrl)
        assertEquals(1, JSONArray(listOf("a")).length())
        server.shutdown()
    }
}
