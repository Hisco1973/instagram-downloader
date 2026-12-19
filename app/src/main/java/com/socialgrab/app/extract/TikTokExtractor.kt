package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Estrattore TikTok: risolve i link corti (vm./vt.tiktok.com), scarica la
 * pagina del video e ricava playAddr in qualita' massima dal JSON
 * __UNIVERSAL_DATA_FOR_REHYDRATION__ (con fallback a regex); per i post
 * foto-mode scarica tutte le immagini.
 */
class TikTokExtractor(private val context: android.content.Context) {

    private val webViewExtractor = WebViewExtractor(context.applicationContext)

    private val UA_APP =
        "com.zhiliaoapp.musically/2023501030 (Linux; U; Android 14; en; Pixel 8; Build/AP2A.2409; Cronet/TTNetStream)"

    /**
     * Metodo PRIMARIO: API mobile di TikTok (come l'app ufficiale). Gli URL
     * del CDN dell'app si scaricano senza i cookie della pagina web, che era
     * il motivo dei 403. Fallback: metodo web (universal JSON).
     */
    suspend fun extract(url: String): ExtractedContent {
        val resolved = resolveShortLink(url)
        extractViaMobileApi(resolved)?.let { return it }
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

    /** Estrazione via API mobile TikTok (aweme detail). */
    private fun extractViaMobileApi(url: String): ExtractedContent? {
        val id = Regex("""/(?:video|photo)/(\d+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""/v/(\d+)""").find(url)?.groupValues?.get(1)
        if (id == null) {
            com.socialgrab.app.core.AppLogger.log("TIKTOK", "API mobile: id video non trovato in $url")
            return null
        }
        com.socialgrab.app.core.AppLogger.log("TIKTOK", "API mobile: id=$id")
        val random = java.security.SecureRandom()
        val deviceId = (1..19).map { random.nextInt(10) }.joinToString("")
        val openudid = (1 until 16).map { "0123456789abcdef"[random.nextInt(16)] }.joinToString("")
        val odinTt = (1 until 160).map { "0123456789abcdef"[random.nextInt(16)] }.joinToString("")
        val ts = System.currentTimeMillis() / 1000

        val query = "device_id=$deviceId&openudid=$openudid&aid=1233&app_name=musical_ly" +
            "&app_version=35.1.3&manifest_app_version=2023501030&region=US&ts=$ts"
        val endpoint = "https://api16-normal-c-useast1a.tiktokv.com/aweme/v1/multi/aweme/detail/?$query"
        val body = "aweme_ids=[{\"aweme_id\":\"$id\"}]&request_source=0"

        return runCatching {
            val request = okhttp3.Request.Builder()
                .url(endpoint)
                .header("User-Agent", UA_APP)
                .header("X-Argus", "")
                .header("Cookie", "odin_tt=$odinTt")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .build()
            com.socialgrab.app.net.StealthHttpClient.client().newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                com.socialgrab.app.core.AppLogger.log(
                    "TIKTOK", "API mobile: HTTP ${response.code}, ${text.length} byte"
                )
                if (!response.isSuccessful) return null
                val json = org.json.JSONObject(text)
                val detail = json.optJSONArray("aweme_details")?.optJSONObject(0) ?: run {
                    com.socialgrab.app.core.AppLogger.log("TIKTOK", "API mobile: nessun aweme_details nel body")
                    return null
                }
                val playUrl = detail.optJSONObject("video")
                    ?.optJSONObject("play_addr")
                    ?.optJSONArray("url_list")
                    ?.optString(0).orEmpty()
                if (!playUrl.startsWith("http")) {
                    com.socialgrab.app.core.AppLogger.log("TIKTOK", "API mobile: play_addr assente")
                    return null
                }
                val desc = detail.optString("desc")
                val author = detail.optJSONObject("author")?.optString("uniqueId").orEmpty()
                val likes = detail.optJSONObject("statistics")?.optLong("digg_count") ?: 0L
                com.socialgrab.app.core.AppLogger.log("TIKTOK", "API mobile: video trovato via play_addr")
                return ExtractedContent(
                    listOf(MediaItem(playUrl, MediaKind.VIDEO)),
                    desc, author, "", likes, com.socialgrab.app.data.ContentType.VIDEO
                )
            }
        }.getOrNull()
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
