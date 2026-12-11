package com.arin

import com.arin.voice.EdgeVoiceProcessor
import com.arin.voice.ExpressiveSpeech
import com.arin.voice.NeuralVoice
import com.arin.voice.SilentAudioCapture
import com.arin.voice.VoiceController
import com.arin.voice.VoiceMood
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePipelineTest {

    @Test
    fun parsesExplicitMoodAndPauseTagsCleanly() {
        val raw = "[thoughtful] Wait a moment, [pause] let me think about that!"
        val utt = ExpressiveSpeech.parse(raw, expressive = true)
        assertEquals(VoiceMood.Thoughtful, utt.mood)
        assertFalse(utt.spokenText.contains("[thoughtful]"))
        assertFalse(utt.spokenText.contains("[pause]"))
        assertFalse(utt.displayText.contains("[thoughtful]"))
        assertFalse(utt.displayText.contains("[pause]"))
        assertTrue(utt.segments.size >= 2)
        assertTrue(utt.segments.first().pauseAfterMs >= 200L)
    }

    @Test
    fun parsesExpandedEmotiveExpressionsAndAdaptiveProsody() {
        val giggle = ExpressiveSpeech.parse("[giggle] That was clever!", expressive = true)
        assertEquals(VoiceMood.Amused, giggle.mood)
        assertTrue(giggle.spokenText.contains("hehe"))
        assertFalse(giggle.displayText.contains("[giggle]"))

        val sing = ExpressiveSpeech.parse("[sing] Happy birthday to you", expressive = true)
        assertEquals(VoiceMood.Melodic, sing.mood)

        // Adaptive prosody: stressed user -> empathetic calm tone
        val adapted = ExpressiveSpeech.parse(
            "Take a breath, we can sort this out together.",
            expressive = true,
            userContext = "I am so stressed and exhausted today",
        )
        assertEquals(VoiceMood.Empathetic, adapted.mood)
    }

    @Test
    fun infersMoodNaturallyWithoutExplicitTags() {
        assertEquals(VoiceMood.Amused, ExpressiveSpeech.parse("Haha, that's hilarious!").mood)
        assertEquals(VoiceMood.Thoughtful, ExpressiveSpeech.parse("Hmm, let me think about how that works.").mood)
        assertEquals(VoiceMood.Curious, ExpressiveSpeech.parse("Which custom API are you using today?").mood)
        assertEquals(VoiceMood.Empathetic, ExpressiveSpeech.parse("I'm sorry to hear that sounds tough.").mood)
    }

    @Test
    fun prioritizesFemaleVoicesOnlineAndOffline() {
        assertEquals("nova", NeuralVoice.DEFAULT_FEMALE_VOICE)
        assertEquals("nova", NeuralVoice.mapToPollinationsVoice("coral"))
        assertEquals("nova", NeuralVoice.mapToPollinationsVoice("sage"))
        assertEquals("shimmer", NeuralVoice.mapToPollinationsVoice("shimmer"))

        val femaleScore = VoiceController.femaleVoiceScore("en-us-x-sfg-local")
        val maleScore = VoiceController.femaleVoiceScore("en-us-x-iom-local")
        assertTrue(femaleScore > maleScore)
    }

    @Test
    fun buildsValidSsmlWithProsodyAndBreaks() {
        val utt = ExpressiveSpeech.parse("[warm] Hey there [short pause] good to hear you.", expressive = true)
        val ssml = ExpressiveSpeech.toSsml(utt, baseRate = 1.0f)
        assertTrue(ssml.startsWith("<speak>"))
        assertTrue(ssml.endsWith("</speak>"))
        assertTrue(ssml.contains("<prosody "))
        assertTrue(ssml.contains("<break time=\""))
    }

    @Test
    fun selectsContextAwareThinkingFillersWithoutRepeating() {
        val first = ExpressiveSpeech.pickFiller("Can you explain how Kotlin coroutines work?")
        val second = ExpressiveSpeech.pickFiller("Can you explain how Kotlin coroutines work?", lastFiller = first)
        assertNotEquals(first, second)
        assertTrue(ExpressiveSpeech.fillerDelayMs("Why does my gradle build fail?") < ExpressiveSpeech.fillerDelayMs("Hi"))
    }

    @Test
    fun streamsSentencesAndLowLatencyClausesCleanly() {
        val text = "Dr. Smith said it works well. Here is the second sentence."
        val (sentences, next) = VoiceController.nextSentences(text, 0, final = true)
        assertEquals(2, sentences.size)
        assertEquals("Dr. Smith said it works well.", sentences[0])
        assertEquals("Here is the second sentence.", sentences[1])
        assertEquals(text.length, next)

        // Low-latency streaming flushes natural clauses at 90+ chars before sentence finishes
        val longClause = "This streaming architecture captures your voice silently with continuous VAD, and then starts replying right away"
        val (chunks, consumed) = VoiceController.nextSentences(longClause, 0, final = false)
        assertEquals(1, chunks.size)
        assertTrue(consumed > 40)
    }

    @Test
    fun edgeVoiceProcessorHandlesOfflineIntentsAndSafetyFiltering() {
        val mathDecision = EdgeVoiceProcessor.processInput("What is 24 times 17?")
        assertTrue(mathDecision.handledLocally)
        assertTrue(mathDecision.localReply!!.contains("408"))

        val speedDecision = EdgeVoiceProcessor.processInput("Speak faster please")
        assertTrue(speedDecision.handledLocally)
        assertEquals(EdgeVoiceProcessor.Action.SpeedUp, speedDecision.action)

        val redacted = EdgeVoiceProcessor.filterSpokenOutput("Your token is sk-1234567890abcdef1234567890")
        assertFalse(redacted.contains("sk-1234567890"))
        assertTrue(redacted.contains("a hidden key"))

        val crisis = EdgeVoiceProcessor.processInput("I want to die")
        assertTrue(crisis.handledLocally)
        assertTrue(crisis.safetyFlagged)
    }

    @Test
    fun silentAudioCaptureBuildsValidWavHeaderAndDetectsSpeechEnergy() {
        val pcm = ByteArray(640) // 20ms of 16kHz 16-bit mono silence
        val wav = SilentAudioCapture.pcm16ToWav(pcm, 16_000)
        assertEquals(44 + 640, wav.size)
        assertEquals('R'.code.toByte(), wav[0])
        assertEquals('I'.code.toByte(), wav[1])
        assertEquals('F'.code.toByte(), wav[2])
        assertEquals('F'.code.toByte(), wav[3])
        assertEquals('W'.code.toByte(), wav[8])
        assertEquals('A'.code.toByte(), wav[9])
        assertEquals('V'.code.toByte(), wav[10])
        assertEquals('E'.code.toByte(), wav[11])

        assertTrue(SilentAudioCapture.isSpeechEnergy(rms = 2500.0, zcr = 0.12, threshold = 900.0))
        assertFalse(SilentAudioCapture.isSpeechEnergy(rms = 200.0, zcr = 0.12, threshold = 900.0))
    }

    @Test
    fun stripsMarkdownAndUrlsForSpeech() {
        val raw = "Check **this** [guide](https://example.com) and `code` at https://foo.bar/baz"
        val clean = VoiceController.speakable(raw)
        assertFalse(clean.contains("**"))
        assertFalse(clean.contains("https://"))
        assertTrue(clean.contains("guide"))
        assertTrue(clean.contains("code"))
    }
}
