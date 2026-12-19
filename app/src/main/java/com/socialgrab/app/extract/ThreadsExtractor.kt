package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.Request

/**
 * Estrattore Threads: usa la pagina pubblica del post e il JSON incorporato
 * dal client web di threads.net (immagini multiple e video inclusi).
 */
class ThreadsExtractor(private val context: android.content.Context) {

    private val webViewExtractor = WebViewExtractor(context.applicationContext)

    suspend fun extract(url: String): ExtractedContent {
            val request = Request.Builder()
            .url(url)
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code == 429) throw RateLimitException("Threads: troppe richieste, riprova tra poco")
                throw ExtractionException("Contenuto Threads non raggiungibile (codice ${response.code})")
            }
            val html = response.body?.string().orEmpty()
            val items = mutableListOf<MediaItem>()
            Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
            }
            Regex(""""image_versions2":\{"candidates":\[\{"width":(\d+),"height":\d+,"url":"([^"]+)"""").findAll(html).forEach {
                val width = it.groupValues[1].toIntOrNull() ?: 0
                if (width >= 200) {
                    items.add(MediaItem(JsonUtil.unescape(it.groupValues[2]), MediaKind.PHOTO))
                }
            }
            if (items.isEmpty()) {
                // Fallback con WebView headless: browser reale, aggira i blocchi
                return try {
                    webViewExtractor.extractThreads(url)
                } catch (e: ExtractionException) {
                    throw ExtractionException(
                        e.message + " | direct: html=" + html.length + " caratteri, nessun media nel JSON"
                    )
                }
            }

            val caption = Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
            val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
            val likes = Regex(""""like_count":(\d+)"""").find(html)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

            val distinct = items.distinctBy { it.url }
            val hasVideo = distinct.any { it.kind == MediaKind.VIDEO }
            val type = when {
                distinct.size > 1 -> if (hasVideo) ContentType.CAROUSEL else ContentType.ALBUM
                hasVideo -> ContentType.VIDEO
                else -> ContentType.PHOTO
            }
            return ExtractedContent(distinct, caption, author, "", likes, type)
        }
    }
}
