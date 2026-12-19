package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Estrattore TikTok: risolve i link corti (vm./vt.tiktok.com), scarica la
 * pagina del video e ricava playAddr in qualita' massima dal JSON
 * __UNIVERSAL_DATA_FOR_REHYDRATION__ (con fallback a regex); per i post
 * foto-mode scarica tutte le immagini.
 */
class TikTokExtractor(private val context: android.content.Context) {

    private val webViewExtractor = WebViewExtractor(context.applicationContext)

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
            com.socialgrab.app.core.AppLogger.log(
                "TIKTOK", "Pagina: HTTP ${response.code}, ${html.length} byte"
            )

            parseUniversalJson(html)?.let { return it }

            // Fallback con regex dirette sulla pagina
            val caption = Regex(""""desc":"((?:[^"\\]|\\.)*)"""")
                .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
            val author = Regex(""""uniqueId":"([^"]+)"""").find(html)?.groupValues?.get(1)
                ?: Regex(""""nickname":"([^"]+)"""").find(html)?.groupValues?.get(1)
                ?: ""
            val likes = Regex(""""diggCount":(\d+)"""").find(html)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

            val playAddrs = Regex(""""playAddr":"((?:[^"\\]|\\.)*)"""")
                .findAll(html).map { JsonUtil.unescape(it.groupValues[1]) }.toList()
                .filter { it.startsWith("http") }
            if (playAddrs.isNotEmpty()) {
                return ExtractedContent(
                    listOf(MediaItem(playAddrs.first(), MediaKind.VIDEO)),
                    caption, author, "", likes, ContentType.VIDEO
                )
            }
            // Marcatore di verifica: ha senso solo qui, quando l'estrazione fallita
            if (html.contains("sec_validate") || html.contains("secsdk") ||
                html.contains("verify", ignoreCase = true)
            ) {
                com.socialgrab.app.core.AppLogger.log(
                    "TIKTOK", "TikTok ha servito la pagina di verifica (estrazione fallita)"
                )
            }
            // Fallback con WebView headless: browser reale, aggira i blocchi
            return webViewExtractor.extractTikTok(resolved)
        }
    }

    private fun parseUniversalJson(html: String): ExtractedContent? {
        val marker = """<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__" type="application/json">"""
        val start = html.indexOf(marker)
        if (start < 0) return null
        val jsonStart = start + marker.length
        val jsonEnd = html.indexOf("</script>", jsonStart)
        if (jsonEnd < 0) return null
        val json = runCatching { JSONObject(html.substring(jsonStart, jsonEnd)) }.getOrNull() ?: return null
        val scopes = json.optJSONObject("__DEFAULT_SCOPE__") ?: return null
        val itemStruct = scopes.optJSONObject("webapp.video-detail")
            ?.optJSONObject("itemInfo")?.optJSONObject("itemStruct")
            ?: scopes.optJSONObject("webapp.post-detail")?.optJSONObject("itemInfo")?.optJSONObject("itemStruct")
            ?: return null

        val caption = itemStruct.optString("desc")
        val author = itemStruct.optJSONObject("author")?.optString("uniqueId").orEmpty()
        val likes = itemStruct.optJSONObject("stats")?.optLong("diggCount") ?: 0L

        val photoImages = itemStruct.optJSONObject("imagePost")?.optJSONArray("images")
        if (photoImages != null && photoImages.length() > 0) {
            val urls = mutableListOf<String>()
            for (i in 0 until photoImages.length()) {
                val img = photoImages.optJSONObject(i) ?: continue
                val imageUrl = img.optJSONObject("imageUrl")
                val urlList = imageUrl?.optJSONArray("urlList")
                val url = (0 until (urlList?.length() ?: 0))
                    .mapNotNull { urlList!!.optString(it) }
                    .firstOrNull { it.startsWith("http") }
                if (url != null) urls.add(url)
            }
            if (urls.isNotEmpty()) {
                return ExtractedContent(
                    urls.map { MediaItem(it, MediaKind.PHOTO) }.distinct(),
                    caption, author, "", likes, ContentType.ALBUM
                )
            }
        }

        val playAddr = itemStruct.optJSONObject("video")?.optString("playAddr")
        if (!playAddr.isNullOrBlank() && playAddr.startsWith("http")) {
            return ExtractedContent(
                listOf(MediaItem(playAddr, MediaKind.VIDEO)),
                caption, author, "", likes, ContentType.VIDEO
            )
        }
        return null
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
