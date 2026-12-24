package com.arin.movie

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.arin.terminal.Linux
import com.arin.terminal.Shell
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Arin's film studio (the "Erin blueprint", sized to what free tools can really do).
 *
 *  - Your own model (e.g. DeepSeek) is the only creative brain: it writes a production bible —
 *    characters with fixed looks and voices, then a shot list with shot size, camera move, action and the
 *    spoken line. See [CAST] and [shotsPrompt].
 *  - assets/movie-render.py renders it inside Arin's Linux: photoreal stills + voices from free keyless
 *    Pollinations, optional real motion from a Hugging Face ZeroGPU Space on the person's own free quota,
 *    quality checks, scene-level resume, subtitles, and the ffmpeg final cut.
 *  - Nothing paid is ever called. When the free GPU quota is used up, shots fall back to camera moves and
 *    can be upgraded later with "Add motion".
 */
object MovieMaker {
    const val DEFAULT_SPACE = "zerogpu-aoti/wan2-2-fp8da-aoti-faster"
    val VOICES = listOf("alloy", "echo", "fable", "onyx", "nova", "shimmer")

    data class Character(val id: String, val name: String, val look: String, val voice: String)
    data class Shot(
        val characters: List<String>,
        val shot: String,
        val camera: String,
        val action: String,
        val location: String,
        val line: String,
        val speaker: String,
        val seconds: Double,
        /** Where each character stands in the frame: id -> "left" | "center" | "right". */
        val positions: Map<String, String> = emptyMap(),
    )
    data class Bible(
        val title: String,
        val style: String,
        val narratorVoice: String,
        val characters: List<Character>,
        val shots: List<Shot>,
        val refImages: List<String> = emptyList(),
    )

    data class Summary(val shots: Int, val seconds: Double, val motion: Int, val still: Int, val missing: Int)

    private const val DIR = "/root/movie"
    private fun dir(context: Context) = File(Linux.rootfs(context), "root/movie")

    /** Lets these Kaggle accounts work again now: their rest is cleared (owner's request, 2026-12-13, Check connections). */
    fun clearKaggleRests(context: Context, users: List<String>) {
        for (name in listOf("kaggle_accounts.json", "kaggle_rest_why.json")) {
            val f = File(dir(context), name)
            if (!f.isFile) continue
            runCatching {
                val o = org.json.JSONObject(f.readText())
                users.forEach { o.remove(it) }
                f.writeText(o.toString())
            }
        }
    }

    private val VOICE_LIST = VOICES.joinToString("|")

    /** Step 1 of planning: title, look and the cast with fixed looks and voices. Short reply. */
    val CAST = """
        You are the director of a short live-action film made with AI tools. Read the user's idea or full script
        and set up the production. Reply with ONLY one JSON object, no prose, no code fences:
        {"title": "...", "style": "one line: era, colour grade, lens look, mood (always photorealistic live action)",
         "narrator_voice": one of $VOICE_LIST,
         "characters": [{"id": "c1", "name": "...", "voice": one of $VOICE_LIST,
           "look": "fixed visual description reused in every shot: age, ethnicity, face, hair, build, exact wardrobe"}]}
        Every character is a realistic human as the story needs, never cartoon or anime.
    """.trimIndent()

    /** Step 2 of planning, once per part of the script: the shots for that part only. */
    fun shotsPrompt(castJson: String, previous: String, notes: List<String>): String = buildString {
        append(
            """
            You are the director and cinematographer of a short live-action film made with AI tools.
            The production (title, look, cast) is fixed:
            $castJson

            You will get ONE part of the script. Turn only that part into shots. Keep its story and dialogue.
            Reply with ONLY a JSON array, no prose, no code fences. Each element:
            {"characters": ["c1"], "shot": "wide establishing | medium | close-up | over-the-shoulder | POV ...",
             "camera": "slow push in | pull out | pan left | pan right | tracking | crane up | handheld | static",
             "action": "ONE clear visible action: who does what, exact pose, framing, and where (under 80 words; preserve the script's exact details without summarizing or softening)",
             "location": "place and time of day", "speaker": "character id or narrator",
             "line": "dialogue or voiceover spoken during this shot (may be empty)", "seconds": 3-6,
             "positions": {"c1": "left", "c2": "right"}}
            Use many short shots. Keep screen direction and geography consistent with the previous shots.
            Follow the script strictly and verbatim in order: do not summarize, tone down, soften, substitute, or skip
            any action the script describes. Keep the script's exact wording for actions whenever possible. Each shot shows ONE clear
            visible action; when the script has several actions at one moment, use one shot for each.
            Every character who is in the scene at that moment is listed in "characters" and is in the frame, with
            "positions" saying where each one stands (left, center or right; keep the same sides through a scene).
            When someone speaks, they are in the shot, their face clearly visible and turned toward the camera
            (a medium shot or a close-up; with others present, a two-shot or group shot).
            Use only the character ids above. Photorealistic live action only.
            """.trimIndent(),
        )
        if (previous.isNotBlank()) append("\n\nThe previous shots ended with: ").append(previous)
        if (notes.isNotEmpty()) {
            append("\n\nThe user's directions so far (follow them):\n")
            notes.forEach { append("- ").append(it).append('\n') }
        }
    }

    /**
     * The length the person asked for ("a 15 minute video", "25 min", "1 hour", "90 seconds"), in seconds, or null.
     * Owner's request (2026-12-06): long videos are made scene by scene to that length.
     */
    fun requestedSeconds(text: String): Int? {
        val m = Regex("""(?i)\b(\d{1,3}(?:\.\d)?)\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\b""").find(text) ?: return null
        val n = m.groupValues[1].toDoubleOrNull() ?: return null
        val unit = m.groupValues[2].lowercase()
        val secs = when {
            unit.startsWith("h") -> n * 3600
            unit.startsWith("m") -> n * 60
            else -> n
        }.toInt()
        return secs.takeIf { it in 10..3 * 3600 }
    }

    /** A long video from a short idea: the story split into [count] scenes first, then each scene into shots. */
    fun scenesPrompt(count: Int, seconds: Int): String = """
        You are the director of a live-action film made with AI tools. The user gives you an idea for a film of about
        ${seconds / 60} minutes. Write its story as exactly $count scenes in order, one continuous story with a beginning,
        middle and end, each scene about ${seconds / count} seconds long. Keep the same characters and places throughout.
        Reply with ONLY a JSON array of $count strings, no prose, no code fences. Each string: one detailed scene —
        where and when, who is there, what happens step by step, and the dialogue spoken (in quotes, with who says it).
        Photorealistic live action only.
    """.trimIndent()

    /** The scenes of [scenesPrompt]'s reply. */
    fun parseScenes(raw: String): List<String> = jsonArrayIn(raw).strings().map { it.trim() }.filter { it.length > 10 }

    /** Tells the shot writer how long a scene runs, so the film comes out at the length asked for. */
    fun sceneLengthNote(seconds: Int): String =
        "This scene must last about $seconds seconds on screen: write about ${(seconds / 5).coerceIn(2, 40)} shots whose \"seconds\" add up to $seconds."

    /** Steering while filming: revise the shots that haven't been filmed yet. */
    fun revisePrompt(castJson: String, note: String): String = """
        You are the director of a short live-action film made with AI tools. The production is:
        $castJson
        The user is steering the film while it is being made. Their direction: "$note"
        You will get the shots that have NOT been filmed yet, as a JSON array. Rewrite them to follow the direction,
        keeping the story coherent. You may add, drop or change shots. Use the same JSON fields.
        Reply with ONLY one JSON object: {"reply": "one short sentence telling the user what you changed",
        "shots": [ ...the revised shots... ]}
    """.trimIndent()

    /** Split a script into parts small enough for one model reply each, on scene/paragraph boundaries. */
    fun splitScript(script: String, maxChars: Int = 2500): List<String> {
        val paras = script.replace("\r", "").split(Regex("\n\\s*\n")).map { it.trim() }.filter { it.isNotEmpty() }
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        fun flush() { if (cur.isNotBlank()) parts += cur.toString().trim(); cur.clear() }
        for (p in paras) {
            val sceneHeading = Regex("^(INT\\.|EXT\\.|INT/EXT|SCENE\\b|ACT\\b)", RegexOption.IGNORE_CASE).containsMatchIn(p)
            if (cur.isNotEmpty() && (cur.length + p.length > maxChars || (sceneHeading && cur.length > maxChars / 2))) flush()
            if (p.length > maxChars) {
                // A very long paragraph: cut on sentence ends.
                p.split(Regex("(?<=[.!?])\\s+")).forEach { sentence ->
                    if (cur.length + sentence.length > maxChars) flush()
                    cur.append(sentence).append(' ')
                }
            } else {
                cur.append(p).append("\n\n")
            }
        }
        flush()
        return parts.ifEmpty { listOf(script.trim()) }
    }

    // ---------- bible <-> JSON ----------

    private fun jsonObjectIn(raw: String): JSONObject? {
        val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
    }

    private fun jsonArrayIn(raw: String): JSONArray? {
        val start = raw.indexOf('['); val end = raw.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return runCatching { JSONArray(raw.substring(start, end + 1)) }.getOrNull()
    }

    /** Title, look and cast from step 1 (shots empty). */
    fun parseCast(raw: String): Bible? {
        val o = jsonObjectIn(raw) ?: return null
        val chars = o.optJSONArray("characters").objects().mapIndexedNotNull { idx, c ->
            val look = c.optString("look").trim()
            if (look.isBlank()) null
            else Character(
                id = c.optString("id").ifBlank { "c${idx + 1}" },
                name = c.optString("name").ifBlank { "Character ${idx + 1}" },
                look = look,
                voice = c.optString("voice").takeIf { it in VOICES } ?: VOICES[idx % VOICES.size],
            )
        }
        return Bible(
            title = o.optString("title").ifBlank { "Untitled" },
            style = o.optString("style").trim(),
            narratorVoice = o.optString("narrator_voice").takeIf { it in VOICES } ?: "onyx",
            characters = chars,
            shots = emptyList(),
        )
    }

    fun parseShots(arr: JSONArray?): List<Shot> = arr.objects().mapNotNull { s ->
        val action = s.optString("action").trim()
        val line = s.optString("line").trim()
        if (action.isBlank() && line.isBlank()) null
        else Shot(
            characters = s.optJSONArray("characters").strings(),
            shot = s.optString("shot").trim(),
            camera = s.optString("camera").trim(),
            action = action.ifBlank { line },
            location = s.optString("location").trim(),
            line = line,
            speaker = s.optString("speaker").ifBlank { "narrator" },
            seconds = s.optDouble("seconds", 4.0).takeIf { !it.isNaN() }?.coerceIn(2.0, 12.0) ?: 4.0,
            positions = s.optJSONObject("positions")?.let { o -> o.keys().asSequence().associateWith { o.optString(it) } }.orEmpty(),
        )
    }

    fun parseShots(raw: String): List<Shot> = parseShots(jsonArrayIn(raw))

    /** The steering reply: a sentence for the user plus the revised remaining shots. */
    fun parseRevision(raw: String): Pair<String, List<Shot>>? {
        val o = jsonObjectIn(raw) ?: return null
        val shots = parseShots(o.optJSONArray("shots"))
        if (shots.isEmpty()) return null
        return o.optString("reply").ifBlank { "Updated the remaining shots." } to shots
    }

    /** The cast/look part of a bible as JSON, given to the model in every later step. */
    fun castJson(b: Bible): String = JSONObject().apply {
        put("title", b.title); put("style", b.style)
        put("characters", JSONArray(b.characters.map {
            JSONObject().put("id", it.id).put("name", it.name).put("look", it.look)
        }))
    }.toString()

    fun shotsJson(shots: List<Shot>): String = JSONArray(shots.map { it.toJson() }).toString()

    private fun Shot.toJson() = JSONObject().put("characters", JSONArray(characters)).put("shot", shot).put("camera", camera)
        .put("action", action).put("location", location).put("line", line)
        .put("speaker", speaker).put("seconds", seconds).put("positions", JSONObject(positions))

    private fun Bible.toJson(): String = JSONObject().apply {
        put("title", title)
        put("style", style)
        put("narrator_voice", narratorVoice)
        put("characters", JSONArray(characters.map {
            JSONObject().put("id", it.id).put("name", it.name).put("look", it.look).put("voice", it.voice)
        }))
        put("shots", JSONArray(shots.map { it.toJson() }))
        if (refImages.isNotEmpty()) put("ref_images", JSONArray(refImages))
    }.toString(1)

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }

    // ---------- project on disk (persists across app restarts) ----------

    /** Start a new film: clear the old one, copy any user-uploaded reference images, and write the bible. */
    fun saveNewProject(context: Context, bible: Bible, refImagePaths: List<String> = emptyList()) {
        val d = dir(context)
        d.mkdirs()
        d.listFiles()?.forEach { it.deleteRecursively() }
        val savedRefs = mutableListOf<String>()
        refImagePaths.forEachIndexed { idx, p ->
            val src = File(p)
            if (src.isFile && src.length() > 0L) {
                val ext = src.extension.lowercase().takeIf { it in setOf("jpg", "jpeg", "png", "webp") } ?: "jpg"
                val name = "ref_$idx.$ext"
                runCatching { src.copyTo(File(d, name), overwrite = true); savedRefs += name }
            }
        }
        val finalBible = if (savedRefs.isNotEmpty()) bible.copy(refImages = savedRefs) else bible
        File(d, "project.json").writeText(finalBible.toJson())
    }

    /**
     * Deletes the saved film (owner's request, 2026-12-13): its plan, pictures, voices, clips and movie. The offline
     * video model (kept elsewhere) and a model download in progress stay.
     */
    fun deleteProject(context: Context) {
        dir(context).listFiles()?.filter { it.name !in setOf("offline-dl.log", "video_offline.py") }?.forEach { it.deleteRecursively() }
    }

    /** Read the saved film back (to steer it). */
    fun loadProject(context: Context): Bible? = runCatching {
        val raw = File(dir(context), "project.json").readText()
        val cast = parseCast(raw) ?: return null
        val obj = JSONObject(raw)
        cast.copy(
            shots = parseShots(obj.optJSONArray("shots")),
            refImages = obj.optJSONArray("ref_images").strings(),
        )
    }.getOrNull()

    /** Write the bible (keeps the rendered shots; the renderer re-reads it before every shot). */
    fun writeProject(context: Context, bible: Bible) {
        val f = File(dir(context), "project.json")
        val tmp = File(dir(context), "project.json.tmp")
        tmp.writeText(bible.toJson())
        tmp.renameTo(f)
    }

    /** How many shots are already filmed or being filmed right now (those can't be steered any more). */
    fun lockedShots(context: Context): Int = runCatching {
        val st = JSONObject(File(dir(context), "state.json").readText())
        val done = st.keys().asSequence().mapNotNull { it.toIntOrNull() }.maxOrNull() ?: -1
        done + 2   // the next shot may already be in progress
    }.getOrDefault(0)

    /** A shot's picture description — the same one the renderer sends to its own picture source. */
    fun shotPrompt(b: Bible, s: Shot, vertical: Boolean = false, faceFirst: Boolean = false): String {
        val chars = b.characters.associateBy { it.id }
        val present = s.characters.mapNotNull { id -> chars[id]?.let { id to it } }
        val looks = present.map { (id, c) ->
            val at = s.positions[id]?.takeIf { it.isNotBlank() }?.let { " (on the $it)" }.orEmpty()
            "${c.name}$at: ${c.look}"
        }
        val parts = mutableListOf<String>()
        if (faceFirst) parts += "Medium close shot, the face clearly visible and looking toward the camera"
        parts += listOf(s.shot, s.action)
        if (looks.isNotEmpty()) parts += "Characters (keep exactly): " + looks.joinToString("; ")
        if (present.size > 1) parts += "All ${present.size} of them fully in the frame: " + present.joinToString(", ") { it.second.name }
        if (s.location.isNotBlank()) parts += "Location: " + s.location
        if (b.style.isNotBlank()) parts += "Look: " + b.style
        parts += "real photograph, photorealistic live-action film still, real people, natural skin texture, cinematic " +
            "lighting, " + (if (vertical) "vertical 9:16 portrait frame" else "wide 16:9 landscape frame") +
            ". Not a cartoon, not anime, not a painting, not a 3D render"
        return parts.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(". ")
    }

    /** True when shot [s] has a character speaking on screen (that face must be in the picture). */
    fun speaks(s: Shot): Boolean = s.line.isNotBlank() && s.speaker in s.characters

    /** Where shot [i]'s picture goes (the renderer uses a good one that's already there). */
    fun stillFile(context: Context, i: Int): File = File(dir(context), "s$i.jpg")

    fun hasProject(context: Context): Boolean = File(dir(context), "project.json").exists()

    /**
     * What has been made so far for each shot (owner's request, 2026-12-07): its picture, its moving clip from
     * Kaggle / Hugging Face before lip-sync, and its finished clip — only files that are complete (the finished clip
     * counts once the renderer has recorded it).
     */
    /** [preview]: a tiny moving preview Kaggle sent while its run goes on (owner's request, 2026-12-13). */
    data class ShotFiles(val i: Int, val still: File?, val raw: File?, val clip: File?, val status: String, val preview: File? = null)

    fun shotFiles(context: Context): List<ShotFiles> {
        val d = dir(context)
        val count = runCatching { JSONObject(File(d, "project.json").readText()).optJSONArray("shots")?.length() ?: 0 }.getOrDefault(0)
        val state = runCatching { JSONObject(File(d, "state.json").readText()) }.getOrNull()
        return (0 until count).map { i ->
            val status = state?.optJSONObject(i.toString())?.optString("status").orEmpty()
            fun ok(name: String, min: Long) = File(d, name).takeIf { it.isFile && it.length() >= min }
            ShotFiles(
                i = i,
                still = ok("s$i.jpg", 15_000) ?: ok("s$i.preview.jpg", 1_000),
                raw = ok("s$i.raw.mp4", 10_000),
                clip = if (status in setOf("motion", "talk", "still")) ok("s$i.mp4", 10_000) else null,
                status = status,
                preview = ok("s$i.preview.mp4", 1_000),
            )
        }
    }

    fun projectTitle(context: Context): String? = runCatching {
        JSONObject(File(dir(context), "project.json").readText()).optString("title")
    }.getOrNull()

    fun summary(context: Context): Summary? = runCatching {
        val o = JSONObject(File(dir(context), "summary.json").readText())
        Summary(o.optInt("shots"), o.optDouble("seconds"), o.optInt("motion"), o.optInt("still"), o.optInt("missing"))
    }.getOrNull()

    // ---------- tools + render ----------

    suspend fun toolsReady(context: Context): Boolean =
        Shell.run(
            context,
            "command -v ffmpeg >/dev/null && command -v curl >/dev/null && command -v python3 >/dev/null && echo yes || echo no",
            60_000,
        ).stdout.contains("yes")

    suspend fun installTools(context: Context, log: (String) -> Unit): Boolean {
        log("Installing ffmpeg + python (one-time)…")
        val r = Shell.run(
            context,
            "apt-get update >/dev/null 2>&1; apt-get install -y ffmpeg curl python3 >/dev/null 2>&1; " +
                "command -v ffmpeg >/dev/null 2>&1 && command -v python3 >/dev/null 2>&1 && echo ARIN_OK || echo ARIN_FAIL",
            timeoutMs = 20 * 60_000L,
        )
        val ok = r.stdout.contains("ARIN_OK")
        log(if (ok) "Tools ready ✓" else "Couldn't install ffmpeg/python.")
        return ok
    }

    private fun b64(s: String): String =
        android.util.Base64.encodeToString(s.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)

    /**
     * Launch (or resume) the renderer in the background. [motion] = only upgrade still shots to real motion.
     * The HF token is passed in the environment, never written to disk.
     */
    /** The default talking (lip-sync) Space: picture + voice -> the character speaking. Changeable in Movie Maker. */
    const val DEFAULT_TALK_SPACE = "Madras1/sadtalker-api"
    const val LTX_LORA_DEFAULT = "https://huggingface.co/Lightricks/LTX-2.3/blob/main/ltx-2.3-22b-distilled-lora-384-1.1.safetensors"
    const val LTX_LORA_WEIGHT_DEFAULT = 0.8

    suspend fun startRender(context: Context, hfToken: String, space: String, subtitles: Boolean, motion: Boolean,
                            talk: Boolean = false, talkSpace: String = "", pictures: String = "", format: String = "16:9",
                            kaggleAccounts: List<Pair<String, String>> = emptyList(), use: Set<String> = emptySet(),
                            modal: Pair<String, String>? = null, wan21SexLoraUrl: String = "",
                            ltxLora: String = LTX_LORA_DEFAULT, ltxLoraWeight: String = LTX_LORA_WEIGHT_DEFAULT.toString(),
                            hfOn: Boolean = true, customService: Triple<String, String, String>? = null): Boolean {
        val d = dir(context)
        if (!File(d, "project.json").exists()) return false
        context.assets.open("movie-render.py").use { input -> File(d, "render.py").outputStream().use { input.copyTo(it) } }
        // Talking offline on the phone (Wav2Lip), used when no Hugging Face token has free time left.
        context.assets.open("movie-talk-offline.py").use { input -> File(d, "talk_offline.py").outputStream().use { input.copyTo(it) } }
        // The job that runs on Kaggle's free GPUs (moving and speaking shots).
        context.assets.open("movie-kaggle-job.py").use { input -> File(d, "kaggle_job.py").outputStream().use { input.copyTo(it) } }
        // Modal (owner's request, 2026-12-14): the Kaggle job on Modal's GPU.
        context.assets.open("movie-modal-app.py").use { input -> File(d, "modal_app.py").outputStream().use { input.copyTo(it) } }
        // Wan 2.1 cloud LoRA configuration (the Sex helper direct URL is user-supplied in this JSON file).
        if (!File(d, "wan21-lora-config.json").exists()) {
            context.assets.open("wan21-lora-config.json").use { input -> File(d, "wan21-lora-config.json").outputStream().use { input.copyTo(it) } }
        }
        // Wan 2.2 A14B NSFW LoRA configuration (High-noise + Low-noise pair, direct Hugging Face URLs, no login).
        if (!File(d, "wan22-a14b-lora-config.json").exists()) {
            context.assets.open("wan22-a14b-lora-config.json").use { input -> File(d, "wan22-a14b-lora-config.json").outputStream().use { input.copyTo(it) } }
        }
        // Moving shots made offline on the phone (Wan 2.2 Turbo), for the Offline and Both video engines (2026-12-13).
        context.assets.open("movie-video-offline.py").use { input -> File(d, "video_offline.py").outputStream().use { input.copyTo(it) } }
        // Only the models switched on in Movie Maker are used (owner's request, 2026-12-13).
        val env = "ARIN_USE=${use.filter { Regex("[a-z0-9_]+").matches(it) }.sorted().joinToString(",")} " + "ARIN_HF_TOKEN=\"$(echo '${b64(hfToken)}' | base64 -d)\" " +
            "ARIN_SPACE=\"$(echo '${b64(space)}' | base64 -d)\" " +
            "ARIN_SUBS=${if (subtitles) 1 else 0} ARIN_MODE=${if (motion) "motion" else "render"} " +
            "ARIN_TALK=${if (talk) 1 else 0} ARIN_TALK_SPACE=\"$(echo '${b64(talkSpace)}' | base64 -d)\" " +
            "ARIN_PICTURES=${if (pictures == "perchance" || pictures == "kaggle") pictures else "any"} " +
            "ARIN_FORMAT=${if (format == "9:16") "9:16" else "16:9"} " +
            "ARIN_KAGGLE=${if (kaggleAccounts.isNotEmpty()) 1 else 0} " +
            "ARIN_MODAL=${if (modal != null) 1 else 0} " +
            "ARIN_MODAL_TOKEN_ID=\"$(echo '${b64(modal?.first.orEmpty())}' | base64 -d)\" " +
            "ARIN_MODAL_TOKEN_SECRET=\"$(echo '${b64(modal?.second.orEmpty())}' | base64 -d)\" " +
            "ARIN_WAN21_SEX_LORA_URL=\"$(echo '${b64(wan21SexLoraUrl)}' | base64 -d)\" " +
            "ARIN_LTX_LORA_URL=\"$(echo '${b64(ltxLora.trim())}' | base64 -d)\" " +
            "ARIN_LTX_LORA_WEIGHT=\"$(echo '${b64(ltxLoraWeight.trim().replace(',', '.'))}' | base64 -d)\" " +
            "ARIN_HF=${if (hfOn) 1 else 0} " +
            "ARIN_CUSTOM=${if (customService != null && customService.second.isNotBlank()) 1 else 0} " +
            "ARIN_CUSTOM_NAME=\"$(echo '${b64(customService?.first.orEmpty().trim())}' | base64 -d)\" " +
            "ARIN_CUSTOM_URL=\"$(echo '${b64(customService?.second.orEmpty().trim())}' | base64 -d)\" " +
            "ARIN_CUSTOM_KEY=\"$(echo '${b64(customService?.third.orEmpty().trim())}' | base64 -d)\" " +
            "ARIN_KAGGLE_ACCOUNTS=\"$(echo '${b64(JSONArray(kaggleAccounts.map { JSONObject().put("user", it.first).put("key", it.second) }).toString())}' | base64 -d)\""
        val r = Shell.run(
            context,
            // The old renderer ends with everything it started (its whole process group, and any phone video engine
            // still running), so two never run at once (fixed 2026-12-13).
            "cd $DIR && for p in \$(pgrep -f 'movie/[r]ender.py'); do kill -9 -- -\$p 2>/dev/null; done; " +
                "pkill -f 'movie/[r]ender.py' 2>/dev/null; pkill -f '[m]ovie-offline-video/sdcpp/build/bin/sd-cli' 2>/dev/null; " +
                "rm -f progress; " +
                "$env setsid python3 $DIR/render.py >/dev/null 2>&1 & echo started",
            60_000,
        )
        return r.stdout.contains("started")
    }

    suspend fun stop(context: Context) {
        // The renderer and its Kaggle helpers (live log readers, uploads): a Kaggle run itself keeps going on Kaggle
        // and is picked up on Resume.
        // Stop at once (owner's request, 2026-12-13): the renderer was started with setsid, so its whole process group —
        // downloads, Wav2Lip, Piper, ffmpeg, the phone video engine — ends with it. Saved progress stays (saves are atomic).
        Shell.run(context, "for p in \$(pgrep -f 'movie/[r]ender.py'); do kill -9 -- -\$p 2>/dev/null; done; " +
            "pkill -f 'movie/[r]ender.py' 2>/dev/null; pkill -f '[k]aggle kernels' 2>/dev/null; " +
            "pkill -f '[k]aggle datasets' 2>/dev/null; " +
            // The offline video engine (Wan 2.2 Turbo on the phone) and its one-time setup.
            "pkill -f 'movie/[v]ideo_offline.py' 2>/dev/null; pkill -f '[m]ovie-offline-video/' 2>/dev/null; echo ok", 30_000)
    }

    // ---- The offline video model (Wan 2.2 Turbo) downloaded on its own, with progress. Wan 2.1 and its LoRAs are cloud-only. ----
    private const val OFFLINE_HOME = "/root/.arin/movie-offline-video"
    /** Every model file and its exact size, for the overall progress. */
    val OFFLINE_FILES = linkedMapOf(
        "turbo.gguf" to ("Wan 2.2 Turbo video model" to 3_437_927_136L),
        "umt5.gguf" to ("UMT5 text encoder" to 3_655_145_312L),
        "wan2.2_vae.safetensors" to ("Wan 2.2 video decoder" to 1_409_400_960L),
    )

    data class OfflineDownload(val running: Boolean, val ready: Boolean, val text: String, val fraction: Float?, val failed: Boolean)

    private fun copyOfflineScript(context: Context) {
        val d = dir(context).apply { mkdirs() }
        context.assets.open("movie-video-offline.py").use { input -> File(d, "video_offline.py").outputStream().use { input.copyTo(it) } }
    }

    suspend fun offlineVideoReady(context: Context): Boolean {
        copyOfflineScript(context)
        // Both offline video models (Wan 2.2 Turbo and Wan 2.1 1.3B + its two helper LoRAs) are checked.
        return Shell.run(context, "python3 $DIR/video_offline.py $OFFLINE_HOME --check all 2>/dev/null", 60_000).stdout.contains("ARIN_READY")
    }

    suspend fun startOfflineVideoDownload(context: Context): Boolean {
        copyOfflineScript(context)
        val r = Shell.run(context, "cd $DIR && pkill -f 'movie/[v]ideo_offline.py .*--download' 2>/dev/null; rm -f offline-dl.log; " +
            "setsid python3 $DIR/video_offline.py $OFFLINE_HOME --download > $DIR/offline-dl.log 2>&1 & echo started", 60_000)
        return r.stdout.contains("started")
    }

    suspend fun offlineVideoDownloadStatus(context: Context): OfflineDownload {
        val r = Shell.run(context,
            "cd $DIR 2>/dev/null && grep '^ARIN_PROGRESS download' offline-dl.log 2>/dev/null | " +
                "awk '{last[\$5]=\$0} END {for (k in last) print last[k]}'; " +
                "grep '^ARIN_PROGRESS build' offline-dl.log 2>/dev/null | tail -n 1; " +
                "grep '^ARIN_PROGRESS engine' offline-dl.log 2>/dev/null | tail -n 1; " +
                "grep -E '^ARIN_(STATUS|READY)' offline-dl.log 2>/dev/null | tail -n 2; echo '@@'; " +
                "pgrep -f 'movie/[v]ideo_offline.py .*--download' >/dev/null && echo RUN || echo IDLE; echo '@@'; " +
                "grep -v '^ARIN_PROGRESS' offline-dl.log 2>/dev/null | tail -n 6", 30_000)
        // The check itself didn't answer (Linux busy): unknown, not stopped — the caller asks again.
        if (!r.stdout.contains("@@")) return OfflineDownload(true, false, "", null, false)
        val parts = r.stdout.split("@@")
        val lines = parts[0].lines().map { it.trim() }.filter { it.isNotEmpty() }
        val running = parts.getOrNull(1).orEmpty().contains("RUN")
        // When it stopped: the log's last lines, so the reason shows on the screen.
        val tail = parts.getOrNull(2).orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(4).joinToString(" · ")
        val ready = lines.any { it == "ARIN_READY" }
        val done = mutableMapOf<String, Long>()
        var current: String? = null
        var build: Int? = null
        var engine: Pair<Long, Long>? = null   // the ready-made engine's download (bytes done, total)
        for (l in lines) {
            val p = l.split(" ")
            if (p.size >= 5 && p[1] == "download") { done[p[4]] = p[2].toLongOrNull() ?: 0L; if ((p[2].toLongOrNull() ?: 0L) < (p[3].toLongOrNull() ?: 1L)) current = p[4] }
            if (p.size >= 4 && p[1] == "build") build = p[2].toIntOrNull()
            if (p.size >= 4 && p[1] == "engine") engine = (p[2].toLongOrNull() ?: 0L) to (p[3].toLongOrNull() ?: 0L)
        }
        val status = lines.lastOrNull { it.startsWith("ARIN_STATUS ") }?.removePrefix("ARIN_STATUS ").orEmpty()
        val total = OFFLINE_FILES.values.sumOf { it.second }
        val got = OFFLINE_FILES.keys.sumOf { minOf(done[it] ?: 0L, OFFLINE_FILES.getValue(it).second) }
        fun gb(b: Long) = "%.2f".format(b / 1_000_000_000.0)
        return when {
            ready -> OfflineDownload(false, true, "Offline video model ready ✓", 1f, false)
            done.isNotEmpty() -> {
                val name = current ?: done.keys.last()
                val (label, size) = OFFLINE_FILES[name] ?: (name to 0L)
                OfflineDownload(running, false,
                    "$label ($name): ${gb(done[name] ?: 0L)} / ${gb(size)} GB · overall ${gb(got)} / ${gb(total)} GB (${got * 100 / total}%)" +
                        (if (!running) " — stopped" + (if (tail.isNotBlank()) ": $tail" else "") else ""),
                    got.toFloat() / total, !running)
            }
            engine != null && build == null -> {
                val (d, t) = engine!!
                OfflineDownload(running, false, "Downloading the engine (ready-made for phones): ${d / 1_048_576} / ${t / 1_048_576} MB" +
                    (if (!running) " — stopped" + (if (tail.isNotBlank()) ": $tail" else "") else ""),
                    if (t > 0) d.toFloat() / t else null, !running)
            }
            build != null -> OfflineDownload(running, false, "Building the engine on the phone (stable-diffusion.cpp): $build%" +
                (if (!running) " — stopped" + (if (tail.isNotBlank()) ": $tail" else "") else ""), build!! / 100f, !running)
            else -> OfflineDownload(running, false,
                if (running) status.ifBlank { "Starting…" }
                else "The download stopped" + (if (tail.isNotBlank()) ": $tail" else " before it could start (no log was written)."),
                null, !running)
        }
    }

    suspend fun stopOfflineVideoDownload(context: Context) {
        Shell.run(context, "for p in \$(pgrep -f 'movie/[v]ideo_offline.py .*--download'); do kill -- -\$p 2>/dev/null; kill \$p 2>/dev/null; done; echo ok", 30_000)
    }

    enum class State { Idle, Running, Done, Partial, Failed }

    /** Reads the renderer's progress file: last few lines + overall state. */
    suspend fun status(context: Context): Pair<State, List<String>> {
        val r = Shell.run(
            context,
            "cd $DIR 2>/dev/null && tail -n 60 progress 2>/dev/null; echo '@@'; pgrep -f 'movie/[r]ender.py' >/dev/null && echo RUN || echo IDLE",
            30_000,
        ).stdout
        // The check got no answer (the phone busy, e.g. the video engine on every core): still running, not stopped
        // (fixed 2026-12-13 — a missed check had restarted a running film).
        if (!r.contains("@@") || !(r.contains("RUN") || r.contains("IDLE"))) return State.Running to emptyList()
        val lines = r.substringBefore("@@").lines().map { it.trim() }.filter { it.isNotEmpty() }
        val running = r.substringAfter("@@").contains("RUN")
        val last = lines.lastOrNull().orEmpty()
        val state = when {
            last == "DONE" -> State.Done
            last == "DONE_PARTIAL" -> State.Partial
            last == "FAILED" -> State.Failed
            running -> State.Running
            else -> State.Idle   // e.g. Arin was closed mid-render: Resume picks up where it stopped
        }
        return state to lines.filter { it !in setOf("DONE", "DONE_PARTIAL", "FAILED") }
    }

    private fun outputFile(context: Context): File = File(dir(context), "movie.mp4")

    fun hasMovie(context: Context): Boolean = outputFile(context).let { it.exists() && it.length() > 1000 }

    private fun exportCopy(context: Context, name: String): android.net.Uri? {
        val src = outputFile(context)
        if (!src.exists() || src.length() < 1000) return null
        val out = File(File(context.cacheDir, "movies").apply { mkdirs() }, name)
        runCatching { src.copyTo(out, overwrite = true) }.getOrElse { return null }
        return FileProvider.getUriForFile(context, context.packageName + ".files", out)
    }

    /** Copy the finished movie to a shareable cache file and open it in a video player. */
    fun play(context: Context): Boolean {
        val uri = exportCopy(context, "arin-movie-${System.currentTimeMillis()}.mp4") ?: return false
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    /** Copy the finished movie out so it can be shared to other apps. */
    fun shareIntent(context: Context): Intent? {
        val uri = exportCopy(context, "arin-movie.mp4") ?: return null
        return Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
