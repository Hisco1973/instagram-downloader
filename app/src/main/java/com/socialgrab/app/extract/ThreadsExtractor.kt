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
class ThreadsExtractor(
    private val context: android.content.Context,
    private val threadsSession: com.socialgrab.app.net.ThreadsSession? = null
) {

    private val webViewExtractor = WebViewExtractor(context.applicationContext)

    private fun log(msg: String) = com.socialgrab.app.core.AppLogger.log("THREADS", msg)

    private val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /**
     * FIX v1.1.42: URL canonico dell'ultima estrazione (se la share e' stata
     * risolta). Lo legge l'engine per darlo ai siti di download senza far
     * ri-risolvere la share da zero (il resolver a volte va in timeout).
     */
    var lastCanonicalUrl: String? = null
        private set

    suspend fun extract(url: String): ExtractedContent {
        var canonical = resolveCanonicalUrl(url) ?: url
        if (canonical != url) {
            log("share risolto in: $canonical")
        } else if (url.contains("/share/")) {
            // FIX v1.1.26 (velocita', dal log di Ale): UN SOLO passaggio di
            // WebView che risolve la share E cattura i media del post nello
            // stesso giro. Prima: resolver WebView (10-15s) che buttava via
            // i media gia' intercettati, poi 2 GET diretti inutili, poi una
            // SECONDA WebView che ricaricava la stessa pagina da capo.
            val (fastContent, resolved) = webViewExtractor.extractThreadsShare(url)
            if (fastContent != null) {
                log("share risolta con estrazione completa in un passaggio: ${fastContent.media.size} media")
                return fastContent
            }
            if (resolved != null) {
                canonical = resolved
                log("share risolta via WebView in: $canonical (media non catturati, percorso normale)")
            } else {
                log("share non risolvibile nemmeno via WebView")
            }
        }
        // FIX v1.1.42: salvo l'URL canonico gia' risolto per i siti di download
        lastCanonicalUrl = canonical
        // threads.com serve la shell con redirect all'app; threads.net serve
        // la web app con il JSON dei media. Prova entrambi i domini, con
        // entrambi gli UA, loggando i marcatori dei media nel body.
        val candidates = mutableListOf<String>()
        if (canonical.contains("threads.com")) {
            candidates.add(canonical.replace("threads.com", "threads.net"))
        }
        candidates.add(canonical)
        // FIX v1.1.25: nel log di Ale i 4 GET diretti (2 domini x 2 UA)
        // restituivano SEMPRE 0 media e buttavano via ~10 secondi per post.
        // Ridotto a 2 richieste (solo UA mobile, che e' quello che serve
        // al WebView dopo): meta' del tempo sprecato.
        val userAgents = listOf(StealthHttpClient.UA_CHROME_MOBILE)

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
        // v1.1.35 (richiesta di Ale): se da anonimi la pagina non porta
        // media e la sessione Threads e' attiva, secondo giro con i cookie
        // di login in prestito (stesso trucco delle storie Instagram):
        // molti post non idratano i media da anonimi ma si aprono da
        // autenticati.
        val anonimoHaMedia = bestHtml?.let {
            it.contains(""""video_versions"""") || it.contains(""""image_versions2"""")
        } == true
        if (!anonimoHaMedia && threadsSession?.isLoggedIn() == true) {
            for (candidateUrl in candidates) {
                val html = fetchPageWithSession(candidateUrl) ?: continue
                val hasVideo = html.contains(""""video_versions"""")
                val hasImages = html.contains(""""image_versions2"""")
                log("Retry con sessione Threads " + candidateUrl + ": " + html.length + " byte, video_versions=" + hasVideo + ", image_versions2=" + hasImages)
                if (hasVideo || hasImages) {
                    bestHtml = html
                    bestUrl = candidateUrl
                    break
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
            // FIX v1.1.33 (post wackee_san_ai DhKvifxGQUj: la pagina non idrata
            // i media senza login): prima della WebView, ultima spiaggia sui
            // meta og: dell'HTML servito DIRETTAMENTE (sono quelli delle
            // anteprime dei link). Si accettano solo i CDN dei media veri
            // (scontent/fbcdn): il logo generico di Threads si scarta.
            val ogMedia = mutableListOf<MediaItem>()
            Regex("""property=["']og:video(?::url|:secure_url)?["'][^>]*content=["']([^"']+)["']""")
                .findAll(html).forEach {
                    val u = JsonUtil.unescape(it.groupValues[1])
                    if (u.contains("scontent") || u.contains("fbcdn")) ogMedia.add(MediaItem(u, MediaKind.VIDEO))
                }
            Regex("""content=["']([^"']+)["'][^>]*property=["']og:image["']""")
                .findAll(html).forEach {
                    val u = JsonUtil.unescape(it.groupValues[1])
                    if (u.contains("scontent") || u.contains("fbcdn")) ogMedia.add(MediaItem(u, MediaKind.PHOTO))
                }
            Regex("""property=["']og:image["'][^>]*content=["']([^"']+)["']""")
                .findAll(html).forEach {
                    val u = JsonUtil.unescape(it.groupValues[1])
                    if (u.contains("scontent") || u.contains("fbcdn")) ogMedia.add(MediaItem(u, MediaKind.PHOTO))
                }
            val ogDistinct = ogMedia.distinctBy { it.url }
            if (ogDistinct.isNotEmpty()) {
                log("Nessun media nel JSON: uso i meta og: dell'HTML diretto (${ogDistinct.size} media)")
                val ogVideo = ogDistinct.any { it.kind == MediaKind.VIDEO }
                return ExtractedContent(
                    ogDistinct, caption, author, "", likes,
                    if (ogVideo) ContentType.VIDEO else ContentType.PHOTO
                )
            }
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
            // FIX v1.1.25: l'HTML della share ora contiene i link con gli
            // slash ESCAPATI (https:\/\/threads.net\/@user\/post\/...) e
            // spesso in forma RELATIVA (/@user/post/...): la vecchia regex
            // non matchava piu' e si cadeva sui redirect lenti (20-30s).
            val normalized = html.replace("\\/", "/")
            // prima il pattern assoluto completo
            Regex("""https://(?:www\.)?threads\.(?:com|net)/@[A-Za-z0-9._]+/post/[A-Za-z0-9_-]+""")
                .find(normalized)?.value?.let {
                    log("URL canonico trovato nell'HTML della share: $it")
                    return it
                }
            // poi il pattern relativo (/@user/post/...)
            Regex("""/@[A-Za-z0-9._]+/post/[A-Za-z0-9_-]+""")
                .find(normalized)?.value?.let {
                    val abs = "https://www.threads.com$it"
                    log("URL canonico relativo trovato nella share: $abs")
                    return abs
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

    /** v1.1.35: GET con i cookie della sessione Threads (login in prestito). */
    private fun fetchPageWithSession(url: String): String? {
        val client = threadsSession?.client ?: return null
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                log("GET con sessione " + url + " -> HTTP " + response.code + ", " + body.length + " byte")
                if (response.isSuccessful) body else null
            }
        }.getOrNull()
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
