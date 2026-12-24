package com.arin.brain

import android.content.Intent
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.arin.voice.KokoroVoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** Speaking instead of typing. It keeps listening until it is switched off, or until the sending words are heard. */
object Dictate {
    var on by mutableStateOf(false)
    private var sr: SpeechRecognizer? = null
    private var base = ""; private var put: (String) -> Unit = {}; private var send: () -> Unit = {}

    fun toggle(put: (String) -> Unit, now: String, send: () -> Unit) {
        if (on) { stop(); return }
        Nav.need(android.Manifest.permission.RECORD_AUDIO) { ok ->
            if (!ok) return@need Nav.say("Allow the microphone to dictate")
            if (!SpeechRecognizer.isRecognitionAvailable(Prefs.app)) return@need Nav.say("This phone has no speech service. Voice mode in Arin works without it.")
            this.put = put; this.send = send; base = now.trim(); on = true; listen()
        }
    }
    fun stop() { on = false; runCatching { sr?.destroy() }; sr = null }

    private fun listen() {
        runCatching { sr?.destroy() }
        sr = SpeechRecognizer.createSpeechRecognizer(Prefs.app).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(b: Bundle) { heard(b, true) }
                override fun onPartialResults(b: Bundle) { heard(b, false) }
                override fun onError(e: Int) { if (on) if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) stop() else onMain { delay(if (e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 700 else 150); if (on) listen() } }
                override fun onReadyForSpeech(b: Bundle?) {}; override fun onBeginningOfSpeech() {}; override fun onRmsChanged(v: Float) {}; override fun onBufferReceived(b: ByteArray?) {}; override fun onEndOfSpeech() {}; override fun onEvent(t: Int, b: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true).apply { if (Prefs.language.isNotEmpty()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, Prefs.language) })
        }
    }
    private fun heard(b: Bundle, end: Boolean) {
        val s = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
        if (!on) return
        if (s.isEmpty()) { if (end) listen(); return }
        val all = (base + " " + s).trim(); val low = s.lowercase().trimEnd('.', '!', ' ')
        val go = Prefs.sendWords.lowercase().trim(); val no = Prefs.cancelWords.lowercase().trim()
        if (no.isNotEmpty() && low.endsWith(no)) { base = ""; put(""); if (end) listen() else { listen() }; return }
        if (go.isNotEmpty() && low.endsWith(go) && end) { put(all.dropLast(all.length - all.lowercase().lastIndexOf(go)).trim().trimEnd(',', '.')); stop(); send(); return }
        put(all); if (end) { base = all; listen() }
    }
}

/** Reads aloud, sentence by sentence, and shows where it is. With the phone's voices, or Arin's own natural voice when it is downloaded. */
object Reader {
    var now by mutableStateOf<String?>(null); var i by mutableIntStateOf(0); var paused by mutableStateOf(false)
    var page by mutableStateOf(""); private var rows: List<String> = emptyList(); private var tts: TextToSpeech? = null; private var ready = false; private var play: MediaPlayer? = null; private var job: Job? = null

    fun plain(s: String): String = s.replace(Regex("```[\\s\\S]*?```"), " (code) ").replace(Regex("`([^`]*)`"), "$1").replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1").replace(Regex("(?m)^#{1,6}\\s*"), "").replace(Regex("(?m)^\\s*[-*+]\\s+"), "").replace(Regex("\\*\\*|__|~~"), "").replace(Regex("(?m)^\\|?[-:| ]+\\|?$"), "").replace("|", " ").replace(Regex("https?://\\S+"), "link").trim()
    fun cut(s: String): List<String> = plain(s).split(Regex("(?<=[.!?。！？])\\s+|\\n+")).map { it.trim() }.filter { it.any(Char::isLetterOrDigit) }
    fun toggle(id: String, s: String) { if (now == id) stop() else speak(id, s) }
    fun speak(id: String, s: String, from: Int = 0) { stop(); rows = cut(s); if (rows.isEmpty()) return; now = id; i = from.coerceIn(0, rows.lastIndex); paused = false; step() }
    fun stop() { now = null; job?.cancel(); runCatching { tts?.stop() }; runCatching { play?.release() }; play = null }
    fun pause() { paused = !paused; if (paused) { job?.cancel(); runCatching { tts?.stop() }; runCatching { play?.release() }; play = null } else step() }
    fun to(n: Int) { if (now == null) return; i = n.coerceIn(0, rows.lastIndex); job?.cancel(); runCatching { tts?.stop() }; runCatching { play?.release() }; play = null; paused = false; step() }
    private fun next() { if (now == null || paused) return; if (i >= rows.lastIndex) stop() else { i++; step() } }

    private fun step() {
        val s = rows.getOrNull(i) ?: return stop()
        if (Prefs.voiceId == "arin" && KokoroVoice.isReady(Prefs.app)) { job = bg.launch(Dispatchers.IO) {
            val wav = runCatching { KokoroVoice.synth(Prefs.app, s, Prefs.readSpeed) }.getOrNull()
            withContext(Dispatchers.Main) { if (wav == null) phone(s) else { val f = File(Prefs.app.cacheDir, "say.wav").apply { writeBytes(wav) }; play = MediaPlayer().apply { setDataSource(f.path); setOnCompletionListener { next() }; prepare(); start() } } }
        }; return }
        phone(s)
    }
    private fun phone(s: String) {
        val t = tts
        if (t != null && ready) { say(t, s); return }
        tts = TextToSpeech(Prefs.app) { st -> ready = st == TextToSpeech.SUCCESS; val e = tts; onMain { if (ready && e != null) say(e, s) else { stop(); Nav.say("This phone has no reading voice") } } }
    }
    private fun say(t: TextToSpeech, s: String) {
        t.setSpeechRate(Prefs.readSpeed)
        runCatching { t.voices?.firstOrNull { it.name == Prefs.voiceId }?.let { t.voice = it } ?: if (Prefs.language.isNotEmpty()) t.language = Locale.forLanguageTag(Prefs.language) else Unit }
        val id = "r" + System.nanoTime()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() { override fun onStart(u: String?) {}; override fun onDone(u: String?) { if (u == id) onMain { next() } }; @Deprecated("") override fun onError(u: String?) { if (u == id) onMain { next() } } })
        t.speak(s, TextToSpeech.QUEUE_FLUSH, null, id)
    }
    /** The phone's voices: (id, name), best ones first. */
    fun voices(then: (List<Pair<String, String>>) -> Unit) {
        fun list() = then(runCatching { tts!!.voices.filter { !it.features.contains("notInstalled") }.sortedWith(compareBy({ it.locale.language != Locale.getDefault().language }, { it.locale.displayName }, { -it.quality })).map { it.name to it.locale.displayName + (if (it.isNetworkConnectionRequired) ", online" else "") + ", " + it.name.substringAfterLast('-').take(10) } }.getOrDefault(emptyList()))
        if (tts != null && ready) list() else tts = TextToSpeech(Prefs.app) { st -> ready = st == TextToSpeech.SUCCESS; onMain { list() } }
    }
}

@Composable
fun ReaderPage() {
    val p = pal; val s = Reader.page; val rows = remember(s) { Reader.cut(s) }; val st = rememberLazyListState(); val here = Reader.now == "page"
    LaunchedEffect(Reader.i, here) { if (here) st.animateScrollToItem(maxOf(0, Reader.i - 2)) }
    Column(Modifier.fillMaxSize()) {
        TopBar("Reader") { IconBtn(Ico.copy, "Put in the text of the clipboard") { Reader.stop(); Reader.page = Out.clip() }; IconBtn(Ico.file, "Open a text file") { Nav.pick("text/*", false) { u -> onMain { u.firstOrNull()?.let { x -> Reader.stop(); Reader.page = withContext(Dispatchers.IO) { runCatching { com.arin.data.Attachments.read(Prefs.app, x).let { a -> if (a.textPath.isNotEmpty()) File(a.textPath).readText() else a.text } }.getOrDefault("") } } } } } }
        if (rows.isEmpty()) Box(Modifier.weight(1f)) { Empty(Ico.book, "Nothing to read yet", "Put in a text from the clipboard or a file, or choose “Read it in the reader” under an answer.") }
        else LazyColumn(Modifier.weight(1f), st, PaddingValues(18.dp, 8.dp)) { itemsIndexed(rows) { i, r -> val on = here && Reader.i == i; T(r, 20f, if (on) p.text else p.muted, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (on) p.fill else androidx.compose.ui.graphics.Color.Transparent).tap { if (here) Reader.to(i) else Reader.speak("page", s, i) }.padding(horizontal = 10.dp, vertical = 8.dp), height = 1.55f) } }
        Column(Modifier.fillMaxWidth().background(p.panel).navigationBarsPadding().padding(vertical = 6.dp)) {
            Slide(Prefs.readSpeed, .5f..2.5f, "Speed", "%.1f×".format(Prefs.readSpeed)) { Prefs.readSpeed = (it * 10).toInt() / 10f }
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
                IconBtn(Ico.back, "One sentence back") { Reader.to(Reader.i - 1) }
                IconBtn(if (here && !Reader.paused) "M8 5v14M16 5v14" else Ico.play, if (here && !Reader.paused) "Pause" else "Read", p.onAccent, bg = p.accent, box = 58.dp) { if (here) Reader.pause() else Reader.speak("page", s) }
                IconBtn(Ico.next, "Next sentence") { Reader.to(Reader.i + 1) }
                IconBtn(Ico.wave, "Choose the voice") { Nav.go("voices") }
            }
        }
    }
}

@Composable
fun VoicesPage() = Page("Voice") {
    var all by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }; LaunchedEffect(Unit) { Reader.voices { all = it } }
    fun set(id: String) { Prefs.voiceId = id; Reader.speak("try", "Hello, this is how I sound.") }
    Label("Reading voice")
    Panel {
        if (KokoroVoice.isReady(Prefs.app)) { RowItem("Arin's natural voice", "Works offline, English", trail = { if (Prefs.voiceId == "arin") Icon24(Ico.check, pal.accent) }) { set("arin") }; Line(16.dp) }
        RowItem("The phone's own choice", trail = { if (Prefs.voiceId.isEmpty()) Icon24(Ico.check, pal.accent) }) { set("") }
        all.take(80).forEach { (id, n) -> Line(16.dp); RowItem(n, trail = { if (Prefs.voiceId == id) Icon24(Ico.check, pal.accent) }) { set(id) } }
    }
    Label("Speaking to Arin")
    Panel {
        TogRow("Read answers aloud", "Every answer in the open chat", Prefs.readAloud) { Prefs.readAloud = it }; Line(16.dp)
        RowItem("Words that send", "While you dictate", Prefs.sendWords) { Nav.prompt("Words that send your message", Prefs.sendWords, "leave empty for none") { Prefs.sendWords = it } }; Line(16.dp)
        RowItem("Words that start over", "While you dictate", Prefs.cancelWords) { Nav.prompt("Words that clear the message", Prefs.cancelWords, "leave empty for none") { Prefs.cancelWords = it } }; Line(16.dp)
        RowItem("Language you speak", null, Prefs.language.ifBlank { "the phone's" }) { Nav.prompt("Language", Prefs.language, "for example: en-IN, hi-IN, as-IN") { Prefs.language = it } }; Line(16.dp)
        RowItem("Wake word, voice mode, live voice", "Arin's own voice settings", arrow = true) { Nav.go("arin-settings") }
    }
}

/** Records a voice note and lets the owner's API write it down. If it can't, the recording itself goes into the chat. */
@Composable
fun VoiceNote(c: Chat) {
    val p = pal; var rec by remember { mutableStateOf<MediaRecorder?>(null) }; var secs by remember { mutableIntStateOf(0) }; var busy by remember { mutableStateOf(false) }
    val f = remember { File(Prefs.app.cacheDir, "note-${System.currentTimeMillis()}.m4a") }
    DisposableEffect(Unit) { onDispose { runCatching { rec?.stop() }; rec?.release() } }
    LaunchedEffect(rec) { while (rec != null) { delay(1000); secs++ } }
    Column(Modifier.fillMaxWidth().padding(24.dp), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
        Head("Voice note", 20f); T(time(secs.toDouble()), 34f, if (rec != null) p.accent else p.muted)
        if (busy) Row(Modifier, Arrangement.spacedBy(10.dp), Alignment.CenterVertically) { Busy(); T("Writing it down", 15f) }
        else if (rec == null) Btn("Record", Modifier.fillMaxWidth(), icon = Ico.mic) { Nav.need(android.Manifest.permission.RECORD_AUDIO) { ok -> if (ok) runCatching { rec = recorder().apply { setAudioSource(MediaRecorder.AudioSource.MIC); setOutputFormat(MediaRecorder.OutputFormat.MPEG_4); setAudioEncoder(MediaRecorder.AudioEncoder.AAC); setAudioSamplingRate(44100); setAudioEncodingBitRate(96000); setOutputFile(f.path); prepare(); start() } }.onFailure { Nav.say("The microphone is in use") } } }
        else Btn("Done", Modifier.fillMaxWidth(), icon = Ico.check) {
            runCatching { rec?.stop() }; rec?.release(); rec = null; busy = true
            onMain {
                val t = withContext(Dispatchers.IO) { write(f) }; Nav.closeSheet()
                if (t.isNullOrBlank()) { withContext(Dispatchers.Main) { Talk.bring(c, android.net.Uri.fromFile(f))?.let { c.draftFiles += it } }; Nav.say("Your API can't write speech down, so the recording is attached") } else c.draft = (c.draft + " " + t).trim()
            }
        }
    }
}
@Suppress("DEPRECATION")
private fun recorder() = MediaRecorder()
private fun write(f: File): String? = runCatching {
    val a = Engine.brain().first ?: return null
    val b = MultipartBody.Builder().setType(MultipartBody.FORM).addFormDataPart("model", "whisper-1").addFormDataPart("file", f.name, f.asRequestBody("audio/mp4".toMediaType())).build()
    OkHttpClient.Builder().readTimeout(120, java.util.concurrent.TimeUnit.SECONDS).build().newCall(Request.Builder().url(a.base.trimEnd('/') + "/audio/transcriptions").header("Authorization", "Bearer " + a.key).post(b).build()).execute().use { r -> if (r.isSuccessful) r.body!!.string().let { t -> runCatching { JSONObject(t).optString("text") }.getOrDefault(t) } else null }
}.getOrNull()
