package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Estrattore Instagram: post, reel, caroselli, IGTV e storie.
 *
 * Per i contenuti pubblici NON serve il login: si usa la stessa chiamata
 * GraphQL logged-out del client web ("PolarisLoggedOutDesktopWWWPostRootContentQuery",
 * doc_id 27130156389949648) con CSRF token + LSD token ricavati dalla pagina del post.
 * Fallback: API media/info (www e i.instagram.com con header app completi),
 * JSON RelayPrefetchedStreamCache incorporato nella pagina e pagina embed.
 * Storie e contenuti privati richiedono la sessione di login.
 */
class InstagramExtractor(
    private val context: android.content.Context,
    private val session: InstagramSession
) {

    private val webViewExtractor = WebViewExtractor(context.applicationContext)

    private val apiHeaders = mapOf(
        "X-IG-App-ID" to StealthHttpClient.IG_APP_ID,
        "X-ASBD-ID" to "359341",
        "X-IG-WWW-Claim" to "0",
        "Origin" to "https://www.instagram.com",
        "Accept" to "*/*"
    )

    suspend fun extract(url: String): ExtractedContent {
        if (url.contains("/stories/")) return extractStory(url)

        val shortcode = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: throw ExtractionException("Link Instagram non riconosciuto: manca il codice del post")

        // 1. Pagina del post: fornisce csrftoken, LSD e (a volte) i media incorporati
        val steps = StringBuilder()
        com.socialgrab.app.core.AppLogger.log("IG", "Estrazione shortcode=$shortcode url=$url")
        val page = fetchPostPage(shortcode)
        com.socialgrab.app.core.AppLogger.log("IG", "Pagina post: ${page.html.length} caratteri, csrf=${page.csrf != null}, lsd=${page.lsd != null}")
        val embedded = parsePolarisInHtml(page.html)
        if (embedded != null) return embedded
        steps.append("paginaPost: html=").append(page.html.length).append(" caratteri; ")

        // 2. GraphQL logged-out (metodo del client web ufficiale)
        val gql = tryLoggedOutGraphql(shortcode, page)
        if (gql != null) return gql
        steps.append("graphql: nessun media; ")

        // 3. API media/info con header dell'app
        val mediaId = mediaIdFromShortcode(shortcode)
        if (mediaId != null) {
            val info = tryMediaInfo(mediaId)
            if (info != null) return info
            steps.append("mediaInfo: rifiutata; ")
            if (session.isLoggedIn()) {
                val infoLogged = tryMediaInfo(mediaId, withSession = true)
                if (infoLogged != null) return infoLogged
            }
        }

        // 4. Pagina embed (fallback storico)
        val embed = tryEmbed(shortcode)
        if (embed != null) return embed
        if (session.isLoggedIn()) {
            val embedLogged = tryEmbed(shortcode, withSession = true)
            if (embedLogged != null) return embedLogged
        }
        steps.append("embed: nessun media; ")

        // 5. Estrazione con WebView headless: browser reale, aggira i blocchi anti-bot
        try {
            webViewExtractor.extractInstagram(url).let { return it }
        } catch (e: ExtractionException) {
            throw ExtractionException(e.message.toString() + " | " + steps)
        }

        throw PrivateContentException(
            "Contenuto non raggiungibile: potrebbe essere privato, rimosso o temporaneamente bloccato. Riprova tra poco."
        )
    }

    private data class PageInfo(val html: String, val csrf: String?, val lsd: String?)

    private fun fetchPostPage(shortcode: String): PageInfo {
        val request = Request.Builder()
            .url("https://www.instagram.com/p/$shortcode/")
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            val html = response.body?.string().orEmpty()
            val csrf = Regex("csrftoken=([A-Za-z0-9_-]+)").findAll(html)
                .firstOrNull()?.groupValues?.get(1)
                ?: response.headers("Set-Cookie")
                    .firstOrNull { it.startsWith("csrftoken=") }
                    ?.substringAfter("csrftoken=")?.takeWhile { it != ';' }
            val lsd = Regex("""\["LSD",\[\],\{"token":"([^"]+)"""")
                .find(html)?.groupValues?.get(1)
                ?: Regex(""""l":"([A-Za-z0-9_-]{15,25})"""")
                    .find(html)?.groupValues?.get(1)
            return PageInfo(html, csrf, lsd)
        }
    }

    /** Cerca il JSON dei media incorporato nella pagina (RelayPrefetchedStreamCache). */
    private fun parsePolarisInHtml(html: String): ExtractedContent? {
        val start = html.indexOf("if_not_gated_logged_out")
        if (start < 0) return null
        val jsonStart = html.indexOf("{", start)
        if (jsonStart < 0) return null
        val jsonText = extractBalancedJson(html, jsonStart) ?: return null
        val unescaped = JsonUtil.unescape(jsonText)
        val node = runCatching { JSONObject(unescaped) }.getOrNull() ?: return null
        val product = if (node.has("if_not_gated_logged_out"))
            node.optJSONObject("if_not_gated_logged_out") ?: node
        else node
        return runCatching { parseProductInfo(product) }.getOrNull()
    }

    /** Estrae l'oggetto JSON bilanciato a partire da un indice di '{'. */
    private fun extractBalancedJson(text: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (escaped) {
                escaped = false
                i++
                continue
            }
            when {
                c == '\\' -> escaped = true
                inString -> if (c == '"') inString = false
                c == '"' -> inString = true
                c == '{' -> depth++
                c == '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
            i++
        }
        return null
    }

    private fun tryLoggedOutGraphql(shortcode: String, page: PageInfo): ExtractedContent? {
        val mediaId = mediaIdFromShortcode(shortcode) ?: return null
        val csrf = page.csrf ?: return null
        val lsd = page.lsd ?: return null

        val body = FormBody.Builder()
            .add("lsd", lsd)
            .add("fb_api_caller_class", "RelayModern")
            .add("fb_api_req_friendly_name", "PolarisLoggedOutDesktopWWWPostRootContentQuery")
            .add("server_timestamps", "true")
            .add("variables", """{"media_id":"$mediaId"}""")
            .add("doc_id", "27130156389949648")
            .build()

        val request = Request.Builder()
            .url("https://www.instagram.com/api/graphql")
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Referer", "https://www.instagram.com/p/$shortcode/")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("X-FB-Friendly-Name", "PolarisLoggedOutDesktopWWWPostRootContentQuery")
            .header("X-CSRFToken", csrf)
            .header("X-FB-LSD", lsd)
            .header("Cookie", "csrftoken=$csrf; ig_nrcb=1")
            .post(body)
        apiHeaders.forEach { (k, v) -> request.header(k, v) }

        StealthHttpClient.client().newCall(request.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful || !text.startsWith("{")) return null
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
            val media = json.optJSONObject("data")?.let { data ->
                data.optJSONObject("xig_polaris_media")
                    ?: data.optJSONObject("xdt_api__v1__media__shortcode_web_info")
            } ?: return null
            val product = media.optJSONObject("if_not_gated_logged_out")
                ?: media.optJSONArray("items")?.optJSONObject(0)
                ?: media
            return runCatching { parseProductInfo(product) }.getOrNull()
        }
    }

    /**
     * Lo shortcode di Instagram e' il media id codificato in base64
     * (alfabeto URL-safe). Decodificandolo si puo' interrogare l'API dei media.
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

    private fun tryMediaInfo(mediaId: String, withSession: Boolean = false): ExtractedContent? {
        val urls = listOf(
            "https://www.instagram.com/api/v1/media/$mediaId/info/",
            "https://i.instagram.com/api/v1/media/$mediaId/info/"
        )
        for (baseUrl in urls) {
            fetchMediaInfo(baseUrl, withSession)?.let { return it }
        }
        return null
    }

    private fun fetchMediaInfo(baseUrl: String, withSession: Boolean): ExtractedContent? {
        val client = if (withSession) session.client else StealthHttpClient.client()
        val request = Request.Builder().url(baseUrl)
            .header("User-Agent", if (baseUrl.contains("i.instagram.com"))
                StealthHttpClient.UA_INSTAGRAM_APP else StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "*/*")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
        apiHeaders.forEach { (k, v) -> request.header(k, v) }
        client.newCall(request.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val item = json.optJSONArray("items")?.optJSONObject(0)
                ?: json.optJSONObject("item")
                ?: return null
            return runCatching { parseProductInfo(item) }.getOrNull()
        }
    }

    /** Converte il "product info" (struttura app: video_versions, image_versions2, carousel_media). */
    private fun parseProductInfo(product: JSONObject): ExtractedContent {
        val product = if (product.has("if_not_gated_logged_out")) {
            product.optJSONObject("if_not_gated_logged_out") ?: product
        } else product
        val caption = product.optJSONObject("caption")?.optString("text").orEmpty()
        val author = product.optJSONObject("user")?.optString("username").orEmpty()
        val likes = product.optLong("like_count")
        val takenAt = product.optLong("taken_at") * 1000
        val postedAt = if (takenAt > 0) SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY)
            .format(Date(takenAt)) else ""

        val media = mutableListOf<MediaItem>()
        val carousel = product.optJSONArray("carousel_media")
        if (carousel != null) {
            for (i in 0 until carousel.length()) {
                val node = carousel.optJSONObject(i) ?: continue
                addApiMedia(media, node)
            }
        } else {
            addApiMedia(media, product)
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
        val videos = node.optJSONArray("video_versions")
        var bestWidth = -1
        var bestUrl: String? = null
        for (i in 0 until (videos?.length() ?: 0)) {
            val v = videos!!.optJSONObject(i) ?: continue
            val w = v.optInt("width", 0)
            val u = v.optString("url")
            if (u.startsWith("http") && w > bestWidth) {
                bestWidth = w
                bestUrl = u
            }
        }
        if (bestUrl != null) {
            out.add(MediaItem(bestUrl, MediaKind.VIDEO))
            return
        }
        val candidates = node.optJSONObject("image_versions2")?.optJSONArray("candidates") ?: return
        var bestImgWidth = -1
        var bestImgUrl: String? = null
        for (i in 0 until candidates.length()) {
            val c = candidates.optJSONObject(i) ?: continue
            val w = c.optInt("width", 0)
            val u = c.optString("url")
            if (u.isNotBlank() && w > bestImgWidth) {
                bestImgWidth = w
                bestImgUrl = u
            }
        }
        // Escludi icone e loghi (le icone sono <=150px), non le foto piccole vere
        if (bestImgWidth >= 200 || bestImgWidth < 0) {
            bestImgUrl?.let { out.add(MediaItem(it, MediaKind.PHOTO)) }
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
            if (html.contains("Page Not Found")) return null

            // I post pubblici con media incorporato espongono i dati nel JSON della pagina
            parsePolarisInHtml(html)?.let { return it }

            val items = mutableListOf<MediaItem>()
            Regex(""""video_url":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
            }
            Regex(""""display_url":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.PHOTO))
            }
            Regex("""class="EmbeddedMediaImage"[^>]*src="([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(it.groupValues[1].replace("&amp;", "&"), MediaKind.PHOTO))
            }
            if (items.isEmpty()) return null
            val distinct = items.distinctBy { it.url }
            val type = if (distinct.size > 1) ContentType.CAROUSEL
            else if (distinct.first().kind == MediaKind.VIDEO) ContentType.VIDEO
            else ContentType.PHOTO
            val caption = Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
            val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
            return ExtractedContent(distinct, caption, author, "", 0, type)
        }
    }

    private suspend fun extractStory(url: String): ExtractedContent {
        // Le storie pubbliche si provano prima senza login (WebView, come il browser)
        if (!session.isLoggedIn()) {
            com.socialgrab.app.core.AppLogger.log("IG", "Storia: tentativo senza login via WebView")
            try {
                return webViewExtractor.extractInstagram(url)
            } catch (e: ExtractionException) {
                com.socialgrab.app.core.AppLogger.log("IG", "Storia senza login non riuscita: ${e.message}")
                throw NeedsLoginException(
                    "Storia non scaricabile senza login: apri Impostazioni e accedi a Instagram, " +
                        "poi riprova questo link"
                )
            }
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
