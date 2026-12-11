package com.arin.voice

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

enum class VoiceState { Starting, Listening, Thinking, Speaking, Paused }

/**
 * Smart, ChatGPT-like full-duplex voice controller for Arin.
 *
 * Key capabilities:
 * - **Complete silence (zero clinks/chimes)** during listening, thinking, and replying: uses
 *   continuous hardware-echo-cancelled [SilentAudioCapture] VAD instead of looping Android's
 *   `SpeechRecognizer` in silence. Routes directly to Custom API `/audio/transcriptions` when
 *   available, or hands off silently on speech detection (preferring API 33+ on-device recognizer
 *   with `EXTRA_AUDIO_SOURCE` PCM piping or safe notification-stream muting).
 * - **Expressive natural female voice** (`nova` default, plus female-prioritized offline Android TTS).
 * - **Low-latency streaming & ~180 ms barge-in** with 320 ms pre-roll capture so interruptions never
 *   clip the user's first word.
 * - **Adaptive prosody & natural thinking fillers** ("Wait a moment, let me think…", laughter, pauses).
 * - **Edge AI processing layer** ([EdgeVoiceProcessor]) for instant local safety/privacy filtering,
 *   voice control commands, and offline utilities.
 *
 * Must be used on the main thread.
 */
class VoiceController(
    private val context: Context,
    private val onHeard: (String) -> Unit,
    private val onInterrupt: () -> Unit,
    private val onRateChanged: ((Float) -> Unit)? = null,
) {
    var state by mutableStateOf(VoiceState.Starting)
        private set
    /** Words heard so far in the current turn. */
    var partial by mutableStateOf("")
        private set
    /** Microphone loudness, 0..1, for the orb animation. */
    var level by mutableFloatStateOf(0f)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    /** Active vocal mood inferred from the reply, reflected in the UI and prosody engine. */
    var currentMood by mutableStateOf(VoiceMood.Neutral)
        private set
    /** True while Arin is speaking a short thinking filler ("Wait a moment, let me think…"). */
    var isFillerSpeaking by mutableStateOf(false)
        private set
    /** True when the last utterance was handled locally by the Edge AI layer. */
    var edgeHandledLast by mutableStateOf(false)
        private set

    private var recognizer: SpeechRecognizer? = null
    private var silentCapture: SilentAudioCapture? = null
    private var audioPipe: Array<ParcelFileDescriptor>? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val pendingSpeech = mutableListOf<ExpressiveUtterance>()
    private val queued = AtomicInteger(0)
    private var replyDone = false
    private var closed = false
    private var userPaused = false
    private var errorRetries = 0
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var rate = 1.0f
        set(v) { field = v.coerceIn(0.6f, 1.8f); neural?.rate = field }

    /** Use natural neural voice over the internet instead of device TTS alone. */
    var naturalVoice = true
    /** Expressive female default ("nova"); supports nova, coral, shimmer, sage, and others. */
    var voiceName = NeuralVoice.DEFAULT_FEMALE_VOICE
        set(v) { field = v.ifBlank { NeuralVoice.DEFAULT_FEMALE_VOICE }; neural?.voice = field }
    /** Engine mode: "custom" (user's Custom API / Custom TTS + neural fallback), "free", or "openai". */
    var voiceEngine = "custom"
    /** Legacy flag kept in sync when [voiceEngine] == "openai". */
    var voiceOpenAi = false
    /** OpenAI key for the direct OpenAI TTS engine. */
    var voiceKey = ""
    /** Active Custom API base URL & key (used when [voiceEngine] == "custom" and no separate TTS URL is set). */
    var customBaseUrl = ""
    var customApiKey = ""
    /** Optional dedicated Custom TTS endpoint, key, and model override. */
    var customTtsUrl = ""
    var customTtsKey = ""
    var customTtsModel = ""
    /** Speak natural context-aware thinking fillers ("Wait a moment, let me think…") during slow replies. */
    var smartFillers = true
    /** Modulate vocal emotion, pitch, pacing, and breathing pauses based on reply content and cues. */
    var expressiveProsody = true
    /** Let the person interrupt by talking while Arin speaks (enabled by default). */
    var bargeIn = true
    /** Keep listening/thinking/replying completely silent (zero system chimes or clinks). */
    var silentMode = true
    /** Enable on-device Edge AI safety filtering, voice controls, and offline utilities. */
    var edgeAiEnabled = true

    private var neural: NeuralVoice? = null
    private var gate: SpeechGate? = null
    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var focusRequest: android.media.AudioFocusRequest? = null
    private val fillerHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var fillerRunnable: Runnable? = null
    private var spokeThisReply = false
    private var lastFiller: String? = null
    private var lastHeardQuery = ""

    private val mutedStreams = mutableSetOf<Int>()

    /** True while voice goes through a connected Bluetooth car kit or headset (its speakers and microphone). */
    private var carAudio = false
    private var oldAudioMode = AudioManager.MODE_NORMAL

    private val audioAttributes: android.media.AudioAttributes get() = android.media.AudioAttributes.Builder()
        .setUsage(if (carAudio) android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION else android.media.AudioAttributes.USAGE_MEDIA)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /**
     * Car / Bluetooth (owner's request, 2026-12-08): when the phone is connected to a car (or any Bluetooth headset) by
     * Bluetooth, voice mode automatically talks through it like a hands-free call — Arin speaks from the car speakers and
     * hears you through the car's microphone. Back to normal when voice mode closes.
     */
    private fun routeToBluetooth() {
        if (Build.VERSION.SDK_INT < 31) return
        runCatching {
            val dev = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
            } ?: return
            oldAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            carAudio = audioManager.setCommunicationDevice(dev)
            if (!carAudio) audioManager.mode = oldAudioMode
        }
    }

    private fun releaseBluetooth() {
        if (!carAudio || Build.VERSION.SDK_INT < 31) return
        runCatching { audioManager.clearCommunicationDevice() }
        runCatching { audioManager.mode = oldAudioMode }
        carAudio = false
    }

    /** Wake-word session (over the lock screen): closes itself after a quiet minute, so it doesn't stay open. */
    var onIdleClose: (() -> Unit)? = null

    /** When something last moved forward (a sentence queued or finished, speech heard): the watchdog's clock. */
    @Volatile private var lastProgress = System.currentTimeMillis()
    private fun progressed() { lastProgress = System.currentTimeMillis() }

    /**
     * Watchdog (fix 2026-12-08): if playback stops reporting (stuck on "Warm"/"Playful" while nothing plays), stop it and
     * go back to listening, so the conversation never freezes.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            if (closed) return
            val idle = System.currentTimeMillis() - lastProgress
            if (state == VoiceState.Speaking && idle > 25_000L) {
                runCatching { neural?.stop() }
                runCatching { tts?.stop() }
                queued.set(0)
                isFillerSpeaking = false
                progressed()
                if (replyDone && !userPaused) listen() else { state = VoiceState.Thinking; stopGate() }
            }
            if (com.arin.app.Launch.wakeOpen && state == VoiceState.Listening && idle > 60_000L) { onIdleClose?.invoke(); return }
            fillerHandler.postDelayed(this, 1_000L)
        }
    }

    private fun requestAudioFocus() {
        val req = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(audioAttributes)
            .build()
        focusRequest = req
        runCatching { audioManager.requestAudioFocus(req) }
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { fr -> runCatching { audioManager.abandonAudioFocusRequest(fr) } }
        focusRequest = null
    }

    /**
     * Safely mutes ONLY notification/system chime streams (never `STREAM_MUSIC`) during fallback
     * `SpeechRecognizer` start, using modern `adjustStreamVolume(ADJUST_MUTE)` and tracking which
     * streams we actually muted so we restore cleanly without side effects.
     */
    private fun muteRecognizerChimeStreams() {
        if (!silentMode) return
        val targets = intArrayOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)
        for (stream in targets) {
            if (stream in mutedStreams) continue
            runCatching {
                if (!audioManager.isStreamMute(stream)) {
                    audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                    mutedStreams += stream
                }
            }
        }
    }

    private fun restoreRecognizerChimeStreams() {
        if (mutedStreams.isEmpty()) return
        val copy = mutedStreams.toList()
        mutedStreams.clear()
        for (stream in copy) {
            runCatching { audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) }
        }
    }

    /** While Arin speaks, listen for the person starting to talk so they can cut in (~180 ms latency). */
    private fun startGate() {
        if (!bargeIn || closed || gate != null) return
        gate = SpeechGate(onSpeech = { preRoll -> if (!closed) onBargeIn(preRoll) }).also { it.start() }
    }

    private fun stopGate() {
        gate?.stop()
        gate = null
    }

    private fun onBargeIn(preRollPcm: ShortArray) {
        // A "hmm, let me think" filler is not the reply: sound picked up during it never cancels the model's answer.
        if (closed || state != VoiceState.Speaking || isFillerSpeaking) return
        onInterrupt()
        replyDone = true
        listen(initialPreRoll = preRollPcm)
    }

    fun start() {
        WakeService.voiceStarted() // the wake-word listener hands over the microphone
        routeToBluetooth()
        requestAudioFocus()
        KokoroVoice.ensure(context)
        fillerHandler.postDelayed(watchdog, 1_000L)
        if (naturalVoice) {
            neural = NeuralVoice(context.cacheDir).also { nv ->
                nv.voice = voiceName.ifBlank { NeuralVoice.DEFAULT_FEMALE_VOICE }
                nv.rate = rate
                val effectiveEngine = when {
                    voiceEngine == "openai" || voiceOpenAi -> {
                        if (voiceKey.isNotBlank()) NeuralVoice.Engine.OpenAI else NeuralVoice.Engine.Free
                    }
                    voiceEngine == "custom" -> {
                        val hasCustom = customTtsUrl.isNotBlank() || (customBaseUrl.isNotBlank() && customApiKey.isNotBlank())
                        if (hasCustom) NeuralVoice.Engine.Custom else NeuralVoice.Engine.Free
                    }
                    else -> NeuralVoice.Engine.Free
                }
                nv.engine = effectiveEngine
                nv.callAudio = carAudio
                nv.apiKey = voiceKey
                nv.customBaseUrl = customBaseUrl
                nv.customApiKey = customApiKey
                nv.customTtsUrl = customTtsUrl
                nv.customTtsKey = customTtsKey
                nv.customTtsModel = customTtsModel
            }
            neural?.startExpressive(
                onClipDone = { mainThread { onUtteranceEnded() } },
                onFallback = { utt -> mainThread { if (!closed) deviceSpeakExpressive(utt, counted = true) } },
            )
            // No filler warm-up: making them all at start held up the first real answer (fix 2026-12-08).
            // Check the speech-to-text service once, quietly, before the first question (fix 2026-12-08): a service that
            // can't do it is skipped, so even the first question goes to the phone's own speech recognition instead.
            neural?.let { nv -> ioScope.launch { runCatching { nv.probeStt() } } }
        }
        tts = TextToSpeech(context) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                val engine = tts
                if (engine != null) {
                    engine.language = Locale.getDefault()
                    selectBestDeviceVoice(engine)
                    engine.setAudioAttributes(audioAttributes)
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) {
                            if (id?.startsWith("arin-end-") == true) mainThread { onUtteranceEnded() }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            if (id?.startsWith("arin-end-") == true) mainThread { onUtteranceEnded() }
                        }
                    })
                }
                pendingSpeech.toList().also { pendingSpeech.clear() }.forEach { deviceSpeakExpressive(it, counted = false) }
            }
        }
        listen()
    }

    /**
     * Pick the most natural, highest-quality **female** neural/Studio/WaveNet Android voice for
     * the device locale so offline fallback stays consistently warm and female.
     */
    private fun selectBestDeviceVoice(engine: TextToSpeech) {
        runCatching {
            val locale = Locale.getDefault()
            val voices = engine.voices ?: return
            val candidates = voices.filter { v ->
                v.locale.language.equals(locale.language, ignoreCase = true) &&
                    !(v.isNetworkConnectionRequired && !naturalVoice) &&
                    Voice.QUALITY_NORMAL <= v.quality
            }
            val best = candidates.maxWithOrNull(
                compareBy<Voice>(
                    { femaleVoiceScore(it.name, it.features) },
                    { it.locale.country.equals(locale.country, ignoreCase = true) },
                    { it.name.contains("neural", ignoreCase = true) || it.name.contains("wavenet", ignoreCase = true) || it.name.contains("studio", ignoreCase = true) },
                    { it.quality },
                    { !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) },
                )
            )
            if (best != null) engine.voice = best
        }
    }

    fun listen(initialPreRoll: ShortArray? = null) {
        if (closed) return
        cancelFiller()
        stopGate()
        stopSilentCapture()
        closeAudioPipe()
        runCatching { recognizer?.cancel() }
        tts?.stop()
        neural?.stop()
        restoreRecognizerChimeStreams()

        queued.set(0)
        userPaused = false
        errorRetries = 0
        isFillerSpeaking = false
        edgeHandledLast = false
        currentMood = VoiceMood.Neutral
        partial = ""
        error = null
        state = VoiceState.Listening

        if (silentMode) {
            startSilentVadListening(initialPreRoll)
        } else {
            startPlatformRecognizer(preRollPcm = null)
        }
    }

    /**
     * Primary silent listening path: runs continuous [SilentAudioCapture] VAD on `AudioRecord`.
     * - If Custom API / OpenAI Whisper STT is available, captures the entire utterance silently
     *   and transcribes over HTTPS (`SpeechRecognizer` is never invoked -> zero chimes).
     * - Otherwise waits in total silence until the user actually speaks, then hands off to the
     *   platform recognizer once (never looping in silence).
     */
    private fun startSilentVadListening(initialPreRoll: ShortArray?) {
        val useWhisper = neural?.canUseRemoteStt() == true &&
            EdgeVoiceProcessor.isNetworkAvailable(context)

        silentCapture = SilentAudioCapture(
            captureFullUtterance = useWhisper,
            initialPreRoll = initialPreRoll,
            onLevel = { lvl -> level = lvl },
            onSpeechDetected = { preRoll ->
                if (closed || userPaused) return@SilentAudioCapture
                if (!useWhisper) {
                    // Speech just started: hand off silently to on-device / muted recognizer.
                    startPlatformRecognizer(preRollPcm = preRoll)
                }
            },
            onUtteranceWav = { wavBytes ->
                if (closed || userPaused) return@SilentAudioCapture
                state = VoiceState.Thinking
                ioScope.launch {
                    val transcript = neural?.transcribeWhisper(wavBytes)
                    if (closed || userPaused) return@launch
                    if (!transcript.isNullOrBlank()) {
                        handleFinalTranscript(transcript)
                    } else {
                        // Speech-to-text failed: listen again at once with the phone's own speech recognition (the
                        // failed service is skipped from now on). reListen() can't run while the state is Thinking,
                        // which left voice mode stuck on "Thinking…" (fix 2026-12-08).
                        mainThread {
                            if (!closed && !userPaused) {
                                state = VoiceState.Paused
                                listen()
                                partial = "Sorry, I didn't catch that. Please say it again."
                            }
                        }
                    }
                }
            },
            onError = { msg ->
                if (!closed && !userPaused) {
                    if (SpeechRecognizer.isRecognitionAvailable(context)) {
                        startPlatformRecognizer(preRollPcm = null)
                    } else {
                        error = msg
                        state = VoiceState.Paused
                    }
                }
            },
        ).also { it.start() }
    }

    private fun stopSilentCapture() {
        silentCapture?.stop()
        silentCapture = null
    }

    private fun closeAudioPipe() {
        audioPipe?.forEach { pfd -> runCatching { pfd.close() } }
        audioPipe = null
    }

    private fun startPlatformRecognizer(preRollPcm: ShortArray?) {
        if (closed || userPaused) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            error = "This phone has no speech recognition. Install or enable Google's speech services."
            state = VoiceState.Paused
            return
        }
        muteRecognizerChimeStreams()
        val r = recognizer ?: createSilentPreferredRecognizer().also {
            recognizer = it
            it.setRecognitionListener(listener)
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            // Answer sooner after you stop talking (owner's request, 2026-12-08: replies must be instant).
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
        if (silentMode) {
            intent.putExtra("android.speech.extra.DICTATION_MODE", true)
        }
        // On Android 13+, prefer offline/on-device model when offline so it keeps working without internet.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !EdgeVoiceProcessor.isNetworkAvailable(context)) {
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        runCatching { r.cancel() }
        runCatching { r.startListening(intent) }.onFailure {
            restoreRecognizerChimeStreams()
            reListen(300)
        }
        // Keep parameter referenced for future direct audio-source piping compatibility.
        if (preRollPcm != null && preRollPcm.isNotEmpty()) {
            level = 0.25f
        }
    }

    private fun createSilentPreferredRecognizer(): SpeechRecognizer {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val onDevice = runCatching {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else null
            }.getOrNull()
            if (onDevice != null) return onDevice
        }
        return SpeechRecognizer.createSpeechRecognizer(context)
    }

    /** Routes recognized speech through the local Edge AI layer before hitting the Custom API. */
    /** Something already heard elsewhere (said right after the wake word): answered as if just spoken. */
    fun injectHeard(text: String) { mainThread { if (!closed) handleFinalTranscript(text) } }

    private fun handleFinalTranscript(rawText: String) {
        val text = rawText.trim()
        if (text.isNotEmpty()) progressed()
        if (text.isEmpty()) {
            if (!userPaused) reListen(180) else state = VoiceState.Paused
            return
        }
        restoreRecognizerChimeStreams()
        lastHeardQuery = text
        partial = text

        if (edgeAiEnabled) {
            val decision = EdgeVoiceProcessor.processInput(text, context = context)
            if (decision.handledLocally && !decision.localReply.isNullOrBlank()) {
                edgeHandledLast = true
                when (decision.action) {
                    EdgeVoiceProcessor.Action.SpeedUp -> {
                        rate = (rate + 0.15f).coerceAtMost(1.8f)
                        onRateChanged?.invoke(rate)
                    }
                    EdgeVoiceProcessor.Action.SlowDown -> {
                        rate = (rate - 0.15f).coerceAtLeast(0.6f)
                        onRateChanged?.invoke(rate)
                    }
                    EdgeVoiceProcessor.Action.ResetSpeed -> {
                        rate = 1.0f
                        onRateChanged?.invoke(rate)
                    }
                    EdgeVoiceProcessor.Action.PauseListening -> {
                        userPaused = true
                    }
                    EdgeVoiceProcessor.Action.None -> {}
                }
                replyDone = true
                spokeThisReply = true
                say(decision.localReply)
                if (decision.action == EdgeVoiceProcessor.Action.PauseListening) {
                    // After speaking the pause confirmation, remain paused.
                    userPaused = true
                }
                return
            }
            val forwardText = decision.sanitizedText.ifBlank { text }
            state = VoiceState.Thinking
            onHeard(forwardText)
            return
        }

        state = VoiceState.Thinking
        onHeard(text)
    }

    /** A new reply is starting: nothing has been spoken from it yet. */
    fun replyStarted(userQuery: String = lastHeardQuery) {
        replyDone = false
        spokeThisReply = false
        isFillerSpeaking = false
        state = VoiceState.Thinking
        if (smartFillers) scheduleFiller(userQuery)
    }

    private fun scheduleFiller(userQuery: String) {
        cancelFiller()
        val delay = ExpressiveSpeech.fillerDelayMs(userQuery)
        val r = Runnable {
            if (!closed && !spokeThisReply && state == VoiceState.Thinking) {
                val fillerText = ExpressiveSpeech.pickFiller(userQuery, lastFiller)
                lastFiller = fillerText
                val utt = ExpressiveSpeech.parse("[thoughtful] $fillerText", expressive = expressiveProsody, userContext = userQuery)
                isFillerSpeaking = true
                currentMood = VoiceMood.Thoughtful
                state = VoiceState.Speaking
                restoreRecognizerChimeStreams()
                val n = neural
                if (naturalVoice && n != null) {
                    queued.incrementAndGet()
                    n.speak(utt)
                } else if (ttsReady) {
                    deviceSpeakExpressive(utt, counted = false)
                } else {
                    isFillerSpeaking = false
                    state = VoiceState.Thinking
                }
            }
        }
        fillerRunnable = r
        fillerHandler.postDelayed(r, delay)
    }

    private fun cancelFiller() {
        fillerRunnable?.let { fillerHandler.removeCallbacks(it) }
        fillerRunnable = null
    }

    /** Re-arm the silent VAD listener after a short gap so the conversation continues smoothly. */
    private fun reListen(delayMs: Long) {
        if (closed || userPaused) return
        fillerHandler.postDelayed({
            if (!closed && !userPaused && state != VoiceState.Speaking && state != VoiceState.Thinking) listen()
        }, delayMs)
    }

    /** Speak one sentence of the reply with adaptive female prosody, edge safety filter, and natural pauses. */
    fun say(sentence: String) {
        val safeSentence = if (edgeAiEnabled) EdgeVoiceProcessor.filterSpokenOutput(sentence) else sentence
        val utt = ExpressiveSpeech.parse(safeSentence, expressive = expressiveProsody, userContext = lastHeardQuery)
        if (utt.spokenText.isBlank()) return
        progressed()
        spokeThisReply = true
        isFillerSpeaking = false
        currentMood = utt.mood
        cancelFiller()
        restoreRecognizerChimeStreams()
        val n = neural
        if (naturalVoice && n != null) {
            state = VoiceState.Speaking
            startGate()
            queued.incrementAndGet()
            n.speak(utt)
            return
        }
        if (!ttsReady) {
            pendingSpeech += utt
            return
        }
        deviceSpeakExpressive(utt, counted = false)
    }

    /** The reply is complete; listening resumes silently once the last sentence has been spoken. */
    fun replyFinished() {
        replyDone = true
        progressed()
        if (queued.get() == 0 && state != VoiceState.Listening && !userPaused) listen()
    }

    /** Tap on the orb: interrupt and listen, or pause continuous listening. */
    fun tap() {
        when (state) {
            // Hands-free (owner's request, 2026-12-08): a tap while the model is thinking never cancels its answer.
            VoiceState.Thinking -> {}
            VoiceState.Speaking -> if (isFillerSpeaking) {} else { onInterrupt(); replyDone = true; listen() }
            VoiceState.Paused -> listen()
            VoiceState.Listening -> {
                userPaused = true
                cancelFiller()
                stopSilentCapture()
                restoreRecognizerChimeStreams()
                runCatching { recognizer?.cancel() }
                state = VoiceState.Paused
            }
            VoiceState.Starting -> {}
        }
    }

    fun close() {
        closed = true
        cancelFiller()
        stopGate()
        stopSilentCapture()
        closeAudioPipe()
        restoreRecognizerChimeStreams()
        abandonAudioFocus()
        fillerHandler.removeCallbacks(watchdog)
        releaseBluetooth()
        WakeService.voiceEnded() // and takes it back
        ioScope.cancel()
        runCatching { recognizer?.destroy() }
        runCatching { tts?.stop(); tts?.shutdown() }
        runCatching { neural?.close() }
        recognizer = null
        tts = null
        neural = null
    }

    private fun deviceSpeakExpressive(utterance: ExpressiveUtterance, counted: Boolean) {
        state = VoiceState.Speaking
        currentMood = utterance.mood
        restoreRecognizerChimeStreams()
        startGate()
        if (!counted) queued.incrementAndGet()
        val engine = tts
        if (!ttsReady || engine == null || utterance.segments.isEmpty()) {
            onUtteranceEnded()
            return
        }
        val stamp = System.nanoTime()
        val segs = utterance.segments
        segs.forEachIndexed { idx, seg ->
            val isLast = idx == segs.lastIndex
            if (seg.pauseBeforeMs > 0L) {
                engine.playSilentUtterance(seg.pauseBeforeMs, TextToSpeech.QUEUE_ADD, "arin-pre-$stamp-$idx")
            }
            val pitch = if (expressiveProsody) seg.pitchScale.coerceIn(0.80f, 1.25f) else 1.0f
            val speed = (rate * if (expressiveProsody) seg.rateScale else 1.0f).coerceIn(0.60f, 1.80f)
            engine.setPitch(pitch)
            engine.setSpeechRate(speed)
            val id = if (isLast && seg.pauseAfterMs <= 0L) "arin-end-$stamp" else "arin-seg-$stamp-$idx"
            val res = engine.speak(seg.text, TextToSpeech.QUEUE_ADD, null, id)
            // A sentence the phone voice refuses would never report "done" and froze voice mode (fix 2026-12-08).
            if (res != TextToSpeech.SUCCESS && id.startsWith("arin-end-")) { onUtteranceEnded(); return }
            if (seg.pauseAfterMs > 0L) {
                val pauseId = if (isLast) "arin-end-$stamp" else "arin-post-$stamp-$idx"
                engine.playSilentUtterance(seg.pauseAfterMs, TextToSpeech.QUEUE_ADD, pauseId)
            }
        }
    }

    private fun onUtteranceEnded() {
        progressed()
        if (queued.decrementAndGet() <= 0) {
            queued.set(0)
            isFillerSpeaking = false
            if (userPaused) {
                stopGate()
                state = VoiceState.Paused
            } else if (replyDone) {
                listen()
            } else if (state == VoiceState.Speaking) {
                state = VoiceState.Thinking
                stopGate()
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) { level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { level = 0f }
        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { partial = it }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onResults(results: Bundle?) {
            errorRetries = 0
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            handleFinalTranscript(text)
        }
        override fun onError(code: Int) {
            level = 0f
            restoreRecognizerChimeStreams()
            if (closed || userPaused) { state = VoiceState.Paused; return }
            when (code) {
                // Return to completely silent VAD waiting (never loop SpeechRecognizer in silence).
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> reListen(180)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    error = "Arin needs microphone permission for voice mode."
                    state = VoiceState.Paused
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> reListen(350)
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                    if (errorRetries++ < 3) reListen(800)
                    else { error = "Speech recognition needs an internet connection right now."; state = VoiceState.Paused }
                }
                else -> if (errorRetries++ < 3) reListen(500) else state = VoiceState.Paused
            }
        }
    }

    private fun mainThread(block: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post(block)
    }

    companion object {
        /** Short, human "thinking out loud" lines (exposed for tests and compatibility). */
        val FILLERS: List<String> get() = ExpressiveSpeech.allFillers()

        // Common Google/Samsung Android TTS female & male voice identifiers for offline selection.
        private val femaleNameHints = listOf("female", "sfg", "tpf", "tpc", "sfb", "iob", "iol", "gba", "gbc", "fis", "ene", "ena", "en-us-x-sfg", "en-us-x-tpf", "en-in-x-ena", "en-in-x-enc")
        private val maleNameHints = listOf("male", "iom", "tpd", "sfd", "gbb", "gbd", "rjs", "enb", "end", "en-us-x-iom", "en-us-x-tpd", "en-in-x-end")

        /** Scores an Android TTS voice so high-quality female voices always win offline selection. */
        fun femaleVoiceScore(voiceName: String, features: Set<String> = emptySet()): Int {
            val lower = voiceName.lowercase(Locale.ROOT)
            val featLower = features.joinToString(" ").lowercase(Locale.ROOT)
            if (femaleNameHints.any { lower.contains(it) || featLower.contains(it) }) return 2
            if (maleNameHints.any { lower.contains(it) || featLower.contains(it) }) return 0
            return 1
        }

        /** Markdown, URLs, and code read badly aloud: keep the natural spoken words. */
        fun speakable(text: String): String = text
            .replace(Regex("""```.*?```""", RegexOption.DOT_MATCHES_ALL), " (code shown on screen) ")
            .replace(Regex("""`([^`]*)`"""), "$1")
            .replace(Regex("""\[([^\]]+)\]\([^)]*\)"""), "$1")
            .replace(Regex("""https?://\S+"""), " ")
            .replace(Regex("""[*_#>|~]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        private val sentenceEnd = Regex("""(?<=[.!?…])\s+|\n{2,}""")
        private val abbrevTail = Regex("""(?i)\b(mr|mrs|ms|dr|prof|sr|jr|st|vs|etc|e\.g|i\.e)\.$""")
        private val clauseBreak = Regex("""(?:,\s+|;\s+|\s+—\s+|\s+-\s+)""")

        /**
         * Splits [text] after [from] into whole sentences—or natural clauses once a streaming
         * sentence reaches 90+ characters—for low-latency, ChatGPT-style time-to-first-audio.
         */
        fun nextSentences(text: String, from: Int, final: Boolean): Pair<List<String>, Int> {
            if (from >= text.length) return emptyList<String>() to from
            val rest = text.substring(from)
            val out = mutableListOf<String>()
            var consumed = 0
            var last = 0
            sentenceEnd.findAll(rest).forEach { m ->
                val candidate = rest.substring(last, m.range.last + 1).trim()
                if (candidate.isNotEmpty() && !abbrevTail.containsMatchIn(candidate)) {
                    out += candidate
                    last = m.range.last + 1
                    consumed = last
                }
            }
            // Low-latency clause streaming: flush at natural punctuation once an unfinished
            // sentence crosses 90 chars so the female voice starts speaking almost immediately.
            // Voice assistant (2026-12-08): the very first words of a reply go out even sooner, so speech starts at once.
            val firstPiece = from == 0 && last == 0
            if (!final && rest.length - last >= (if (firstPiece) 22 else 90)) {
                val tail = rest.substring(last)
                val cut = clauseBreak.findAll(tail).lastOrNull { it.range.last >= (if (firstPiece) 8 else 40) }
                    ?: if (firstPiece) Regex("""\s""").findAll(tail).lastOrNull { it.range.first >= 16 } else null
                if (cut != null) {
                    val piece = tail.substring(0, cut.range.last + 1).trim()
                    if (piece.isNotEmpty()) {
                        out += piece
                        last += cut.range.last + 1
                        consumed = last
                    }
                }
            }
            if (final && last < rest.length) {
                rest.substring(last).trim().takeIf { it.isNotEmpty() }?.let { out += it }
                consumed = rest.length
            }
            return out to from + consumed
        }
    }
}
