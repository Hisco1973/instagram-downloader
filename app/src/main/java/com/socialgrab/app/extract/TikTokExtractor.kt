package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONObject

/**
 * Estrattore TikTok.
 *
 * Metodo PRIMARIO: API mobile dell'app ufficiale (aweme/v1/multi/aweme/detail)
 * con la ricetta ESATTA usata da yt-dlp: aid=0 (universal), UA dell'app
 * musically, device_id a 19 cifre nel range dei device reali, cookie odin_tt
 * e TUTTI i parametri device nella query. La versione precedente usava una
 * ricetta sbagliata (aid=1233, UA diverso, body JSON, device_id fuori range)
 * e l'endpoint rispondeva HTTP 200 con body VUOTO.
 * Gli URL play_addr del CDN dell'app si scaricano senza i cookie della pagina.
 *
 * Fallback: pagina web (JSON __UNIVERSAL_DATA_FOR_REHYDRATION__ e regex),
 * poi WebView headless. I cookie della pagina web restano nel CookieJar
 * condiviso di StealthHttpClient (matching di dominio) e il download del
 * video li riusa: senza, il CDN v16-webapp-prime risponde 403.
 */
class TikTokExtractor(private val context: android.content.Context) {

    private val webViewExtractor = WebViewExtractor(context.applicationContext)

    // UA dell'app TikTok, identico a quello usato da yt-dlp (verificato)
    private val UA_APP =
        "com.zhiliaoapp.musically/2023501030 (Linux; U; Android 13; en_US; Pixel 7; Build/TD1A.220804.031; Cronet/58.0.2991.0)"

    private fun log(msg: String) = com.socialgrab.app.core.AppLogger.log("TIKTOK", msg)

    suspend fun extract(url: String): ExtractedContent {
        val resolved = resolveShortLink(url)
        extractViaMobileApi(resolved)?.let { return it }
        val request = Request.Builder()
            .url(resolved)
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .header("Referer", "https://www.tiktok.com/")
            // FIX v1.1.14: la pagina NON deve mai arrivare da una cache: i
            // playAddr dentro hanno token che scadono in fretta
            .cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (response.code == 429) throw RateLimitException("TikTok: troppe richieste, riprova tra poco")
                throw ExtractionException("Contenuto TikTok non raggiungibile (codice ${response.code})")
            }
            val html = response.body?.string().orEmpty()
            log("Pagina: HTTP ${response.code}, ${html.length} byte")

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
                .distinct()
            if (playAddrs.isNotEmpty()) {
                // FIX v1.1.14: preferisci gli URL CDN veri (/video/tos/) agli
                // indirizzi generici: sono quelli che scaricano il video
                val chosen = playAddrs.firstOrNull { it.contains("/video/tos/") }
                    ?: playAddrs.first()
                val cover = Regex(""""originCover":"((?:[^"\\]|\\.)*)"""")
                    .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                    ?.takeIf { it.startsWith("http") }
                return ExtractedContent(
                    listOf(MediaItem(chosen, MediaKind.VIDEO)),
                    caption, author, "", likes, ContentType.VIDEO, cover
                )
            }
            // Marcatore di verifica: ha senso solo qui, quando l'estrazione fallita
            if (html.contains("sec_validate") || html.contains("secsdk") ||
                html.contains("verify", ignoreCase = true)
            ) {
                log("TikTok ha servito la pagina di verifica (estrazione fallita)")
            }
            // Fallback con WebView headless: browser reale, aggira i blocchi
            return webViewExtractor.extractTikTok(resolved)
        }
    }

    /**
     * API mobile TikTok (aweme detail), ricetta yt-dlp. Correzioni chiave
     * rispetto alla versione che rispondeva 200 con 0 byte:
     * - aid=0 (non 1233) e app_name=musical_ly, app_version=35.1.3
     * - UA Pixel 7 / Android 13 / Cronet/58 di musically 2023501030
     * - body aweme_ids=[{id}] (solo il numero, non JSON con aweme_id)
     * - device_id nel range reale 7250000000000000000..7325099899999994577
     * - tutti i parametri device in query (channel, resolution, os, region...)
     * - header Accept: application/json, X-Argus vuoto, cookie odin_tt
     */
    private fun extractViaMobileApi(url: String): ExtractedContent? {
        val id = Regex("""/(?:video|photo)/(\d+)""").find(url)?.groupValues?.get(1)
            ?: Regex("""/v/(\d+)""").find(url)?.groupValues?.get(1)
        if (id == null) {
            log("API mobile: id video non trovato in $url")
            return null
        }
        log("API mobile: id=$id")
        val rnd = java.security.SecureRandom()
        val deviceId = (7250000000000000000L + (rnd.nextLong().ushr(1) % 75_099_899_999_994_577L)).toString()
        val openudid = (1 until 16).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")
        val odinTt = (1 until 160).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")
        val now = System.currentTimeMillis()
        val ts = now / 1000
        val lastInstall = ts - (86400 + rnd.nextInt(1123200 - 86400))

        val query = linkedMapOf(
            "device_platform" to "android", "os" to "android", "ssmix" to "a",
            "_rticket" to now.toString(),
            "cdid" to java.util.UUID.randomUUID().toString(),
            "channel" to "googleplay",
            "aid" to "0", "app_name" to "musical_ly",
            "version_code" to "350103", "version_name" to "35.1.3",
            "manifest_version_code" to "2023501030", "update_version_code" to "2023501030",
            "ab_version" to "35.1.3",
            "resolution" to "1080*2400", "dpi" to "420",
            "device_type" to "Pixel 7", "device_brand" to "Google",
            "language" to "en", "os_api" to "29", "os_version" to "13",
            "ac" to "wifi", "is_pad" to "0", "current_region" to "US",
            "app_type" to "normal", "sys_region" to "US",
            "last_install_time" to lastInstall.toString(),
            "timezone_name" to "America/New_York", "residence" to "US",
            "app_language" to "en", "timezone_offset" to "-14400",
            "host_abi" to "armeabi-v7a", "locale" to "en", "ac2" to "wifi5g",
            "uoo" to "1", "carrier_region" to "US", "op_region" to "US",
            "build_number" to "35.1.3", "region" to "US",
            "ts" to ts.toString(),
            "device_id" to deviceId, "openudid" to openudid
        )
        val endpoint = "https://api16-normal-c-useast1a.tiktokv.com/aweme/v1/multi/aweme/detail/?" +
            query.entries.joinToString("&") { (k, v) ->
                k + "=" + java.net.URLEncoder.encode(v, "UTF-8")
            }
        val body = FormBody.Builder()
            .add("aweme_ids", "[$id]")
            .add("request_source", "0")
            .build()

        return runCatching {
            val request = Request.Builder()
                .url(endpoint)
                .header("User-Agent", UA_APP)
                .header("Accept", "application/json")
                .header("X-Argus", "")
                .header("Cookie", "odin_tt=$odinTt")
                .post(body)
                .build()
            StealthHttpClient.client().newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                log(
                    "API mobile: HTTP ${response.code}, ${text.length} byte" +
                        if (text.isBlank()) " (body VUOTO)" else ", body=${text.take(200)}"
                )
                if (!response.isSuccessful || text.isBlank()) return null
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
                val detail = json.optJSONArray("aweme_details")?.optJSONObject(0) ?: run {
                    log("API mobile: nessun aweme_details nel body")
                    return null
                }
                var playUrl = detail.optJSONObject("video")
                    ?.optJSONObject("play_addr")?.optJSONArray("url_list")
                    ?.optString(0).orEmpty()
                if (!playUrl.startsWith("http")) {
                    // varianti bit_rate come fallback
                    val bitRates = detail.optJSONObject("video")?.optJSONArray("bit_rate")
                    for (i in 0 until (bitRates?.length() ?: 0)) {
                        val u = bitRates!!.optJSONObject(i)?.optJSONObject("play_addr")
                            ?.optJSONArray("url_list")?.optString(0).orEmpty()
                        if (u.startsWith("http")) {
                            playUrl = u
                            break
                        }
                    }
                }
                if (!playUrl.startsWith("http")) {
                    log("API mobile: play_addr assente")
                    return null
                }
                val desc = detail.optString("desc")
                val author = detail.optJSONObject("author")?.optString("uniqueId").orEmpty()
                val likes = detail.optJSONObject("statistics")?.optLong("digg_count") ?: 0L
                val cover = detail.optJSONObject("video")?.optJSONObject("cover")
                    ?.optJSONArray("url_list")?.optString(0).orEmpty()
                    .takeIf { it.startsWith("http") }
                log("API mobile: video trovato via play_addr")
                return ExtractedContent(
                    listOf(MediaItem(playUrl, MediaKind.VIDEO)),
                    desc, author, "", likes, ContentType.VIDEO, cover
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
            val video = itemStruct.optJSONObject("video")
            val cover = video?.optString("cover")?.takeIf { it.startsWith("http") }
                ?: video?.optString("originCover")?.takeIf { it.startsWith("http") }
            return ExtractedContent(
                listOf(MediaItem(playAddr, MediaKind.VIDEO)),
                caption, author, "", likes, ContentType.VIDEO, cover
            )
        }
        // FIX v1.1.14: downloadAddr come alternativa quando playAddr manca
        val downloadAddr = itemStruct.optJSONObject("video")?.optString("downloadAddr")
        if (!downloadAddr.isNullOrBlank() && downloadAddr.startsWith("http")) {
            val cover = itemStruct.optJSONObject("video")?.optString("cover")
                ?.takeIf { it.startsWith("http") }
            return ExtractedContent(
                listOf(MediaItem(downloadAddr, MediaKind.VIDEO)),
                caption, author, "", likes, ContentType.VIDEO, cover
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
