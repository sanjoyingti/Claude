package com.arin.games

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The game-development skills of the Games tab: github.com/gamedev-skills/awesome-gamedev-agent-skills, adapted so they
 * work for building games on a phone (each SKILL.md gets an "On Arin" note; the skill's own text is kept unchanged).
 * A copy comes with Arin (assets/gamedev-skills); "Update" downloads the newest one from GitHub and adapts it the same way.
 */
object GameSkills {
    const val REPO = "https://github.com/gamedev-skills/awesome-gamedev-agent-skills"
    private const val ZIP = "https://codeload.github.com/gamedev-skills/awesome-gamedev-agent-skills/zip/refs/heads/main"
    private const val ASSETS = "gamedev-skills"
    private const val MARK = "<!-- ARIN-MOBILE:"
    private const val FROM = "installed-from.txt"

    data class Skill(
        val id: String,
        val category: String,
        val path: String,
        val description: String,
        val note: String,
        val engine: String,
    )

    fun dir(c: Context) = File(c.filesDir, "gamedev-skills")

    @Volatile private var cached: Pair<Long, List<Skill>>? = null

    /** Copies the skills that come with Arin onto the phone the first time, and again when Arin brings a newer copy. */
    suspend fun ensureInstalled(c: Context): Unit = withContext(Dispatchers.IO) {
        val app = c.applicationContext
        val bundled = runCatching { app.assets.open("$ASSETS/index.json").bufferedReader().use { JSONObject(it.readText()).optString("commit") } }.getOrDefault("")
        val from = runCatching { File(dir(app), FROM).readText().trim() }.getOrDefault("")
        val ok = File(dir(app), "index.json").exists()
        // A copy downloaded from GitHub is kept (it's at least as new as Arin's); Arin's own copy is replaced when it changes.
        if (ok && (from.startsWith("github:") || from == "bundled:$bundled")) return@withContext
        val tmp = File(app.filesDir, "gamedev-skills.new").apply { deleteRecursively() }
        copyAsset(app, ASSETS, tmp)
        File(tmp, FROM).writeText("bundled:$bundled")
        swap(app, tmp)
    }

    private fun copyAsset(c: Context, path: String, to: File) {
        val kids = c.assets.list(path).orEmpty()
        if (kids.isEmpty()) {
            to.parentFile?.mkdirs()
            c.assets.open(path).use { i -> to.outputStream().use { i.copyTo(it) } }
        } else {
            to.mkdirs()
            kids.forEach { copyAsset(c, "$path/$it", File(to, it)) }
        }
    }

    private fun swap(c: Context, fresh: File) {
        val old = File(c.filesDir, "gamedev-skills.old").apply { deleteRecursively() }
        val cur = dir(c)
        if (cur.exists() && !cur.renameTo(old)) cur.deleteRecursively()
        if (!fresh.renameTo(cur)) { fresh.copyRecursively(cur, overwrite = true); fresh.deleteRecursively() }
        old.deleteRecursively()
        cached = null
    }

    /** Where the installed copy came from, for the Skills panel. */
    fun source(c: Context): String {
        val from = runCatching { File(dir(c), FROM).readText().trim() }.getOrDefault("")
        val idx = runCatching { JSONObject(File(dir(c), "index.json").readText()) }.getOrNull()
        return when {
            from.startsWith("github:") -> "Downloaded from GitHub on " + from.removePrefix("github:")
            idx != null -> "Came with Arin (GitHub version of " + idx.optString("date").ifBlank { "?" } + ")"
            else -> "Not installed yet"
        }
    }

    /** Every installed skill. */
    fun catalog(c: Context): List<Skill> {
        val f = File(dir(c), "index.json")
        val stamp = if (f.exists()) f.lastModified() else 0L
        cached?.let { (t, list) -> if (t == stamp && list.isNotEmpty()) return list }
        val text = runCatching { f.readText() }.getOrNull()
            ?: runCatching { c.assets.open("$ASSETS/index.json").bufferedReader().use { it.readText() } }.getOrNull()
            ?: return emptyList()
        val arr = runCatching { JSONObject(text).optJSONArray("skills") }.getOrNull() ?: JSONArray()
        val list = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Skill(o.optString("id"), o.optString("category"), o.optString("path"), o.optString("description"), o.optString("note"), o.optString("engine"))
        }
        cached = stamp to list
        return list
    }

    /** A skill's SKILL.md (the installed copy, or the one inside Arin). */
    fun read(c: Context, s: Skill): String =
        runCatching { File(dir(c), s.path).readText() }.getOrNull()
            ?: runCatching { c.assets.open("$ASSETS/${s.path}").bufferedReader().use { it.readText() } }.getOrDefault("")

    /** Downloads the newest skills from GitHub and adapts them for Arin. Returns a problem, or null when it worked. */
    suspend fun update(c: Context, onStep: (String) -> Unit): String? = withContext(Dispatchers.IO) {
        val app = c.applicationContext
        runCatching { ensureInstalled(app) }
        val zip = File(app.cacheDir, "gamedev-skills.zip")
        val tmp = File(app.filesDir, "gamedev-skills.new").apply { deleteRecursively(); mkdirs() }
        try {
            onStep("Downloading the skills from GitHub…")
            val req = okhttp3.Request.Builder().url(ZIP).build()
            com.arin.builder.Http.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@withContext "GitHub answered ${r.code} — try again later."
                r.body?.byteStream()?.use { i -> zip.outputStream().use { i.copyTo(it) } } ?: return@withContext "GitHub sent an empty file."
            }
            onStep("Unpacking…")
            var count = 0
            java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val rel = e.name.substringAfter('/', "")
                    val keep = rel.startsWith("skills/") || rel.startsWith("router/") || rel == "LICENSE" || rel == "NOTICE"
                    if (e.isDirectory || !keep || rel.contains("..")) continue
                    val out = File(tmp, rel)
                    out.parentFile?.mkdirs()
                    out.outputStream().use { z.copyTo(it) }
                    count++
                }
            }
            if (count == 0 || !File(tmp, "router/SKILL.md").exists()) return@withContext "The download didn't contain the skills (the repository may have moved)."
            onStep("Adapting the skills for Arin…")
            // The notes Arin adds (and the engine names) come from the installed copy, so both copies say the same.
            File(dir(app), "arin").takeIf { it.exists() }?.copyRecursively(File(tmp, "arin"), overwrite = true)
                ?: copyAsset(app, "$ASSETS/arin", File(tmp, "arin"))
            runCatching { File(dir(app), "ARIN-ADAPTATION.md").copyTo(File(tmp, "ARIN-ADAPTATION.md"), overwrite = true) }
            val notes = File(tmp, "arin/notes").listFiles().orEmpty().associate { it.nameWithoutExtension to it.readText().trim() }
            val engines = runCatching { JSONObject(File(tmp, "arin/engines.json").readText()) }.getOrNull() ?: JSONObject()
            val skills = JSONArray()
            tmp.walkTopDown().filter { it.isFile && it.name == "SKILL.md" }.sortedBy { it.path }.forEach { f ->
                val rel = f.relativeTo(tmp).path.replace(File.separatorChar, '/')
                val raw = f.readText()
                val (key, engine) = noteFor(rel, engines)
                val note = notes[key] ?: notes["neutral"].orEmpty()
                f.writeText(adapt(raw, note.replace("{ENGINE}", engine)))
                val (name, desc) = frontMatter(raw)
                val parts = rel.split('/')
                skills.put(JSONObject().put("id", name.ifBlank { parts.getOrElse(parts.size - 2) { rel } })
                    .put("category", if (parts[0] == "router") "router" else parts.getOrElse(1) { "" })
                    .put("path", rel).put("description", desc).put("note", key).put("engine", engine).put("size", raw.length))
            }
            val date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
            File(tmp, "index.json").writeText(JSONObject().put("source", REPO).put("commit", "main").put("date", date).put("skills", skills).toString(1))
            File(tmp, FROM).writeText("github:$date")
            swap(app, tmp)
            onStep("Updated: ${skills.length()} skills")
            null
        } catch (e: Exception) {
            tmp.deleteRecursively()
            "Couldn't update the skills: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            zip.delete()
        }
    }

    private val desktopCats = setOf("godot", "unity", "unreal", "ebitengine")

    /** Which note a skill gets (same rules as when Arin's own copy was made). */
    private fun noteFor(rel: String, engines: JSONObject): Pair<String, String> {
        val parts = rel.split('/')
        if (parts[0] == "router") return "router" to ""
        val cat = parts.getOrElse(1) { "" }
        val skill = parts.getOrElse(2) { "" }
        return when {
            cat == "web-engines" -> "web" to ""
            cat in desktopCats -> "desktop-engine" to engines.optString(cat, cat)
            cat == "other-engines" -> "desktop-engine" to engines.optString(skill.substringBefore('-'), skill)
            cat == "workflows" -> "workflow" to ""
            else -> "neutral" to ""
        }
    }

    private fun adapt(text: String, note: String): String {
        if (text.contains(MARK)) return text
        val block = "$MARK added by Arin (Games tab) so this skill works on a phone. The original skill follows unchanged. -->\n" +
            "> **On Arin (phone only, no desktop):** $note\n<!-- /ARIN-MOBILE -->\n\n"
        val m = Regex("""(?s)\A---\n.*?\n---\n""").find(text)
        return if (m != null) text.substring(0, m.range.last + 1) + "\n" + block + text.substring(m.range.last + 1).trimStart('\n')
        else block + text
    }

    private fun frontMatter(text: String): Pair<String, String> {
        val m = Regex("""(?s)\A---\n(.*?)\n---\n""").find(text) ?: return "" to ""
        val lines = m.groupValues[1].split('\n')
        var name = ""
        var desc = ""
        var i = 0
        while (i < lines.size) {
            val l = lines[i]
            if (l.startsWith("name:")) name = l.removePrefix("name:").trim().trim('"', '\'')
            else if (l.startsWith("description:")) {
                val v = l.removePrefix("description:").trim()
                if (v in setOf(">", "|", ">-", "|-")) {
                    val parts = mutableListOf<String>()
                    i++
                    while (i < lines.size && (lines[i].startsWith(" ") || lines[i].isBlank())) { parts += lines[i].trim(); i++ }
                    desc = parts.filter { it.isNotEmpty() }.joinToString(" ")
                    continue
                }
                desc = v.trim('"', '\'')
            }
            i++
        }
        return name to desc
    }

    // ---- choosing the skills for a game ----

    /** Words that point at a skill (beyond the words of its own name). */
    private val keywords = mapOf(
        "ai-behavior-trees-utility-ai" to listOf("behavior tree", "behaviour tree", "utility ai", "smart enemies", "boss ai"),
        "audio-design" to listOf("sound", "music", "audio", "sfx"),
        "camera-systems" to listOf("camera", "screen shake", "follow the player"),
        "create-game-assets" to listOf("sprite", "pixel art", "artwork", "graphics", "assets", "characters look"),
        "dialogue-systems" to listOf("dialogue", "dialog", "conversation", "story", "quest text"),
        "game-ai" to listOf("enemy", "enemies", "npc", "pathfinding", "chase", "zombie"),
        "game-feel" to listOf("juice", "game feel", "polish", "satisfying", "screen shake", "particles"),
        "game-ui-ux" to listOf("menu", "hud", "score", "health bar", "inventory", "pause", "settings screen"),
        "input-systems" to listOf("controls", "touch", "joystick", "gamepad", "controller", "swipe", "keyboard"),
        "level-design" to listOf("level", "levels", "stage", "map", "world"),
        "performance-optimization" to listOf("lag", "slow", "fps drop", "performance", "optimiz", "optimis"),
        "physics-tuning" to listOf("physics", "gravity", "collision", "bounce", "ragdoll"),
        "procedural-gen" to listOf("procedural", "random level", "generated", "infinite", "endless"),
        "save-systems" to listOf("save", "high score", "highscore", "progress", "checkpoint", "load game"),
        "shader-programming" to listOf("shader", "glow", "bloom", "neon", "post-process"),
        "card-game" to listOf("card", "deck", "solitaire", "poker", "blackjack"),
        "fps-shooter" to listOf("fps", "shooter", "first-person", "first person", "shooting", "gun"),
        "platformer" to listOf("platformer", "jump", "mario", "celeste", "side-scroller", "side scroller"),
        "puzzle" to listOf("puzzle", "match-3", "match 3", "sokoban", "tetris", "2048", "sudoku", "block"),
        "roguelike" to listOf("roguelike", "roguelite", "dungeon", "permadeath"),
        "rpg" to listOf("rpg", "role-playing", "role playing", "quest", "level up", "xp", "inventory"),
        "survival-crafting" to listOf("survival", "crafting", "minecraft", "base building"),
        "tower-defense" to listOf("tower defense", "tower defence", "tower-defense", "waves"),
        "visual-novel" to listOf("visual novel", "story game", "branching story", "choices"),
        "prototype-fast" to listOf("prototype", "quick game", "simple game", "small game"),
        "game-jam" to listOf("game jam"),
        "itch-publish" to listOf("itch"),
        "steam-publish" to listOf("steam"),
        "game-docs" to listOf("design document", "gdd"),
        "phaser-arcade-physics" to listOf("platformer", "jump", "collision", "arcade", "physics"),
        "pixijs-rendering" to listOf("pixi"),
        "threejs-materials-lighting" to listOf("lighting", "material", "shadows"),
        "threejs-gltf-loading" to listOf("gltf", "glb", "3d model"),
    )

    private val threeD = Regex("""(?i)\b(3d|3-d|three\.?js|first[- ]person|fps|open world|racing 3d|voxel)\b""")
    private val engineNames = mapOf(
        "godot" to "godot", "unity" to "unity", "unreal" to "unreal", "ebitengine" to "ebiten",
        "bevy" to "bevy", "defold" to "defold", "love2d" to "love2d", "pygame" to "pygame", "roblox" to "roblox",
    )

    /** The skills that fit [text] best: the engine for the target first, then genre and discipline skills. */
    fun pick(c: Context, text: String, target: String, max: Int): List<Skill> {
        val all = catalog(c)
        val t = text.lowercase()
        val stackId = when {
            target == "android" && Regex("""(?i)\bnative kotlin\b|\bkotlin canvas\b""").containsMatchIn(t) -> ""
            threeD.containsMatchIn(t) -> "threejs-scene-setup"
            Regex("""(?i)\bpixi""").containsMatchIn(t) -> "pixijs-rendering"
            else -> "phaser-core"
        }
        val scored = all.filter { it.category != "router" && it.id != stackId }.map { s ->
            var score = 0
            s.id.split('-').filter { it.length > 3 && it !in setOf("core", "systems", "game", "games", "design", "rendering", "setup") }
                .forEach { w -> if (t.contains(w)) score += 3 }
            keywords[s.id]?.forEach { k -> if (t.contains(k)) score += 4 }
            // An engine's own skills only when the owner names that engine (for its ideas; Arin doesn't build with it).
            val engineKey = if (s.category == "other-engines") s.id.substringBefore('-') else s.category
            engineNames[engineKey]?.let { name -> if (!t.contains(name)) score = 0 }
            // The 2D physics skill goes with Phaser only.
            if (s.id == "phaser-arcade-physics" && stackId != "phaser-core") score = 0
            if (s.id.startsWith("threejs-") && stackId != "threejs-scene-setup") score = 0
            s to score
        }.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
        val stack = all.firstOrNull { it.id == stackId }
        return (listOfNotNull(stack) + scored).take(max)
    }

    /** One skill for a prompt: its text without the front matter, cut to [limit] characters. */
    fun excerpt(c: Context, s: Skill, limit: Int): String {
        val body = read(c, s).replace(Regex("""(?s)\A---\n.*?\n---\n"""), "").trim()
        val cut = if (body.length <= limit) body else body.take(limit).substringBeforeLast('\n') + "\n…(rest of this skill left out)"
        return "### SKILL: ${s.id} (${s.category})\n$cut"
    }

    /** The guide a build gets: how to make the game for [target] in Arin, plus the skills that fit this game. */
    fun buildGuide(c: Context, conversation: String, target: String): String {
        val head = if (target == "android") runCatching { c.assets.open("games/android-guide.md").bufferedReader().use { it.readText() } }.getOrDefault("") else ""
        val skills = pick(c, conversation, target, 3).joinToString("\n\n") { excerpt(c, it, 7_000) }
        return (head + "\n" + skills).trim()
    }

    /** The skills part of the designer's instructions: the whole catalog in one line each, and the best-fitting skills. */
    fun designerParts(c: Context, conversation: String, target: String): Pair<String, String> {
        val catalog = catalog(c).filter { it.category != "router" }.groupBy { it.category }.entries.joinToString("\n") { (cat, list) ->
            "- $cat: " + list.joinToString(", ") { it.id }
        }
        val skills = pick(c, conversation, target.ifBlank { "android" }, 2).joinToString("\n\n") { excerpt(c, it, 6_000) }
        return catalog to skills
    }
}
