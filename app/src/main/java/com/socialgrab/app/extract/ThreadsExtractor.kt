package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Estrattore Threads. I link /share/ sono landing di redirect lato JavaScript:
 * non contengono media. Si risolve prima l'URL canonico del post
 * (@utente/post/CODE) seguendo i redirect HTTP o cercandolo nell'HTML,
 * poi si scarica il post vero e si estraggono foto e video dal JSON.
 */
class ThreadsExtractor(private val context: android.content.Context) {

    private val webViewExtractor = WebViewExtractor(context.applicationContext)

    private fun log(msg: String) = com.socialgrab.app.core.AppLogger.log("THREADS", msg)

    private val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    suspend fun extract(url: String): ExtractedContent {
        var canonical = resolveCanonicalUrl(url) ?: url
        if (canonical != url) {
            log("share risolto in: $canonical")
        } else if (url.contains("/share/")) {
            // Secondo tentativo: il redirect lo fa JavaScript, l'URL del post
            // si vede solo nella catena di pagine caricate dal WebView
            val resolved = webViewExtractor.resolveUrlViaWebView(url, match = { it.contains("/post/") })
            if (resolved != null) {
                canonical = resolved.substringBefore("?")
                log("share risolto via WebView in: $canonical")
            } else {
                log("share non risolvibile nemmeno via WebView")
            }
        }
        // threads.com serve la shell con redirect all'app; threads.net serve
        // la web app con il JSON dei media. Prova entrambi i domini, con
        // entrambi gli UA, loggando i marcatori dei media nel body.
        val candidates = mutableListOf<String>()
        if (canonical.contains("threads.com")) {
            candidates.add(canonical.replace("threads.com", "threads.net"))
        }
        candidates.add(canonical)
        val userAgents = listOf(StealthHttpClient.UA_CHROME_MOBILE, UA_DESKTOP)

        var bestHtml: String? = null
        var bestUrl: String = canonical
        outer@ for (candidateUrl in candidates) {
            for (ua in userAgents) {
                val html = fetchPageWithUa(candidateUrl, ua) ?: continue
                val hasVideo = html.contains(""""video_versions"""")
                val hasImages = html.contains(""""image_versions2"""")
                log("Pagine $candidateUrl (UA=${ua.take(30)}...): ${html.length} byte, video_versions=$hasVideo, image_versions2=$hasImages")
                if (hasVideo || hasImages) {
                    bestHtml = html
                    bestUrl = candidateUrl
                    break@outer
                }
                if (bestHtml == null || html.length > bestHtml.length) {
                    bestHtml = html
                    bestUrl = candidateUrl
                }
            }
        }
        val html = bestHtml ?: throw ExtractionException("Contenuto Threads non raggiungibile")
        val media = mutableListOf<MediaItem>()
        var caption = ""
        var author = ""
        var likes = 0L

        Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(html).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        Regex(""""image_versions2":\{"candidates":\[\{"width":(\d+),"height":\d+,"url":"([^"]+)"""")
            .findAll(html).forEach {
                val width = it.groupValues[1].toIntOrNull() ?: 0
                if (width >= 200) {
                    media.add(MediaItem(JsonUtil.unescape(it.groupValues[2]), MediaKind.PHOTO))
                }
            }
        caption = Regex(""""text_post_info":\{"text":"((?:[^"\\]|\\.)*)"""")
            .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: ""
        author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
        likes = Regex(""""like_count":(\d+)"""").find(html)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

        val distinct = media.distinctBy { it.url }
        log("Post diretto: ${html.length} byte, ${distinct.size} media trovati")

        if (distinct.isEmpty()) {
            // Fallback con WebView headless: browser reale, aggira i blocchi
            return try {
                webViewExtractor.extractThreads(canonical)
            } catch (e: ExtractionException) {
                throw ExtractionException(
                    e.message + " | direct: html=" + html.length + " caratteri, nessun media nel JSON"
                )
            }
        }
        val hasVideo = distinct.any { it.kind == MediaKind.VIDEO }
        val type = when {
            hasVideo && distinct.size > 1 -> ContentType.CAROUSEL
            hasVideo -> ContentType.VIDEO
            distinct.size > 1 -> ContentType.ALBUM
            else -> ContentType.PHOTO
        }
        return ExtractedContent(distinct, caption, author, "", likes, type)
    }

    /**
     * I link /share/ rimandano al post via JS e poi al deep link barcelona://.
     * Risolve l'URL canonico: prima cerca il link del post nell'HTML della
     * pagina share, poi segue manualmente i redirect HTTP tenendo da parte
     * l'ultimo URL http(s) prima di uno schema non web.
     */
    private fun resolveCanonicalUrl(url: String): String? {
        if (!url.contains("/share/")) return url
        log("Risoluzione link share: $url")

        // 1) Cerca l'URL canonico nell'HTML della pagina share
        val html = fetchPage(url)
        if (html != null) {
            Regex("""https://(?:www\.)?threads\.(?:com|net)/@[A-Za-z0-9._]+/post/[A-Za-z0-9_-]+""")
                .find(html)?.value?.let {
                    log("URL canonico trovato nell'HTML della share: $it")
                    return it
                }
        }

        // 2) Segue i redirect HTTP manualmente
        val noRedirectClient: OkHttpClient = StealthHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        var current = url
        var lastHttp: String? = null
        for (i in 0 until 6) {
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
                .header("Accept", "text/html,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            val response = noRedirectClient.newCall(request).execute()
            val code = response.code
            val location = response.header("Location").orEmpty()
            response.close()
            log("Redirect $i: HTTP $code location=$location")
            if (code in 300..399 && location.isNotBlank()) {
                current = if (location.startsWith("http")) {
                    lastHttp = location
                    location
                } else {
                    // schema non web (barcelona://): usa l'ultimo URL http
                    break
                }
            } else {
                lastHttp = current
                break
            }
        }
        if (lastHttp != null && lastHttp.contains("/post/")) {
            log("URL canonico dai redirect: $lastHttp")
            return lastHttp
        }
        return url
    }

    /** GET con log di ogni risposta: codice, byte, URL, UA. */
    private fun fetchPage(url: String): String? =
        fetchPageWithUa(url, StealthHttpClient.UA_CHROME_MOBILE)

    private fun fetchPageWithUa(url: String, userAgent: String): String? {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            StealthHttpClient.client().newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                log("GET $url -> HTTP ${response.code}, ${body.length} byte")
                if (response.isSuccessful) body else null
            }
        }.getOrNull()
    }
}
