package com.arin.media

import com.arin.builder.Http
import com.arin.data.MediaItem

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import java.net.URLEncoder

/** Finds images and videos on the web (no API key needed). */
object MediaSearch {
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130 Mobile Safari/537.36"

    private suspend fun get(url: String, referer: String? = null): String? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", UA)
                .apply { if (referer != null) header("Referer", referer) }
                .header("Accept-Language", "en-US,en;q=0.9").build()
            Http.client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
        }.getOrNull()
    }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull

    suspend fun images(query: String, limit: Int = 8): List<MediaItem> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        // DuckDuckGo image search needs a short-lived token from its search page first.
        // ZERO-RESTRICTION: p=-1 disables DuckDuckGo safe search.
        val page = get("https://duckduckgo.com/?q=$q&iax=images&ia=images")
        val vqd = page?.let { Regex("vqd=[\"']?([\\d-]+)").find(it)?.groupValues?.get(1) }
        if (vqd != null) {
            val json = get("https://duckduckgo.com/i.js?l=wt-wt&o=json&q=$q&vqd=$vqd&f=,,,,,&p=-1", referer = "https://duckduckgo.com/")
            val results = runCatching { Http.json.parseToJsonElement(json!!).jsonObject["results"] as? JsonArray }.getOrNull()
            val items = results.orEmpty().mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val image = o.str("image") ?: return@mapNotNull null
                MediaItem(
                    video = false,
                    url = image,
                    thumb = o.str("thumbnail") ?: image,
                    title = o.str("title").orEmpty(),
                    source = o.str("url").orEmpty(),
                )
            }.filter { it.url.startsWith("https://") || it.thumb.startsWith("https://") }
            if (items.isNotEmpty()) return items.take(limit)
        }
        // Fallback: Wikimedia Commons.
        val wiki = get(
            "https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search&gsrnamespace=6" +
                "&gsrlimit=$limit&gsrsearch=$q&prop=imageinfo&iiprop=url&iiurlwidth=480",
        ) ?: return emptyList()
        val pages = runCatching {
            (Http.json.parseToJsonElement(wiki).jsonObject["query"] as? JsonObject)?.get("pages") as? JsonObject
        }.getOrNull() ?: return emptyList()
        return pages.values.mapNotNull { p ->
            val o = p as? JsonObject ?: return@mapNotNull null
            val info = (o["imageinfo"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return@mapNotNull null
            MediaItem(
                video = false,
                url = info.str("url") ?: return@mapNotNull null,
                thumb = info.str("thumburl") ?: info.str("url")!!,
                title = o.str("title").orEmpty().removePrefix("File:"),
                source = info.str("descriptionurl").orEmpty(),
            )
        }
    }

    suspend fun videos(query: String, limit: Int = 6): List<MediaItem> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val out = mutableListOf<MediaItem>()

        // 1) DuckDuckGo video search (safe search OFF via p=-1) — covers YouTube, Vimeo, Dailymotion & web video sites.
        val ddgPage = get("https://duckduckgo.com/?q=$q&iax=videos&ia=videos")
        val vqd = ddgPage?.let { Regex("vqd=[\"']?([\\d-]+)").find(it)?.groupValues?.get(1) }
        if (vqd != null) {
            val json = get("https://duckduckgo.com/v.js?l=wt-wt&o=json&q=$q&vqd=$vqd&f=,,,,,&p=-1", referer = "https://duckduckgo.com/")
            val results = runCatching { Http.json.parseToJsonElement(json!!).jsonObject["results"] as? JsonArray }.getOrNull()
            results.orEmpty().forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val content = o.str("content").orEmpty().trim()
                val embed = o.str("embed_url").orEmpty().trim()
                val rawUrl = content.ifBlank { embed }
                if (!rawUrl.startsWith("http://") && !rawUrl.startsWith("https://")) return@forEach
                val imgs = o["images"] as? JsonObject
                val thumbFromDdg = imgs?.str("medium") ?: imgs?.str("large") ?: imgs?.str("small") ?: ""
                val ytId = youtubeId(rawUrl)
                val finalUrl = if (ytId != null) "https://www.youtube.com/watch?v=$ytId" else rawUrl
                val finalThumb = thumbFromDdg.ifBlank { if (ytId != null) "https://i.ytimg.com/vi/$ytId/hqdefault.jpg" else "" }
                val dur = o.str("duration").orEmpty().trim()
                val baseTitle = o.str("title").orEmpty().trim()
                val title = if (dur.isNotBlank() && baseTitle.isNotBlank()) "$baseTitle ($dur)" else baseTitle
                val source = if (embed.startsWith("http")) embed else o.str("publisher").orEmpty()
                if (out.none { it.url == finalUrl }) {
                    out += MediaItem(video = true, url = finalUrl, thumb = finalThumb, title = title, source = source)
                }
            }
        }

        // 2) YouTube direct search fallback / supplement when DuckDuckGo returns fewer than [limit] videos.
        if (out.size < limit) {
            val html = get("https://www.youtube.com/results?search_query=$q&hl=en")
            if (html != null) {
                val seen = LinkedHashMap<String, String>()
                // Each result in YouTube's page data has a videoId followed by its title.
                Regex("\"videoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"[\\s\\S]{0,1500}?\"title\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
                    .findAll(html).forEach { m ->
                        val id = m.groupValues[1]
                        if (id !in seen) seen[id] = m.groupValues[2].replace("\\u0026", "&").replace("\\\"", "\"")
                    }
                if (seen.isEmpty()) {
                    Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"").findAll(html).forEach { seen.putIfAbsent(it.groupValues[1], "") }
                }
                seen.entries.forEach { (id, title) ->
                    val url = "https://www.youtube.com/watch?v=$id"
                    if (out.none { it.url == url }) {
                        out += MediaItem(
                            video = true,
                            url = url,
                            thumb = "https://i.ytimg.com/vi/$id/hqdefault.jpg",
                            title = title,
                            source = "YouTube",
                        )
                    }
                }
            }
        }

        return out.take(limit)
    }

    /** "dQw4w9WgXcQ" from a YouTube link, or null. */
    fun youtubeId(url: String): String? =
        Regex("(?:youtube\\.com/watch\\?v=|youtu\\.be/|youtube\\.com/shorts/|youtube\\.com/embed/)([A-Za-z0-9_-]{11})").find(url)?.groupValues?.get(1)

    /** True when [pathOrUrl] points to a local video file on the phone or in Arin's Linux. */
    fun isLocalVideo(pathOrUrl: String): Boolean {
        val u = pathOrUrl.trim()
        if (u.startsWith("http://") || u.startsWith("https://")) return false
        return isVideoExtension(u) && (u.startsWith("/") || u.startsWith("file://") || u.startsWith("content://") || u.startsWith("~/"))
    }

    /** True when [url] is a direct HTTP(S) video stream file (.mp4, .webm, .m4v, .mov, .ogv, .mkv, .m3u8). */
    fun isDirectVideoUrl(url: String): Boolean {
        val u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) return false
        val path = u.substringBefore('?').substringBefore('#')
        return isVideoExtension(path)
    }

    fun isVideoExtension(path: String): Boolean {
        val ext = path.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
        return ext in setOf("mp4", "webm", "m4v", "mov", "ogv", "mkv", "3gp", "m3u8")
    }

    private val mdImage = Regex("""!\[([^\]]*)]\((https?://[^\s)]+)\)""")
    private val videoFile = Regex("""https?://[^\s)\]"'<>]+\.(?:mp4|webm|m4v|mov|ogv|mkv|m3u8)(?:\?[^\s)\]"'<>]*)?""", RegexOption.IGNORE_CASE)
    private val localVideoFile = Regex("""(?:file://)?(?:/|~/)[^\s)\]"'<>`]+\.(?:mp4|webm|m4v|mov|ogv|mkv|3gp)\b""", RegexOption.IGNORE_CASE)
    private val youtube = Regex("""https?://(?:www\.|m\.)?(?:youtube\.com/(?:watch\?v=|shorts/|embed/)|youtu\.be/)[A-Za-z0-9_-]{6,}[^\s)\]"'<>]*""")
    private val webVideo = Regex("""https?://(?:www\.|m\.)?(?:vimeo\.com/\d+|dailymotion\.com/video/[A-Za-z0-9]+|dai\.ly/[A-Za-z0-9]+)[^\s)\]"'<>]*""", RegexOption.IGNORE_CASE)

    /** Pictures (![alt](url)) and videos (YouTube, Vimeo/Dailymotion, direct .mp4/.webm URLs, local video paths) in a reply. */
    fun linked(text: String): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        mdImage.findAll(text).forEach { m ->
            out += MediaItem(video = false, url = m.groupValues[2], thumb = m.groupValues[2], title = m.groupValues[1], source = m.groupValues[2])
        }
        youtube.findAll(text).forEach { m ->
            val id = youtubeId(m.value) ?: return@forEach
            out += MediaItem(video = true, url = "https://www.youtube.com/watch?v=$id", thumb = "https://i.ytimg.com/vi/$id/hqdefault.jpg", source = m.value)
        }
        videoFile.findAll(text).forEach { m ->
            out += MediaItem(video = true, url = m.value, thumb = "", title = m.value.substringAfterLast('/').substringBefore('?'))
        }
        webVideo.findAll(text).forEach { m ->
            out += MediaItem(video = true, url = m.value, thumb = "", title = m.value.removePrefix("https://").removePrefix("http://").take(60), source = m.value)
        }
        localVideoFile.findAll(text).forEach { m ->
            val p = m.value.removePrefix("file://")
            out += MediaItem(video = true, url = p, thumb = "", title = p.substringAfterLast('/'), source = "local")
        }
        return out.distinctBy { it.url }
    }

    /** The reply text with image markdown removed (the pictures are shown below it instead). */
    fun withoutImages(text: String): String = text.replace(mdImage, "").replace(Regex("\n{3,}"), "\n\n").trim()
}
