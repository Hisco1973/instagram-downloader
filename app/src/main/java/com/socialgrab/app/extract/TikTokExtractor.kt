package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.Request

/**
 * Estrattore TikTok: risolve i link corti (vm./vt.tiktok.com), scarica la
 * pagina del video e ricava playAddr in qualita' massima; per i post
 * foto-mode scarica tutte le immagini.
 */
class TikTokExtractor {

    suspend fun extract(url: String): ExtractedContent {
        val resolved = resolveShortLink(url)
        val request = Request.Builder()
            .url(resolved)
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .header("Referer", "https://www.tiktok.com/")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code == 429) throw RateLimitException("TikTok: troppe richieste, riprova tra poco")
                throw ExtractionException("Contenuto TikTok non raggiungibile (codice ${response.code})")
            }
            val html = response.body?.string().orEmpty()

            val caption = Regex(""""desc":"((?:[^"\\]|\\.)*)"""")
                .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
            val author = Regex(""""uniqueId":"([^"]+)"""").find(html)?.groupValues?.get(1)
                ?: Regex(""""nickname":"([^"]+)"""").find(html)?.groupValues?.get(1)
                ?: ""
            val likes = Regex(""""diggCount":(\d+)"""").find(html)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

            val isPhotoMode = html.contains("imagePost") || html.contains("photo_mode")

            if (isPhotoMode) {
                val images = Regex(""""urlList":\["(https://[^"]+)"""")
                    .findAll(html).map { JsonUtil.unescape(it.groupValues[1]) }.toList()
                    .filter { it.contains("tiktok") || it.contains("byteoversea") || it.contains("musical") }
                if (images.isNotEmpty()) {
                    return ExtractedContent(
                        images.map { MediaItem(it, MediaKind.PHOTO) }.distinct(),
                        caption, author, "", likes, ContentType.ALBUM
                    )
                }
            }

            val playAddrs = Regex(""""playAddr":"((?:[^"\\]|\\.)*)"""")
                .findAll(html).map { JsonUtil.unescape(it.groupValues[1]) }.toList()
            val backup = Regex(""""playAddr":"(https:[^"]+)"""")
                .findAll(html).map { JsonUtil.unescape(it.groupValues[1]) }.toList()
            val videoUrls = (playAddrs + backup).filter { it.startsWith("http") }
            if (videoUrls.isEmpty()) {
                throw PrivateContentException("Video non trovato: potrebbe essere privato o rimosso")
            }
            return ExtractedContent(
                listOf(MediaItem(videoUrls.first(), MediaKind.VIDEO)),
                caption, author, "", likes, ContentType.VIDEO
            )
        }
    }

    private fun resolveShortLink(url: String): String {
        if (!url.contains("vm.tiktok.com") && !url.contains("vt.tiktok.com")) return url
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            return response.request.url.toString()
        }
    }
}
