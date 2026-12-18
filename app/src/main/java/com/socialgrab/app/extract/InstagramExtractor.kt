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
 * Estrattore Instagram: post, reel, caroselli, IGTV (pubblici) via pagina
 * embed + GraphQL web; storie con sessione di login.
 * Tutte le richieste usano lo StealthHttpClient (header coerenti, delay umani).
 */
class InstagramExtractor(private val session: InstagramSession) {

    suspend fun extract(url: String): ExtractedContent {
        if (url.contains("/stories/")) return extractStory(url)
        val shortcode = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: throw ExtractionException("Link Instagram non riconosciuto: manca il codice del post")

        val gql = tryGql(shortcode, url)
        if (gql != null) return gql

        val embed = tryEmbed(shortcode)
        if (embed != null) return embed

        if (session.isLoggedIn()) {
            val embedLogged = tryEmbed(shortcode, withSession = true)
            if (embedLogged != null) return embedLogged
        }

        throw PrivateContentException(
            "Contenuto non accessibile senza login: potrebbe essere privato o rimosso"
        )
    }

    private fun tryGql(shortcode: String, originalUrl: String): ExtractedContent? {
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
            .header("X-ASBD-ID", "129477")
            .header("Origin", "https://www.instagram.com")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val media = json.optJSONObject("data")?.optJSONObject("shortcode_media") ?: return null
            return parseShortcodeMedia(media)
        }
    }

    private fun parseShortcodeMedia(media: JSONObject): ExtractedContent {
        val caption = media.optJSONObject("edge_media_to_caption")
            ?.optJSONObject("edges")
            ?.optJSONArray(0)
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
            media.optBoolean("is_video") || items.any { it.kind == MediaKind.VIDEO } ->
                if (carousel != null) ContentType.CAROUSEL else ContentType.VIDEO
            carousel != null -> ContentType.CAROUSEL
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

            val videoUrls = Regex(""""video_url":"([^"]+)"""").findAll(html).map { JsonUtil.unescape(it.groupValues[1]) }.toList()
            val imageUrls = Regex(""""display_url":"([^"]+)"""").findAll(html).map { JsonUtil.unescape(it.groupValues[1]) }.toList()
            val caption = Regex(""""edge_media_to_caption":\{"edges":\[\{"node":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
            val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
            if (videoUrls.isEmpty() && imageUrls.isEmpty()) return null
            val items = videoUrls.map { MediaItem(it, MediaKind.VIDEO) } +
                imageUrls.map { MediaItem(it, MediaKind.PHOTO) }
            val type = when {
                items.size > 1 -> ContentType.CAROUSEL
                items.first().kind == MediaKind.VIDEO -> ContentType.VIDEO
                else -> ContentType.PHOTO
            }
            return ExtractedContent(items.distinctBy { it.url }, caption, author, "", 0, type)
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
