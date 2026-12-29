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

    // v1.1.70 (audit Threads): rimossa la costante UA_DESKTOP morta
    // (definita e mai usata da nessuna fetch)

    /**
     * FIX v1.1.48 (ricerca del 23/12): lo UA del crawler Google. Meta
     * server-renderizza il post COMPLETO coi media per i crawler dei
     * link-preview: con questo UA la pagina arriva piena di media, senza
     * login (e' il trucco che usano i bot di Telegram, documentato in
     * yt-dlp-threads).
     */
    private val UA_GOOGLEBOT =
        "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

    /**
     * FIX v1.1.42: URL canonico dell'ultima estrazione (se la share e' stata
     * risolta). Lo legge l'engine per darlo ai siti di download senza far
     * ri-risolvere la share da zero (il resolver a volte va in timeout).
     */
    var lastCanonicalUrl: String? = null
        private set

    /**
     * v1.1.72 (log di Ale del 27/12: 2 post Threads pubblici finiti a 0
     * media con ~3 minuti di roulette sui siti dietro): TRUE se l'ultimo
     * giro di crawler ha VISTO il post pubblicamente (og: o media nel SSR),
     * FALSE se e' girato e non ha visto niente di pubblico, NULL se non e'
     * girato. L'engine lo legge per saltare i siti di download quando e'
     * gia' provato che il post non e' servito pubblicamente.
     */
    @Volatile var lastPublicEvidence: Boolean? = null
        private set

    suspend fun extract(url: String): ExtractedContent {
        // v1.1.72: il flag del crawler si resetta a OGNI estrazione (vale
        // solo per questa, niente residui dell'estrazione precedente)
        lastPublicEvidence = null
        // v1.1.74 (richiesta di Ale): true se i media arrivano dalla pagina
        // letta coi SUOI cookie (retry con sessione Threads)
        var usatoSessione = false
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
                // v1.1.74: la WebView gira col cookie jar di sistema: se Ale e'
                // loggato i SUOI cookie possono essere partiti
                return fastContent.copy(usedAccount = threadsSession?.isLoggedIn() == true)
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
        // v1.1.70 (audit Threads): dal 2025 la web app vive su threads.com e
        // threads.net rimbalza li' con un redirect: si prova PRIMA il .com,
        // il .net resta solo come ripiego.
        val candidates = mutableListOf<String>()
        if (canonical.contains("threads.net")) {
            candidates.add(canonical.replace("threads.net", "threads.com"))
        }
        candidates.add(canonical)
        if (canonical.contains("threads.com")) {
            candidates.add(canonical.replace("threads.com", "threads.net"))
        }
        // FIX v1.1.25: nel log di Ale i 4 GET diretti (2 domini x 2 UA)
        // restituivano SEMPRE 0 media e buttavano via ~10 secondi per post.
        // Ridotto a 2 richieste (solo UA mobile, che e' quello che serve
        // al WebView dopo): meta' del tempo sprecato.
        val userAgents = listOf(StealthHttpClient.ua())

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
                    usatoSessione = true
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
            // v1.1.50 (dal log v1.1.49, metodo go-threads): i blocchi SSR
            // "result":{"data": precaricati nell'HTML. Nessuna rete in
            // piu': si prova sull'HTML che abbiamo gia' in mano.
            val ssrCode = Regex("""/post/([A-Za-z0-9_-]+)""").find(canonical)?.groupValues?.get(1)
            SsrBlocks.findPost(html, ssrCode) { log(it) }?.let { post ->
                val out = mutableListOf<MediaItem>()
                SsrBlocks.mediaFromPost(post, out)
                if (out.isNotEmpty()) {
                    val ssrDistinct = out.distinctBy { it.url }
                    log("Blocchi SSR: TROVATI ${ssrDistinct.size} media del post $ssrCode")
                    val hasVideo = ssrDistinct.any { it.kind == MediaKind.VIDEO }
                    return ExtractedContent(
                        ssrDistinct,
                        post.optJSONObject("caption")?.optString("text").orEmpty(),
                        post.optJSONObject("user")?.optString("username").orEmpty(),
                        "", post.optLong("like_count", 0L),
                        if (hasVideo && ssrDistinct.size > 1) ContentType.CAROUSEL
                        else if (hasVideo) ContentType.VIDEO
                        else if (ssrDistinct.size > 1) ContentType.ALBUM
                        else ContentType.PHOTO,
                        usedAccount = usatoSessione
                    )
                }
            }
            // FIX v1.1.48 (richiesta di Ale dopo la ricerca del 23/12): il
            // trucco dei bot. Meta server-renderizza il post completo coi
            // media per i crawler dei link-preview: GET con lo UA Googlebot
            // e selezione del post per shortcode. Senza login, 2-3 secondi.
            googlebotExtract(canonical)?.let { return it }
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
                    if (ogVideo) ContentType.VIDEO else ContentType.PHOTO,
                    usedAccount = usatoSessione
                )
            }
            // Fallback con WebView headless: browser reale, aggira i blocchi
            // v1.1.74: la WebView gira col cookie jar di sistema: se Ale e'
            // loggato su Threads i SUOI cookie possono essere partiti
            return try {
                webViewExtractor.extractThreads(canonical).copy(usedAccount = threadsSession?.isLoggedIn() == true)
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
        return ExtractedContent(distinct, caption, author, "", likes, type, usedAccount = usatoSessione)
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
                .header("User-Agent", StealthHttpClient.ua())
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
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            client.newCall(request).execute().use { response ->
                // v1.1.70 (audit Threads): 429 = pausa 90 secondi su
                // threads.com, come fa Instagram (parita' anti-ban)
                if (response.code == 429) {
                    com.socialgrab.app.net.DomainRateLimiter.get().pause("threads.com", 90_000L)
                }
                val body = response.body?.string().orEmpty()
                log("GET con sessione " + url + " -> HTTP " + response.code + ", " + body.length + " byte")
                if (response.isSuccessful) body else null
            }
        }.getOrNull()
    }

    /** GET con log di ogni risposta: codice, byte, URL, UA. */
    private fun fetchPage(url: String): String? =
        fetchPageWithUa(url, StealthHttpClient.ua())

    private fun fetchPageWithUa(url: String, userAgent: String): String? {
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            StealthHttpClient.client().newCall(request).execute().use { response ->
                // v1.1.70 (audit Threads): 429 = pausa 90 secondi su
                // threads.com, come fa Instagram (parita' anti-ban)
                if (response.code == 429) {
                    com.socialgrab.app.net.DomainRateLimiter.get().pause("threads.com", 90_000L)
                }
                val body = response.body?.string().orEmpty()
                log("GET $url -> HTTP ${response.code}, ${body.length} byte")
                if (response.isSuccessful) body else null
            }
        }.getOrNull()
    }

    /**
     * FIX v1.1.48 (ricerca del 23/12, il trucco dei bot di Telegram,
     * documentato in yt-dlp-threads): Meta server-renderizza il post
     * COMPLETO, con gli URL dei media sul CDN, per i crawler dei
     * link-preview. Una GET con lo User-Agent di Googlebot riceve la pagina
     * con i blob <script type="application/json"> pieni di media, senza
     * login e senza account. La pagina contiene MOLTI post (risposte e
     * consigliati): il post giusto si seleziona per shortcode, MAI
     * "il primo video della pagina" (scaricherebbe quello sbagliato).
     */
    private fun googlebotExtract(canonical: String): ExtractedContent? {
        val code = Regex("""/post/([A-Za-z0-9_-]+)""").find(canonical)?.groupValues?.get(1)
        if (code == null) {
            log("Crawler UA: niente shortcode in $canonical, niente selezione sicura del post: salto")
            return null
        }
        // v1.1.72: parto da "il crawler non ha visto niente di pubblico";
        // se in un candidato spuntano og: o il post con i media, diventa true
        lastPublicEvidence = false
        val candidates = mutableListOf<String>()
        // v1.1.70 (audit Threads): prima il .com (il .net redirecta)
        if (canonical.contains("threads.net")) {
            candidates.add(canonical.replace("threads.net", "threads.com"))
        }
        candidates.add(canonical)
        if (canonical.contains("threads.com")) {
            candidates.add(canonical.replace("threads.com", "threads.net"))
        }
        for (candidateUrl in candidates) {
            val html = fetchPageWithUa(candidateUrl, UA_GOOGLEBOT) ?: continue
            val posts = mutableListOf<org.json.JSONObject>()
            var blobCount = 0
            var okCount = 0
            var failCount = 0
            Regex("""<script type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(html).forEach { m ->
                    val raw = m.groupValues[1].trim()
                    if (raw.isEmpty()) return@forEach
                    blobCount++
                    // FIX v1.1.49: i blob di Meta arrivano HTML-escaped
                    // (&quot; al posto delle virgolette): il parse raw fallisce
                    // in silenzio. Si riprova dopo l'unescape.
                    runCatching { collectCrawlerPosts(org.json.JSONObject(raw), posts, 0) }
                        .onSuccess { okCount++ }
                        .onFailure {
                            if (raw.contains("&quot;") || raw.contains("&#34;")) {
                                runCatching { collectCrawlerPosts(org.json.JSONObject(unescapeHtml(raw)), posts, 0) }
                                    .onSuccess { okCount++ }
                                    .onFailure { failCount++ }
                            } else {
                                failCount++
                            }
                        }
                }
            val target = posts.filter { it.optString("code") == code }
            log("Crawler UA $candidateUrl: ${html.length} byte, blob=$blobCount ok=$okCount falliti=$failCount, post con media=${posts.size}, col code $code=${target.size}, marker video_versions=${html.contains("video_versions")}, og:video=${html.contains("og:video")}, og:image=${html.contains("og:image")}, fbcdn=${html.contains("fbcdn")}")
            if (html.contains("og:image") || html.contains("og:video") || target.isNotEmpty()) {
                lastPublicEvidence = true
            }
            for (post in target) {
                val out = mutableListOf<MediaItem>()
                mediaFromCrawlerPost(post, out)
                var metaPost = post
                if (out.isEmpty()) {
                    // Il post non ha media suoi: puo' puntare a quelli di un
                    // altro (reel IG incorporato, repost, citazione)
                    val tpi = post.optJSONObject("text_post_app_info")
                    val reposted = tpi?.optJSONObject("share_info")?.optJSONObject("reposted_post")
                    val embedded = tpi?.optJSONObject("linked_inline_media")
                        ?: reposted
                        ?: tpi?.optJSONObject("share_info")?.optJSONObject("quoted_post")
                        ?: tpi?.optJSONObject("share_info")?.optJSONObject("quoted_attachment_post")
                    if (embedded != null) {
                        mediaFromCrawlerPost(embedded, out)
                        if (reposted != null) metaPost = embedded
                    }
                }
                if (out.isEmpty()) continue
                val distinct = out.distinctBy { it.url }
                val caption = metaPost.optJSONObject("caption")?.optString("text")?.takeUnless { it.isNullOrBlank() }
                    ?: post.optJSONObject("caption")?.optString("text")?.takeUnless { it.isNullOrBlank() }
                    ?: metaPost.optString("accessibility_caption").takeUnless { it.isNullOrBlank() }
                    ?: ""
                val author = metaPost.optJSONObject("user")?.optString("username")?.takeUnless { it.isNullOrBlank() }
                    ?: post.optJSONObject("user")?.optString("username")?.takeUnless { it.isNullOrBlank() }
                    ?: ""
                val likes = metaPost.optLong("like_count", 0L)
                val hasVideo = distinct.any { it.kind == MediaKind.VIDEO }
                val type = when {
                    hasVideo && distinct.size > 1 -> ContentType.CAROUSEL
                    hasVideo -> ContentType.VIDEO
                    distinct.size > 1 -> ContentType.ALBUM
                    else -> ContentType.PHOTO
                }
                log("Crawler UA: TROVATI ${distinct.size} media del post $code senza login (trucco Googlebot)")
                return ExtractedContent(distinct, caption, author, "", likes, type)
            }
            // FIX v1.1.49: la pagina crawler porta i media anche nei meta og:
            // (quelli che leggono i bot delle anteprime dei link). Solo i CDN
            // veri (scontent/fbcdn): il logo generico si scarta.
            val ogMedia = ogMediaFromCrawler(html)
            if (ogMedia.isNotEmpty()) {
                val ogVideo = ogMedia.any { it.kind == MediaKind.VIDEO }
                val ogAuthor = Regex("""/@([A-Za-z0-9._]{2,30})/post/""").find(candidateUrl)?.groupValues?.get(1).orEmpty()
                log("Crawler UA: ${ogMedia.size} media dai meta og: della pagina crawler")
                return ExtractedContent(ogMedia, "", ogAuthor, "", 0L, if (ogVideo) ContentType.VIDEO else ContentType.PHOTO)
            }
        }
        return null
    }

    /** FIX v1.1.49: unescape delle entita' HTML nei blob di Meta (&amp; per ultimo). */
    private fun unescapeHtml(s: String): String {
        var out = s
        out = out.replace("&quot;", "\"").replace("&#34;", "\"").replace("&#x22;", "\"")
        out = out.replace("&apos;", "\"").replace("&#39;", "\"").replace("&#x27;", "\"")
        out = out.replace("&lt;", "<").replace("&gt;", ">")
        return out.replace("&amp;", "&")
    }

    /**
     * FIX v1.1.49: media dai meta og: della pagina crawler (i bot delle
     * anteprime dei link leggono quelli). Solo i CDN veri (scontent/fbcdn):
     * il logo generico di Threads si scarta.
     */
    private fun ogMediaFromCrawler(html: String): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        fun addOg(u: String, video: Boolean) {
            val clean = unescapeHtml(JsonUtil.unescape(u))
            if (clean.contains("scontent") || clean.contains("fbcdn")) {
                out.add(MediaItem(clean, if (video) MediaKind.VIDEO else MediaKind.PHOTO))
            }
        }
        Regex("""property=["']og:video(?::url|:secure_url)?["'][^>]*content=["']([^"']+)["']""")
            .findAll(html).forEach { addOg(it.groupValues[1], true) }
        Regex("""content=["']([^"']+)["'][^>]*property=["']og:video(?::url|:secure_url)?["']""")
            .findAll(html).forEach { addOg(it.groupValues[1], true) }
        Regex("""property=["']og:image(?::secure_url)?["'][^>]*content=["']([^"']+)["']""")
            .findAll(html).forEach { addOg(it.groupValues[1], false) }
        Regex("""content=["']([^"']+)["'][^>]*property=["']og:image(?::secure_url)?["']""")
            .findAll(html).forEach { addOg(it.groupValues[1], false) }
        return out.distinctBy { it.url }
    }

    /** Raccolta ricorsiva di tutti i post con media nei blob JSON. */
    private fun collectCrawlerPosts(obj: Any?, out: MutableList<org.json.JSONObject>, depth: Int) {
        if (depth > 60) return
        when (obj) {
            is org.json.JSONObject -> {
                val hasMedia = obj.has("video_versions") || obj.has("video_dash_manifest") ||
                    obj.has("image_versions2") || obj.has("carousel_media")
                if (hasMedia && obj.optString("code").isNotBlank()) out.add(obj)
                val keys = obj.keys()
                while (keys.hasNext()) collectCrawlerPosts(obj.opt(keys.next()), out, depth + 1)
            }
            is org.json.JSONArray -> {
                for (i in 0 until obj.length()) collectCrawlerPosts(obj.opt(i), out, depth + 1)
            }
        }
    }

    /** Media di un post crawler: carosello se c'e', altrimenti il nodo stesso. */
    private fun mediaFromCrawlerPost(post: org.json.JSONObject, out: MutableList<MediaItem>) {
        val carousel = post.optJSONArray("carousel_media")
        if (carousel != null && carousel.length() > 0) {
            for (i in 0 until carousel.length()) {
                carousel.optJSONObject(i)?.let { mediaFromCrawlerNode(it, out) }
            }
            return
        }
        mediaFromCrawlerNode(post, out)
    }

    /**
     * Da un nodo media: il primo video progressivo (mp4 gia' muxed, come il
     * parser storico) e la foto piu' larga tra le candidates (minimo 200px,
     * per scartare le miniature).
     */
    private fun mediaFromCrawlerNode(node: org.json.JSONObject, out: MutableList<MediaItem>) {
        node.optJSONArray("video_versions")?.let { versions ->
            for (i in 0 until versions.length()) {
                val v = versions.optJSONObject(i) ?: continue
                val u = JsonUtil.unescape(v.optString("url"))
                if (u.startsWith("http")) {
                    out.add(MediaItem(u, MediaKind.VIDEO))
                    break
                }
            }
        }
        node.optJSONObject("image_versions2")?.optJSONArray("candidates")?.let { cands ->
            var bestW = 0
            var bestU: String? = null
            for (i in 0 until cands.length()) {
                val c = cands.optJSONObject(i) ?: continue
                val w = c.optInt("width", 0)
                val u = JsonUtil.unescape(c.optString("url"))
                if (u.startsWith("http") && w > bestW) {
                    bestW = w
                    bestU = u
                }
            }
            if (bestU != null && bestW >= 200) out.add(MediaItem(bestU, MediaKind.PHOTO))
        }
    }
}
