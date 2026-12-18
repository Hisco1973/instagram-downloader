package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Estrattore Instagram: post, reel, caroselli, IGTV e storie.
 *
 * Per i contenuti pubblici NON serve il login: si usa l'endpoint
 * i.instagram.com/api/v1/media/{id}/info/ (lo stesso dell'app ufficiale),
 * dove l'id del media viene decodificato direttamente dallo shortcode.
 * Come fallback restano GraphQL web e pagina embed (con sessione se attiva).
 */
class InstagramExtractor(private val session: InstagramSession) {

    suspend fun extract(url: String): ExtractedContent {
        if (url.contains("/stories/")) return extractStory(url)

        val shortcode = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: throw ExtractionException("Link Instagram non riconosciuto: manca il codice del post")

        tryApiMediaInfo(shortcode)?.let { return it }
        tryGql(shortcode, url)?.let { return it }
        tryEmbed(shortcode)?.let { return it }
        if (session.isLoggedIn()) {
            tryEmbed(shortcode, withSession = true)?.let { return it }
            tryGql(shortcode, url, withSession = true)?.let { return it }
        }

        throw PrivateContentException(
            "Contenuto non raggiungibile: potrebbe essere privato, rimosso o non piu' disponibile"
        )
    }

    /**
     * Lo shortcode di Instagram e' il media id codificato in base64
     * (alfabeto URL-safe). Decodificandolo si puo' interrogare l'endpoint
     * pubblico dell'app ufficiale senza credenziali.
     */
    private fun mediaIdFromShortcode(shortcode: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        var id = 0L
        for (c in shortcode) {
            val idx = alphabet.indexOf(c)
            if (idx < 0) return null
            id = id * 64 + idx
            if (id < 0) return null
        }
        return id.toString()
    }

    private fun tryApiMediaInfo(shortcode: String): ExtractedContent? {
        val mediaId = mediaIdFromShortcode(shortcode) ?: return null
        val request = Request.Builder()
            .url("https://i.instagram.com/api/v1/media/$mediaId/info/")
            .header("User-Agent", StealthHttpClient.UA_INSTAGRAM_APP)
            .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
            .header("Accept", "*/*")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val item = json.optJSONArray("items")?.optJSONObject(0) ?: return null
            return runCatching { parseApiItem(item) }.getOrNull()
        }
    }

    private fun parseApiItem(item: JSONObject): ExtractedContent {
        val caption = item.optJSONObject("caption")?.optString("text").orEmpty()
        val author = item.optJSONObject("user")?.optString("username").orEmpty()
        val likes = item.optLong("like_count")
        val takenAt = item.optLong("taken_at") * 1000
        val postedAt = if (takenAt > 0) SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY)
            .format(Date(takenAt)) else ""

        val media = mutableListOf<MediaItem>()
        val carousel = item.optJSONArray("carousel_media")
        if (carousel != null) {
            for (i in 0 until carousel.length()) {
                val node = carousel.optJSONObject(i) ?: continue
                addApiMedia(media, node)
            }
        } else {
            addApiMedia(media, item)
        }
        if (media.isEmpty()) throw ExtractionException("Nessun media trovato nel contenuto")

        val hasVideo = media.any { it.kind == MediaKind.VIDEO }
        val type = when {
            carousel != null -> ContentType.CAROUSEL
            hasVideo -> ContentType.VIDEO
            else -> ContentType.PHOTO
        }
        return ExtractedContent(media, caption, author, postedAt, likes, type)
    }

    private fun addApiMedia(out: MutableList<MediaItem>, node: JSONObject) {
        val videoUrl = node.optJSONArray("video_versions")?.optJSONObject(0)?.optString("url").orEmpty()
        if (videoUrl.isNotBlank() && videoUrl != "null" && videoUrl.startsWith("http")) {
            out.add(MediaItem(videoUrl, MediaKind.VIDEO))
            return
        }
        val candidates = node.optJSONObject("image_versions2")?.optJSONArray("candidates") ?: return
        var bestWidth = -1
        var bestUrl: String? = null
        for (i in 0 until candidates.length()) {
            val c = candidates.optJSONObject(i) ?: continue
            val w = c.optInt("width", 0)
            val u = c.optString("url")
            if (u.isNotBlank() && w > bestWidth) {
                bestWidth = w
                bestUrl = u
            }
        }
        bestUrl?.let { out.add(MediaItem(it, MediaKind.PHOTO)) }
    }

    private fun tryGql(shortcode: String, originalUrl: String, withSession: Boolean = false): ExtractedContent? {
        val client = if (withSession) session.client else StealthHttpClient.client()
        val variables = """{"shortcode":"$shortcode","fetch_tagged_user_data":false}"""
        val request = Request.Builder()
            .url(
                "https://www.instagram.com/graphql/query/?query_hash=c9100bf9110dd09e0945f43ac1b1fea3&variables=" +
                    java.net.URLEncoder.encode(variables, "UTF-8")
            )
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
            .header("Accept", "*/*")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .header("Referer", originalUrl)
            .header("Origin", "https://www.instagram.com")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val media = json.optJSONObject("data")?.optJSONObject("shortcode_media") ?: return null
            return runCatching { parseShortcodeMedia(media) }.getOrNull()
        }
    }

    private fun parseShortcodeMedia(media: JSONObject): ExtractedContent {
        val caption = media.optJSONObject("edge_media_to_caption")
            ?.optJSONArray("edges")
            ?.optJSONObject(0)
            ?.optJSONObject("node")
            ?.optString("text").orEmpty()
        val author = media.optJSONObject("owner")?.optString("username").orEmpty()
        val likes = media.optJSONObject("edge_media_preview_like")?.optLong("count")
            ?: media.optJSONObject("edge_liked_by")?.optLong("count") ?: 0L
        val takenAt = media.optLong("taken_at_timestamp") * 1000
        val postedAt = if (takenAt > 0) SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY)
            .format(Date(takenAt)) else ""

        val items = mutableListOf<MediaItem>()
        val carousel = media.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
        if (carousel != null) {
            for (i in 0 until carousel.length()) {
                val node = carousel.optJSONObject(i)?.optJSONObject("node") ?: continue
                addMediaItem(items, node)
            }
        } else {
            addMediaItem(items, media)
        }
        if (items.isEmpty()) throw ExtractionException("Nessun media trovato nel post")
        val type = when {
            carousel != null -> ContentType.CAROUSEL
            items.any { it.kind == MediaKind.VIDEO } -> ContentType.VIDEO
            else -> ContentType.PHOTO
        }
        return ExtractedContent(items, caption, author, postedAt, likes, type)
    }

    private fun addMediaItem(items: MutableList<MediaItem>, node: JSONObject) {
        val videoUrl = node.optString("video_url")
        if (videoUrl.isNotBlank() && videoUrl != "null") {
            items.add(MediaItem(videoUrl, MediaKind.VIDEO))
            return
        }
        val displayUrl = node.optString("display_url")
        if (displayUrl.isNotBlank() && displayUrl != "null") {
            items.add(MediaItem(displayUrl, MediaKind.PHOTO))
        }
    }

    private fun tryEmbed(shortcode: String, withSession: Boolean = false): ExtractedContent? {
        val client = if (withSession) session.client else StealthHttpClient.client()
        val request = Request.Builder()
            .url("https://www.instagram.com/p/$shortcode/embed/captioned/")
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val html = response.body?.string().orEmpty()
            if (html.contains("Page Not Found") || html.contains("Spiacenti")) return null

            val jsonPart = Regex("""window\.__additionalDataLoaded\([^,]+,\s*(\{.*\})\);""", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.get(1)
            if (jsonPart != null) {
                val node = runCatching { JSONObject(jsonPart) }
                    .getOrNull()
                    ?.optJSONObject("gql_data")
                    ?.optJSONObject("shortcode_media")
                if (node != null) {
                    return runCatching { parseShortcodeMedia(node) }.getOrNull()
                }
            }

            val items = mutableListOf<MediaItem>()
            Regex(""""video_url":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
            }
            Regex(""""display_url":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.PHOTO))
            }
            Regex(""""display_resources":\[\{"src":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.PHOTO))
            }
            Regex("""class="EmbeddedMediaImage"[^>]*src="([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(it.groupValues[1].replace("&amp;", "&"), MediaKind.PHOTO))
            }
            Regex(""""image_versions2":\{"candidates":\[\{"width":\d+,"height":\d+,"url":"([^"]+)"""")
                .findAll(html).forEach {
                    items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.PHOTO))
                }
            val caption = Regex(""""edge_media_to_caption":\{"edges":\[\{"node":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
            val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
            if (items.isEmpty()) return null
            val distinct = items.distinctBy { it.url }
            val type = when {
                distinct.size > 1 -> ContentType.CAROUSEL
                distinct.first().kind == MediaKind.VIDEO -> ContentType.VIDEO
                else -> ContentType.PHOTO
            }
            return ExtractedContent(distinct, caption, author, "", 0, type)
        }
    }

    private fun extractStory(url: String): ExtractedContent {
        if (!session.isLoggedIn()) {
            throw NeedsLoginException("Per scaricare le storie serve l'accesso a Instagram")
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        session.client.newCall(request).execute().use { response ->
            val html = response.body?.string().orEmpty()
            if (!response.isSuccessful || html.contains("Page Not Found")) {
                throw ExtractionException("Storia non disponibile: potrebbe essere scaduta o eliminata")
            }
            val items = mutableListOf<MediaItem>()
            Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
            }
            Regex(""""image_versions2":\{"candidates":\[\{"width":\d+,"height":\d+,"url":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.PHOTO))
            }
            if (items.isEmpty()) {
                throw ExtractionException("Storia non disponibile: potrebbe essere scaduta o eliminata")
            }
            val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
            return ExtractedContent(items.distinctBy { it.url }, "", author, "", 0, ContentType.STORY)
        }
    }
}
