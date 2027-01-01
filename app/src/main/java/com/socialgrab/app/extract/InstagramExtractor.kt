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

    private val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/160.0.0.0 Safari/537.36"

    /**
     * FIX v1.1.48 (ricerca del 23/12): lo UA del crawler Google, per cui
     * Meta server-renderizza il post completo coi media (trucco dei bot,
     * documentato in yt-dlp-threads e confermato per Instagram da
     * crawl-buddy).
     */
    private val UA_GOOGLEBOT =
        "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

    private val webViewExtractor = WebViewExtractor(context.applicationContext)

    /**
     * v1.1.53 (direttiva di Ale: l'og:image del crawler NON e' un media del
     * post, e' l'anteprima s640x640): i meta og: della pagina Googlebot non
     * si ritornano PIU' nel flusso nativo. Restano qui e il motore li usa
     * SOLO come ultima spiaggia assoluta, dopo che anche i siti di download
     * hanno fallito.
     */
    var lastResortOg: ExtractedContent? = null
        private set

    // v1.1.69 (audit): "Origin" e' uscito dalla mappa comune: un browser
    // NON manda Origin sulle GET same-origin (lo manda solo sui POST):
    // resta esplicito solo sulla graphql, che e' un POST
    private val apiHeaders = mapOf(
        "X-IG-App-ID" to StealthHttpClient.IG_APP_ID,
        "X-ASBD-ID" to "359341",
        "X-IG-WWW-Claim" to "0",
        "Accept" to "*/*"
    )

    suspend fun extract(url: String): ExtractedContent {
        // v1.1.53: l'og: del crawler vale SOLO per questa estrazione,
        // niente residui tra un post e l'altro
        lastResortOg = null
        if (url.contains("/stories/")) return extractStory(url)

        // FIX v1.1.31 (evidenze): link di storie in evidenza (/s/<base64>
        // "highlight:<id>" oppure /stories/highlights/<id>/): TUTTA la
        // cartella via WebView. Prima di questo fix il link /s/ finiva
        // nel ramo shortcode e moriva con "manca il codice del post".
        if (LinkParser.highlightIdFrom(url) != null) {
            com.socialgrab.app.core.AppLogger.log("IG", "Evidenza: link riconosciuto, estrazione della cartella intera")
            return webViewExtractor.extractInstagram(url).copy(usedAccount = session.isLoggedIn())
        }

        val shortcode = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: throw ExtractionException("Link Instagram non riconosciuto: manca il codice del post")

        val limiter = com.socialgrab.app.net.DomainRateLimiter.get()
        // FIX v1.1.16: la pausa rate limit vale solo per le richieste ANONIME.
        // Se Ale e' loggato, i cookie della sessione girano a parte: non
        // blocchiamo tutto per 10 minuti (prima un reel moriva solo perche'
        // un post scaricato 2 minuti prima aveva fatto scattare la pausa)
        if (limiter.isPaused("instagram.com") && !session.isLoggedIn()) {
            val minuti = limiter.remainingPauseMs("instagram.com") / 60000
            com.socialgrab.app.core.AppLogger.log("IG", "Dominio in pausa rate limit, mancano ~$minuti min")
            throw RateLimitException(
                "Instagram ha messo in attesa le richieste anonime: riprova tra 1 minuto oppure accedi da Impostazioni"
            )
        }

        // 1. Pagina del post: fornisce csrftoken, LSD e (a volte) i media incorporati
        val steps = StringBuilder()
        com.socialgrab.app.core.AppLogger.log("IG", "Estrazione shortcode=$shortcode url=$url")

        // v1.2.19 (decisione di Ale: "anonimo prima, il mio account dopo, ma
        // senza tornare ai 10 minuti"): UN tentativo anonimo VELOCE con la
        // pagina del post servita al crawler Google (la SSR contiene i media
        // completi, e' la stessa pagina che Meta serve per le anteprime dei
        // link). Se dà i media il download e' ANONIMO e l'account di Ale non
        // viene toccato; se non dà niente si passa SUBITO al percorso veloce
        // con la sessione. Niente roulette lenta da 10 minuti.
        runCatching {
            val isReel = url.contains("/reel")
            val botHtml = (if (isReel) fetchPostPageWithUa(shortcode, UA_GOOGLEBOT, "reel") else null)
                ?: fetchPostPageWithUa(shortcode, UA_GOOGLEBOT)
            if (!botHtml.isNullOrBlank()) {
                val botParsed = parsePolarisInHtml(botHtml)
                    ?: parseSjsBlobs(botHtml, shortcode)
                    ?: parseGlobalRegex(botHtml, shortcode)
                if (botParsed != null && botParsed.media.isNotEmpty()) {
                    com.socialgrab.app.core.AppLogger.log(
                        "IG", "Anonimo (Googlebot) OK: ${botParsed.media.size} media, l'account di Ale NON usato"
                    )
                    return botParsed.copy(usedAccount = false)
                }
            }
            com.socialgrab.app.core.AppLogger.log("IG", "Anonimo (Googlebot): nessun media, passo oltre")
        }
        // FIX v1.1.21 (richiesta di Ale: "10 minuti con estrazione"): se Ale
        // e' LOGGATO, il percorso veloce e' mediaInfo con la sessione (1-2
        // richieste) e SUBITO la WebView: i metodi anonimi (pagina, graphql,
        // embed) quasi sempre sbattono nel muro di login e sprecano decine
        // di secondi prima di arrivare alla WebView, che e' quella che funziona.
        var webViewTried = false
        if (session.isLoggedIn()) {
            val mediaIdFast = mediaIdFromShortcode(shortcode)
            if (mediaIdFast != null) {
                com.socialgrab.app.core.AppLogger.log("IG", "LOGGATO: mediaInfo con sessione subito (percorso veloce)")
                val fastInfo = tryMediaInfo(mediaIdFast, withSession = true)
                if (fastInfo != null) {
                    com.socialgrab.app.core.AppLogger.log(
                        "IG", "mediaInfo sessione: OK, ${fastInfo.media.size} media (percorso veloce)"
                    )
                    return fastInfo
                }
            }
            com.socialgrab.app.core.AppLogger.log("IG", "LOGGATO: mediaInfo sessione rifiutata, WebView direttamente")
            webViewTried = true
            try {
                webViewExtractor.extractInstagram(url).let { return it.copy(usedAccount = session.isLoggedIn()) }
            } catch (e: RateLimitException) {
                throw e
            } catch (e: ExtractionException) {
                com.socialgrab.app.core.AppLogger.log(
                    "IG", "WebView (percorso veloce) non riuscita: ${e.message}, provo i metodi lenti"
                )
                steps.append("webViewVeloce: ${e.message}; ")
            }
        }

        val page = fetchPostPage(shortcode)
        // v1.1.53 (direttiva di Ale: "se la mia anonima fa 1 file, e con
        // Googlebot ne prendi 3, mettili tutti e 4"): i metodi nativi NON si
        // fermano piu' al primo che risponde. Ogni parse aggiunge i suoi
        // media a un MERGE unico (dedup per URL) e si ritorna SOLO dopo
        // averli provati tutti: un carosello non arriva piu' monco perche'
        // un metodo ha visto solo la prima foto.
        val mergedMedia = mutableListOf<MediaItem>()
        var mergedMeta: ExtractedContent? = null
        fun collect(tag: String, c: ExtractedContent?): Boolean {
            if (c == null || c.media.isEmpty()) return false
            if (mergedMeta == null) mergedMeta = c
            mergedMedia.addAll(c.media)
            com.socialgrab.app.core.AppLogger.log("IG", "$tag: ${c.media.size} media -> merge")
            return true
        }
        com.socialgrab.app.core.AppLogger.log("IG", "Metodo paginaPost: ${page.html.length} byte ricevuti, parse in corso")
        collect("paginaPost/Polaris", parsePolarisInHtml(page.html))
        collect("paginaPost/blobJSON", parseSjsBlobs(page.html, shortcode))
        collect("paginaPost/regexGlobale", parseGlobalRegex(page.html, shortcode))
        // UA DESKTOP: il JSON con i media viene servito ai client desktop
        com.socialgrab.app.core.AppLogger.log("IG", "Provo la pagina del post con UA desktop")
        val desktopHtml = fetchPostPageWithUa(shortcode, UA_DESKTOP)
        if (desktopHtml != null && desktopHtml != page.html) {
            collect("paginaDesktop/blobJSON", parseSjsBlobs(desktopHtml, shortcode))
            collect("paginaDesktop/regexGlobale", parseGlobalRegex(desktopHtml, shortcode))
        }
        // FIX v1.1.48 (ricerca del 23/12, il trucco dei bot): Meta
        // server-renderizza il post COMPLETO coi media per i crawler dei
        // link-preview. GET con lo UA di Googlebot e gli stessi parser (la
        // selezione del post giusto per shortcode c'e' gia' in
        // parseSjsBlobs/walkForMedia): senza login.
        com.socialgrab.app.core.AppLogger.log("IG", "Provo la pagina del post con UA Googlebot (crawler dei link-preview)")
        // v1.1.50 (dal log v1.1.49: il reel DgkkA81sN7j riceveva una pagina
        // senza niente dentro): per i REEL la pagina canonica e' /reel/<code>/:
        // provo PRIMA la forma giusta, poi quella generica /p/
        val isReel = url.contains("/reel/")
        val botHtml = (if (isReel) fetchPostPageWithUa(shortcode, UA_GOOGLEBOT, "reel") else null)
            ?: fetchPostPageWithUa(shortcode, UA_GOOGLEBOT)
        if (botHtml != null) {
            collect("paginaGooglebot/blobJSON", parseSjsBlobs(botHtml, shortcode))
            collect("paginaGooglebot/regexGlobale", parseGlobalRegex(botHtml, shortcode))
            collect("paginaGooglebot/Polaris", parsePolarisInHtml(botHtml))
            // FIX v1.1.49: meta og: della pagina crawler (i bot delle anteprime
            // dei link leggono quelli) + diagnostica dei marker nel log
            com.socialgrab.app.core.AppLogger.log("IG", "paginaGooglebot marker: video_versions=${botHtml.contains("video_versions")}, og:video=${botHtml.contains("og:video")}, og:image=${botHtml.contains("og:image")}, fbcdn=${botHtml.contains("fbcdn")}")
            val ogVideoUrl = Regex("""property=["']og:video(?::url|:secure_url)?["'][^>]*content=["']([^"']+)["']""")
                .findAll(botHtml).map { it.groupValues[1] }
                .firstOrNull { it.contains("scontent") || it.contains("fbcdn") || it.contains("cdninstagram") }
            if (ogVideoUrl != null) {
                val u = JsonUtil.unescape(ogVideoUrl).replace("&amp;", "&")
                com.socialgrab.app.core.AppLogger.log("IG", "paginaGooglebot/og:video: tenuto DA PARTE (ultima spiaggia, dopo i siti)")
                lastResortOg = ExtractedContent(listOf(MediaItem(u, MediaKind.VIDEO)), "", "", "", 0L, ContentType.VIDEO)
            }
            val ogImageUrl = Regex("""property=["']og:image(?::secure_url)?["'][^>]*content=["']([^"']+)["']""")
                .findAll(botHtml).map { it.groupValues[1] }
                .firstOrNull { it.contains("scontent") || it.contains("fbcdn") || it.contains("cdninstagram") }
            if (ogImageUrl != null && lastResortOg == null) {
                val u = JsonUtil.unescape(ogImageUrl).replace("&amp;", "&")
                com.socialgrab.app.core.AppLogger.log("IG", "paginaGooglebot/og:image: tenuto DA PARTE (ultima spiaggia, dopo i siti)")
                lastResortOg = ExtractedContent(listOf(MediaItem(u, MediaKind.PHOTO)), "", "", "", 0L, ContentType.PHOTO)
            }
        }
        // v1.1.53: MERGE FINALE dei metodi nativi, tutti i media di tutti i
        // metodi, dedup sul percorso URL. Il primo parse riuscito fornisce
        // caption/autore/data/mi piace del post.
        if (mergedMedia.isNotEmpty()) {
            val distinct = mergedMedia.distinctBy { mediaKeyOf(it.url) }
            val m = mergedMeta
            val hasVideo = distinct.any { it.kind == MediaKind.VIDEO }
            val type = when {
                distinct.size > 1 -> ContentType.CAROUSEL
                hasVideo -> ContentType.VIDEO
                else -> ContentType.PHOTO
            }
            com.socialgrab.app.core.AppLogger.log("IG", "MERGE nativi: ${mergedMedia.size} media raccolti -> ${distinct.size} unici, ritorno")
            return ExtractedContent(distinct, m?.caption ?: "", m?.author ?: "", m?.postedAt ?: "", m?.likes ?: 0L, type)
        }
        com.socialgrab.app.core.AppLogger.log("IG", "paginaPost: nessun media trovato in nessun parse")
        steps.append("paginaPost: html=").append(page.html.length).append(" caratteri, nessun media; ")

        // 2. GraphQL logged-out (metodo del client web ufficiale)
        val gql = tryLoggedOutGraphql(shortcode, page)
        if (gql != null) return gql
        steps.append("graphql: nessun media; ")

        // 3. API media/info anonima con header dell'app
        val mediaId = mediaIdFromShortcode(shortcode)
        if (mediaId != null) {
            val info = tryMediaInfo(mediaId)
            if (info != null) return info
            steps.append("mediaInfo: rifiutata; ")
        }

        // 4. Pagina embed anonima (fallback storico)
        val embed = tryEmbed(shortcode)
        if (embed != null) return embed

        // 5. SOLO ORA, se tutti i metodi anonimi sono falliti: sessione
        if (session.isLoggedIn()) {
            com.socialgrab.app.core.AppLogger.log("IG", "uso sessione per: mediaInfo (metodi anonimi falliti)")
            if (mediaId != null) {
                val infoLogged = tryMediaInfo(mediaId, withSession = true)
                if (infoLogged != null) return infoLogged
            }
            com.socialgrab.app.core.AppLogger.log("IG", "uso sessione per: embed (metodi anonimi falliti)")
            val embedLogged = tryEmbed(shortcode, withSession = true)
            if (embedLogged != null) return embedLogged
        }
        steps.append("embed: nessun media; ")

        // 5. Estrazione con WebView headless: browser reale, aggira i blocchi anti-bot
        // (FIX v1.1.21: se la WebView e' gia' stata provata nel percorso
        // veloce da loggati, qui si va dritti all'errore senza rifare 30s)
        if (!webViewTried) {
            try {
                webViewExtractor.extractInstagram(url).let { return it.copy(usedAccount = session.isLoggedIn()) }
            } catch (e: ExtractionException) {
                throw ExtractionException(e.message.toString() + " | " + steps)
            }
        }
        throw PrivateContentException(
            "Contenuto non raggiungibile: potrebbe essere privato, rimosso o temporaneamente bloccato. Riprova tra poco. [$steps]"
        )

        throw PrivateContentException(
            "Contenuto non raggiungibile: potrebbe essere privato, rimosso o temporaneamente bloccato. Riprova tra poco."
        )
    }

    private data class PageInfo(val html: String, val csrf: String?, val lsd: String?)

    private fun fetchPostPageWithUa(shortcode: String, userAgent: String, path: String = "p"): String? {
        return runCatching {
            val request = Request.Builder()
                .url("https://www.instagram.com/$path/$shortcode/")
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            StealthHttpClient.client().newCall(request).execute().use { response ->
                val html = response.body?.string().orEmpty()
                com.socialgrab.app.core.AppLogger.log(
                    "IG", "GET pagina (UA=${userAgent.take(40)}...) -> HTTP ${response.code}, ${html.length} byte"
                )
                if (response.isSuccessful) html else null
            }
        }.getOrNull()
    }

    private fun fetchPostPage(shortcode: String): PageInfo {
        val request = Request.Builder()
            .url("https://www.instagram.com/p/$shortcode/")
            .header("User-Agent", StealthHttpClient.ua())
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            val html = response.body?.string().orEmpty()
            com.socialgrab.app.core.AppLogger.log("IG", "GET pagina post -> HTTP ${response.code}, ${html.length} byte")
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
            // v1.1.69 (audit): la query e' quella DESKTOP loggata fuori
            // (PolarisLoggedOutDesktopWWWPostRootContentQuery): la si
            // chiede con lo UA desktop, non con quello mobile
            .header("User-Agent", UA_DESKTOP)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Origin", "https://www.instagram.com")
            .header("Referer", "https://www.instagram.com/p/$shortcode/")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("X-FB-Friendly-Name", "PolarisLoggedOutDesktopWWWPostRootContentQuery")
            .header("X-CSRFToken", csrf)
            .header("X-FB-LSD", lsd)
            .header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
            .header("Cookie", "csrftoken=$csrf; ig_nrcb=1")
            .post(body)
        apiHeaders.forEach { (k, v) -> request.header(k, v) }

        StealthHttpClient.client().newCall(request.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            com.socialgrab.app.core.AppLogger.log(
                "IG", "graphql: HTTP ${response.code}, ${text.length} byte, body=${text.take(400)}"
            )
            if (text.contains("require_login") || text.contains("Attendi qualche minuto")) {
                if (session.isLoggedIn()) {
                    // FIX v1.1.16: loggato -> niente pausa e niente errore:
                    // si prosegue con gli altri metodi (sessione + WebView)
                    com.socialgrab.app.core.AppLogger.log(
                        "IG", "graphql: Instagram chiede attesa, ma la sessione c'e': proseguo senza pausa"
                    )
                    return null
                }
                com.socialgrab.app.net.DomainRateLimiter.get().pause("instagram.com", 90_000L)
                com.socialgrab.app.core.AppLogger.log("IG", "graphql: Instagram chiede login/attesa, dominio in pausa 90 s")
                throw RateLimitException(
                    "Instagram ha messo in attesa le richieste anonime: riprova tra 1 minuto oppure accedi da Impostazioni"
                )
            }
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

    /** Contenitore per i metadata raccolti durante lo scan ricorsivo. */
    private class MetaInfo {
        var caption = ""
        var author = ""
        var likes = 0L
        var takenAt = 0L
    }

    /**
     * Scan robusto dei blob <script type="application/json"> della pagina:
     * attraversa RICORSIVAMENTE ogni albero JSON cercando qualsiasi oggetto
     * che contenga image_versions2 o video_versions, a prescindere dal
     * percorso esatto in cui Instagram lo nasconde oggi.
     *
     * FIX v1.1.19: se nella pagina c'e' anche il JSON del post GIUSTO
     * (riconosciuto da "code"/"shortcode" uguali al codice nell'URL, o dal
     * pk uguale al media id), si restituiscono SOLO i suoi media: nella
     * pagina possono esserci anche post suggeriti, notizie e pubblicita'.
     */
    private fun parseSjsBlobs(html: String, shortcode: String? = null): ExtractedContent? {
        val blobs = Regex("""<script[^>]*type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html).map { it.groupValues[1] }.toList()
        com.socialgrab.app.core.AppLogger.log("IG", "Blob JSON nella pagina: ${blobs.size}")
        val media = mutableListOf<MediaItem>()
        val priority = mutableListOf<MediaItem>()
        val meta = MetaInfo()
        val mediaId = shortcode?.let { mediaIdFromShortcode(it) }
        for (blob in blobs) {
            val json = runCatching { JSONObject(blob) }.getOrNull() ?: continue
            walkForMedia(json, media, priority, meta, 0, shortcode, mediaId)
        }
        if (media.isEmpty() && priority.isEmpty()) return null
        val chosen = if (priority.isNotEmpty()) priority else media
        // FIX v1.1.20: dedupe sul PERCORSO URL, non sull'URL intero (firme diverse)
        val distinct = chosen.distinctBy { mediaKeyOf(it.url) }
        com.socialgrab.app.core.AppLogger.log(
            "IG",
            "Blob JSON: trovati ${distinct.size} media unici" +
                (if (priority.isNotEmpty()) " (solo post $shortcode)" else "")
        )
        val hasVideo = distinct.any { it.kind == MediaKind.VIDEO }
        val type = when {
            distinct.size > 1 -> ContentType.CAROUSEL
            hasVideo -> ContentType.VIDEO
            else -> ContentType.PHOTO
        }
        val postedAt = if (meta.takenAt > 0) SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY)
            .format(Date(meta.takenAt * 1000)) else ""
        return ExtractedContent(distinct, meta.caption, meta.author, postedAt, meta.likes, type)
    }

    private fun walkForMedia(
        node: Any?,
        out: MutableList<MediaItem>,
        priority: MutableList<MediaItem>,
        meta: MetaInfo,
        depth: Int,
        shortcode: String?,
        mediaId: String?
    ) {
        if (depth > 24) return
        when (node) {
            is JSONObject -> {
                val hasMedia = node.has("image_versions2") || node.has("video_versions")
                if (hasMedia) {
                    addApiMedia(out, node)
                    if (meta.caption.isBlank()) {
                        node.optJSONObject("caption")?.optString("text")?.let {
                            if (it.isNotBlank()) meta.caption = it
                        }
                    }
                    if (meta.author.isBlank()) {
                        node.optJSONObject("user")?.optString("username")?.let {
                            if (it.isNotBlank()) meta.author = it
                        }
                    }
                    if (meta.likes == 0L) node.optLong("like_count").let { if (it > 0) meta.likes = it }
                    if (meta.takenAt == 0L) node.optLong("taken_at").let { if (it > 0) meta.takenAt = it }
                }
                // FIX v1.1.19: questo nodo e' il post GIUSTO? Allora i suoi
                // media (carosello compreso, tutto il sottoalbero) hanno la
                // priorita' assoluta su tutto il resto trovato nella pagina
                val isThePost = shortcode != null &&
                    (node.optString("code") == shortcode || node.optString("shortcode") == shortcode ||
                        (mediaId != null && node.optString("pk") == mediaId))
                if (isThePost) {
                    collectSubtreeMedia(node, priority, 0)
                    if (meta.caption.isBlank()) {
                        node.optJSONObject("caption")?.optString("text")?.let {
                            if (it.isNotBlank()) meta.caption = it
                        }
                    }
                    if (meta.author.isBlank()) {
                        node.optJSONObject("user")?.optString("username")?.let {
                            if (it.isNotBlank()) meta.author = it
                        }
                    }
                    if (meta.likes == 0L) node.optLong("like_count").let { if (it > 0) meta.likes = it }
                    if (meta.takenAt == 0L) node.optLong("taken_at").let { if (it > 0) meta.takenAt = it }
                }
                for (key in node.keys()) {
                    walkForMedia(node.opt(key), out, priority, meta, depth + 1, shortcode, mediaId)
                }
            }
            is org.json.JSONArray -> {
                for (i in 0 until node.length()) {
                    walkForMedia(node.opt(i), out, priority, meta, depth + 1, shortcode, mediaId)
                }
            }
        }
    }

    /** Raccoglie TUTTI i media del sottoalbero (caroselli inclusi). */
    private fun collectSubtreeMedia(node: Any?, out: MutableList<MediaItem>, depth: Int) {
        if (depth > 24) return
        when (node) {
            is JSONObject -> {
                if (node.has("image_versions2") || node.has("video_versions")) {
                    addApiMedia(out, node)
                }
                for (key in node.keys()) {
                    collectSubtreeMedia(node.opt(key), out, depth + 1)
                }
            }
            is org.json.JSONArray -> {
                for (i in 0 until node.length()) {
                    collectSubtreeMedia(node.opt(i), out, depth + 1)
                }
            }
        }
    }

    /**
     * Ultima spiaggia: regex globali sull'HTML totale della pagina.
     * FIX v1.1.19: prima si prova a prendere SOLO l'oggetto JSON che contiene
     * il codice del post (la pagina puo' contenere anche pubblicita' e post
     * suggeriti); il vecchio scan totale resta come fallback.
     */
    private fun parseGlobalRegex(html: String, shortcode: String? = null): ExtractedContent? {
        if (shortcode != null) {
            val strict = strictFromHtml(html, shortcode)
            if (strict != null) {
                com.socialgrab.app.core.AppLogger.log("IG", "Regex globale: match rigoroso su $shortcode, ${strict.media.size} media")
                return strict
            }
        }
        val media = mutableListOf<MediaItem>()
        Regex(""""video_url":"([^"]+)"""").findAll(html).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(html).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        Regex(""""display_url":"([^"]+)"""").findAll(html).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.PHOTO))
        }
        Regex(""""image_versions2":\{"candidates":\[\{"width":(\d+),"height":\d+,"url":"([^"]+)"""")
            .findAll(html).forEach {
                val width = it.groupValues[1].toIntOrNull() ?: 0
                if (width >= 200) {
                    media.add(MediaItem(JsonUtil.unescape(it.groupValues[2]), MediaKind.PHOTO))
                }
            }
        if (media.isEmpty()) return null
        val distinct = media.distinctBy { it.url }
        com.socialgrab.app.core.AppLogger.log("IG", "Regex globale: trovati ${distinct.size} media unici")
        val hasVideo = distinct.any { it.kind == MediaKind.VIDEO }
        val type = when {
            distinct.size > 1 -> ContentType.CAROUSEL
            hasVideo -> ContentType.VIDEO
            else -> ContentType.PHOTO
        }
        val caption = Regex(""""edge_media_to_caption":\{"edges":\[\{"node":\{"text":"((?:[^"\\]|\\.)*)"""")
            .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
        val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
        return ExtractedContent(distinct, caption, author, "", 0, type)
    }

    /**
     * FIX v1.1.19: cerca nell'HTML l'oggetto JSON che contiene il codice del
     * post ("code"/"shortcode"/"pk" uguali a quelli dell'URL) e restituisce
     * SOLO i suoi media. Null se non c'e' nessun match.
     */
    private fun strictFromHtml(html: String, shortcode: String): ExtractedContent? {
        val mediaId = mediaIdFromShortcode(shortcode)
        val needles = mutableListOf(
            """"code":"$shortcode"""",
            """"shortcode":"$shortcode""""
        )
        if (mediaId != null) {
            needles.add(""""pk":"$mediaId"""")
            needles.add(""""media_id":"$mediaId"""")
        }
        val media = mutableListOf<MediaItem>()
        var bestObj = ""
        for (needle in needles) {
            var idx = html.indexOf(needle)
            while (idx >= 0) {
                val obj = enclosingObjectAt(html, idx)
                if (obj != null) {
                    // FIX v1.1.20: walk JSON con addApiMedia (un solo media per
                    // nodo: il video senza poster) e dedupe sul PERCORSO URL
                    // (le firme nei query params cambiano a ogni risposta)
                    val parsed = runCatching { JSONObject(obj) }.getOrNull()
                    val found = mutableListOf<MediaItem>()
                    if (parsed != null) {
                        collectSubtreeMedia(parsed, found, 0)
                    } else {
                        Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(obj).forEach {
                            found.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
                        }
                        Regex(""""image_versions2":\{"candidates":\[\{([^}]*?)\}"""").findAll(obj).forEach { m ->
                            val candidate = m.groupValues[1]
                            val url = Regex(""""url":"([^"]+)"""").find(candidate)?.groupValues?.get(1)
                                ?: return@forEach
                            val width = Regex(""""width":(\d+)"""").find(candidate)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            if (width >= 200) {
                                found.add(MediaItem(JsonUtil.unescape(url), MediaKind.PHOTO))
                            }
                        }
                    }
                    if (found.isNotEmpty()) {
                        media.addAll(found)
                        if (obj.length > bestObj.length) bestObj = obj
                    }
                }
                idx = html.indexOf(needle, idx + needle.length)
            }
        }
        val distinct = media.distinctBy { mediaKeyOf(it.url) }
        if (distinct.isEmpty()) return null
        val caption = Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
            .find(bestObj)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: Regex(""""edge_media_to_caption":\{"edges":\[\{"node":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(bestObj)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: ""
        val author = Regex(""""username":"([^"]+)"""")
            .find(bestObj)?.groupValues?.get(1).orEmpty()
        val hasVideo = distinct.any { it.kind == MediaKind.VIDEO }
        val type = when {
            distinct.size > 1 -> ContentType.CAROUSEL
            hasVideo -> ContentType.VIDEO
            else -> ContentType.PHOTO
        }
        return ExtractedContent(distinct, caption, author, "", 0, type)
    }

    /**
     * FIX v1.1.20: chiave di dedupe di un media = URL senza parametri query:
     * le URL dei media Instagram sono firmate nei query params e la firma
     * cambia a ogni risposta, quindi lo stesso file puo' avere URL diversi.
     */
    private fun mediaKeyOf(url: String): String =
        url.substringBefore('?').lowercase()

    /**
     * L'oggetto JSON che contiene l'indice [idx]: cammina all'indietro fino
     * alla '{' che apre l'oggetto e avanti fino alla '}' che lo chiude.
     * Null se non si trova o se l'oggetto e' gigantesco.
     */
    private fun enclosingObjectAt(text: String, idx: Int): String? {
        var depth = 0
        var start = -1
        var i = idx
        while (i >= 0) {
            val c = text[i]
            if (c == '}') depth++
            else if (c == '{') {
                if (depth == 0) {
                    start = i
                    break
                }
                depth--
            }
            i--
        }
        if (start < 0 || idx - start > 500_000) return null
        var d = 0
        var j = start
        while (j < text.length) {
            val c = text[j]
            if (c == '{') d++
            else if (c == '}') {
                d--
                if (d == 0) {
                    if (j - start > 500_000) return null
                    return text.substring(start, j + 1)
                }
            }
            j++
        }
        return null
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
                StealthHttpClient.instagramAppUa(context) else StealthHttpClient.ua())
            .header("Accept", "*/*")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
        // v1.1.67 (audit): le API dell'app (i.instagram.com) vogliono il set
        // COMPLETO di header X-IG-* con ID di dispositivo STABILI derivati
        // da ANDROID_ID: ID diversi a ogni richiesta = segnale da bot
        if (baseUrl.contains("i.instagram.com")) {
            request.header("X-IG-Device-ID", StealthHttpClient.igDeviceId(context))
            request.header("X-IG-Family-Device-ID", StealthHttpClient.igDeviceId(context))
            request.header("X-IG-Android-ID", StealthHttpClient.igAndroidId(context))
            request.header("X-IG-App-Region", "IT")
            request.header("X-IG-Bandwidth-KBPS", "-1.000")
            request.header("X-IG-Bandwidth-Delta-KBPS", "-1.000")
            request.header("X-IG-Bandwidth-Total-Mass-KBPS", "-1.000")
        }
        apiHeaders.forEach { (k, v) -> request.header(k, v) }
        client.newCall(request.build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            com.socialgrab.app.core.AppLogger.log(
                "IG", "mediaInfo GET $baseUrl -> HTTP ${response.code}, ${body.length} byte, body=${body.take(400)}"
            )
            if (body.contains("require_login") || body.contains("Attendi qualche minuto")) {
                if (session.isLoggedIn()) {
                    // FIX v1.1.16: loggato -> niente pausa del dominio:
                    // il tentativo con la sessione deve poter partire
                    // FIX v1.1.34 (dal log del 22/12): require_login con la
                    // sessione attiva significa che Instagram RIFIUTA la sessione:
                    // scaduta o con verifica di sicurezza pendente.
                    com.socialgrab.app.core.AppLogger.log(
                        "IG", "mediaInfo: Instagram RIFIUTA la sessione (require_login col login attivo: sessione scaduta o verifica pendente)"
                    )
                    return null
                }
                com.socialgrab.app.net.DomainRateLimiter.get().pause("instagram.com", 90_000L)
                com.socialgrab.app.core.AppLogger.log("IG", "mediaInfo: Instagram chiede login/attesa, dominio in pausa 90 s")
                return null
            }
            if (!response.isSuccessful) return null
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val item = json.optJSONArray("items")?.optJSONObject(0)
                ?: json.optJSONObject("item")
                ?: return null
            return runCatching { parseProductInfo(item, usedAccount = withSession) }.getOrNull()
        }
    }

    /** Converte il "product info" (struttura app: video_versions, image_versions2, carousel_media). */
    private fun parseProductInfo(product: JSONObject, usedAccount: Boolean = false): ExtractedContent {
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
        return ExtractedContent(media, caption, author, postedAt, likes, type, usedAccount = usedAccount)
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
            .header("User-Agent", StealthHttpClient.ua())
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        client.newCall(request).execute().use { response ->
            val html = response.body?.string().orEmpty()
            com.socialgrab.app.core.AppLogger.log(
                "IG", "embed: HTTP ${response.code}, ${html.length} byte, body=${html.take(400)}"
            )
            listOf("Restricted", "login", "consent").forEach {
                if (html.contains(it, ignoreCase = true)) {
                    com.socialgrab.app.core.AppLogger.log("IG", "embed: trovato marcatore '$it' nel body")
                }
            }
            if (!response.isSuccessful) return null
            if (html.contains("Page Not Found")) return null

            // I post pubblici con media incorporato espongono i dati nel JSON della pagina
            parsePolarisInHtml(html)?.let { return it.copy(usedAccount = withSession) }

            // FIX v1.1.33 (dal log di Ale del 21/12: l'embed "largo" prendeva
            // foto di ALTRI post e come autore il primo username nell'HTML,
            // che con il login attivo e' quello di Ale): senza il JSON del
            // post si restituisce null. Cosi' il flusso va in errore onesto e
            // subentrano i siti di download. Niente piu' regex larghe.
            com.socialgrab.app.core.AppLogger.log("IG", "embed: nessun JSON del post, niente media larghi (v1.1.33)")
            return null
        }
    }

    /**
     * Storie con sessione attiva: pagina della storia per ricavare il pk
     * dell'utente, poi /api/v1/feed/reels_media/?reel_ids={pk} (il metodo
     * provato). Ogni item ha video_versions o image_versions2.
     */
    private fun extractStoryViaReelsMedia(url: String): ExtractedContent? {
        com.socialgrab.app.core.AppLogger.log("IG", "Storia reels_media: risolvo pk da $url")
        // FIX v1.1.23 (storie che non scaricano neanche con il login): il pk
        // si risolve PRIMA dallo username che sta nell'URL (/stories/{user}/),
        // che e' SEMPRE il proprietario della storia. La pagina della storia
        // invece puo' contenere il pk di un ALTRO utente (ad es. quello
        // loggato): il vassoio reels_media partiva con l'id sbagliato e
        // tornava vuoto o rifiutato.
        var pk: String? = null
        val usernameFromUrl = Regex("""/stories/([A-Za-z0-9._]+)/""").find(url)?.groupValues?.get(1)
        if (usernameFromUrl != null) {
            pk = pkFromUsername(usernameFromUrl)
            if (pk != null) {
                com.socialgrab.app.core.AppLogger.log("IG", "Storia: pk=$pk dal profilo @$usernameFromUrl")
            }
        }
        if (pk == null) {
            val pageRequest = Request.Builder()
                .url(url)
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "text/html,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            session.client.newCall(pageRequest).execute().use { response ->
                val html = response.body?.string().orEmpty()
                com.socialgrab.app.core.AppLogger.log(
                    "IG", "Storia reels_media: pagina HTTP ${response.code}, ${html.length} byte"
                )
                pk = Regex(""""user":\{[^{]*?"pk":(\d+)""").find(html)?.groupValues?.get(1)
                    ?: Regex(""""pk":(\d{8,})""").find(html)?.groupValues?.get(1)
            }
        }
        if (pk == null) {
            com.socialgrab.app.core.AppLogger.log("IG", "Storia reels_media: pk non trovato (nemmeno via profilo)")
            return null
        }
        com.socialgrab.app.core.AppLogger.log("IG", "Storia reels_media: pk=$pk, chiamo l'API")

        val apiRequest = Request.Builder()
            .url("https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=$pk")
            .header("User-Agent", StealthHttpClient.ua())
            .header("Accept", "*/*")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
        apiHeaders.forEach { (k, v) -> apiRequest.header(k, v) }
        session.client.newCall(apiRequest.build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            com.socialgrab.app.core.AppLogger.log(
                "IG", "Storia reels_media: API HTTP ${response.code}, ${body.length} byte"
            )
            if (!response.isSuccessful) return null
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            val reels = json.optJSONObject("reels") ?: return null
            val keysIterator = reels.keys()
            val reelKey = if (keysIterator.hasNext()) keysIterator.next() else return null
            val items = reels.optJSONObject(reelKey)?.optJSONArray("items") ?: return null
            // FIX v1.1.28 (richiesta di Ale): il link di una storia e' l'ANCORA:
            // si scaricano la storia GIUSTA e TUTTE quelle messe DOPO (se il
            // link e' della prima di 15 -> tutte e 15). Prima (v1.1.27) si
            // prendeva solo quella esatta.
            val wantedId = Regex("""/stories/[A-Za-z0-9._]+/(\d+)""").find(url)?.groupValues?.get(1)
            val perItem = mutableListOf<List<MediaItem>>()
            var caption = ""
            var author = ""
            var takenAt = 0L
            var anchorIdx = -1
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                if (author.isBlank()) {
                    author = item.optJSONObject("user")?.optString("username").orEmpty()
                }
                if (takenAt == 0L) takenAt = item.optLong("taken_at")
                if (caption.isBlank()) {
                    caption = item.optJSONObject("caption")?.optString("text").orEmpty()
                }
                val one = mutableListOf<MediaItem>()
                addApiMedia(one, item)
                if (one.isNotEmpty()) {
                    perItem.add(one)
                    if (wantedId != null && anchorIdx < 0 && item.optString("pk") == wantedId) {
                        anchorIdx = perItem.size - 1
                    }
                }
            }
            val chosen: List<MediaItem> = if (wantedId != null && anchorIdx > 0) {
                com.socialgrab.app.core.AppLogger.log(
                    "IG", "Storia reels_media: DA QUELLA IN POI (item ${anchorIdx + 1} di ${perItem.size})"
                )
                perItem.drop(anchorIdx).flatten()
            } else perItem.flatten()
            if (chosen.isEmpty()) return null
            com.socialgrab.app.core.AppLogger.log("IG", "Storia reels_media: ${chosen.size} item trovati")
            val postedAt = if (takenAt > 0) SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ITALY)
                .format(Date(takenAt * 1000)) else ""
            return ExtractedContent(chosen.distinctBy { it.url }, caption, author, postedAt, 0, ContentType.STORY, usedAccount = session.isLoggedIn())
        }
    }

    /**
     * FIX v1.1.16: ricava il pk dell'utente dal suo username tramite
     * web_profile_info (serve per le storie quando la pagina della storia
     * non contiene il pk).
     */
    private fun pkFromUsername(username: String): String? {
        // Metodo 1: API web_profile_info (come fa il browser)
        val viaApi = runCatching {
            val request = Request.Builder()
                .url("https://www.instagram.com/api/v1/users/web_profile_info/?username=$username")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Dest", "empty")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "*/*")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "https://www.instagram.com/$username/")
                .build()
            session.client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                com.socialgrab.app.core.AppLogger.log(
                    "IG", "web_profile_info @$username: HTTP ${response.code}, ${body.length} byte"
                )
                if (!response.isSuccessful) return@runCatching null
                if (body.isBlank() || body.trimStart().startsWith("<")) {
                    com.socialgrab.app.core.AppLogger.log(
                        "IG", "web_profile_info @$username: risposta HTML (muro login?), non JSON"
                    )
                    return@runCatching null
                }
                org.json.JSONObject(body)
                    .optJSONObject("data")?.optJSONObject("user")?.optString("pk")
                    ?.takeIf { it.isNotBlank() && it != "null" }
            }
        }.getOrNull()
        if (viaApi != null) return viaApi
        // Metodo 2 (FIX v1.1.17): pagina del profilo in HTML: contiene
        // profilePage_<pk> e/o "pk":"<pk>" anche quando l'API risponde male
        return runCatching {
            val request = Request.Builder()
                .url("https://www.instagram.com/$username/")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            session.client.newCall(request).execute().use { response ->
                val html = response.body?.string().orEmpty()
                com.socialgrab.app.core.AppLogger.log(
                    "IG", "profilo @$username (HTML): HTTP ${response.code}, ${html.length} byte"
                )
                if (!response.isSuccessful) return@runCatching null
                Regex("profilePage_(\\d{6,})").find(html)?.groupValues?.get(1)
                    ?: Regex("\"pk\":\"(\\d{6,})\"").find(html)?.groupValues?.get(1)
                    ?: Regex("\\\"pk\\\":\\\"(\\d{6,})\\\"").find(html)?.groupValues?.get(1)
            }
        }.getOrNull()
    }

    private suspend fun extractStory(url: String): ExtractedContent {
        // FIX v1.1.25 (richiesta di Ale, priorita' massima: "storysaver.net e
        // jdownloader2 le scaricano senza login, IMPEGNATI"): i siti di
        // download non usano la WebView sulla pagina della storia (che e' un
        // muro di login), ma le API WEB ANONIME di Instagram. Ora le proviamo
        // anche noi, in ordine:
        //   1) API media/{id}/info con l'id della storia che sta nell'URL
        //      (/stories/{user}/{mediaId}): spesso risponde senza cookie
        //   2) reels_media del profilo risolvendo il pk dallo username
        //      (e' quello che fa storysaver: elenca le storie attive)
        //   3) WebView come ultima spiaggia
        // v1.2.19 (log 01/01, storia @hitthedoll persa dalla roulette da 100s
        // mentre storysaver la aveva): se nell'URL c'e' l'ID del media della
        // storia (/stories/{user}/{mediaId}) lo chiedo DIRETTAMENTE a mediaInfo,
        // PRIMA di ogni altra cosa e da loggato COME da sloggato: una richiesta
        // da ~1s al posto della roulette (reels_media -> pagina -> WebView ->
        // 3 siti). Il flag usedAccount resta onesto: senza login e' anonimo.
        val storyIdDirect = Regex("""/stories/[A-Za-z0-9._]+/(\d+)""").find(url)?.groupValues?.get(1)
        if (storyIdDirect != null) {
            com.socialgrab.app.core.AppLogger.log("IG", "Storia: id del media nell'URL ($storyIdDirect), provo mediaInfo diretta")
            val viaId = runCatching {
                tryMediaInfo(storyIdDirect, withSession = session.isLoggedIn())
            }.getOrNull()
            if (viaId != null && viaId.media.isNotEmpty()) {
                com.socialgrab.app.core.AppLogger.log("IG", "Storia via mediaInfo diretta: ${viaId.media.size} media")
                return ExtractedContent(
                    viaId.media, viaId.caption, viaId.author, viaId.postedAt,
                    viaId.likes, ContentType.STORY, usedAccount = session.isLoggedIn()
                )
            }
            com.socialgrab.app.core.AppLogger.log("IG", "Storia: mediaInfo diretta non riuscita, proseguo coi metodi lunghi")
        }
        if (!session.isLoggedIn()) {
            // 1) reels_media anonimo del profilo (pk dallo username pubblico)
            val viaReels = runCatching { extractStoryViaReelsMedia(url) }.getOrNull()
            if (viaReels != null && viaReels.media.isNotEmpty()) {
                com.socialgrab.app.core.AppLogger.log("IG", "Storia senza login via reels_media: ${viaReels.media.size} media")
                return viaReels
            }
            com.socialgrab.app.core.AppLogger.log("IG", "Storia senza login: reels_media non riuscita, provo la WebView")
            // 3) WebView come il browser (nella maggior parte dei casi e' il
            // muro di login, ma i profili molto popolari a volte caricano)
            try {
                return webViewExtractor.extractInstagram(url)
            } catch (e: ExtractionException) {
                com.socialgrab.app.core.AppLogger.log("IG", "Storia senza login non riuscita: ${e.message}")
                // FIX v1.1.26 (verita' detta ad Ale, dal log: TUTTI i metodi
                // anonimi provati e falliti): i siti tipo storysaver NON sono
                // magicamente senza login: usano ACCOUNT Instagram loro
                // (loggati, girano su server) e fanno le stesse chiamate API.
                // Instagram da IP mobile senza cookie blocca le storie: il
                // messaggio lo dice chiaro, senza far perdere tempo ad Ale.
                throw NeedsLoginException(
                    "Le storie sono visibili solo agli account loggati: Instagram le blocca " +
                        "per gli anonimi (i siti tipo storysaver usano account loro dietro le quinte). " +
                        "Accedi da Impostazioni una volta sola e le storie si scaricano"
                )
            }
        }
        // Metodo provato con sessione: reels_media (storie scadono in ~1h, download immediato).
        // reels_media con il pk dell'utente restituisce il vassoio COMPLETO:
        // TUTTE le storie attive dell'account (e' quello che vuole Ale quando
        // la storia del link non si trova: scarica tutte quelle dell'account).
        try {
            extractStoryViaReelsMedia(url)?.let { return it }
        } catch (e: ExtractionException) {
            com.socialgrab.app.core.AppLogger.log("IG", "Storia reels_media non riuscita: ${e.message}")
        }
        // Fallback 1: regex sull'HTML della pagina della storia
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", StealthHttpClient.ua())
            .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        val html = session.client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            com.socialgrab.app.core.AppLogger.log(
                "IG", "Storia fallback HTML: HTTP ${response.code}, ${body.length} byte"
            )
            if (response.isSuccessful && !body.contains("Page Not Found")) body else ""
        }
        if (html.isNotBlank()) {
            val items = mutableListOf<MediaItem>()
            Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
            }
            Regex(""""image_versions2":\{"candidates":\[\{"width":(\d+),"height":\d+,"url":"([^"]+)"""") .findAll(html).forEach {
                items.add(MediaItem(JsonUtil.unescape(it.groupValues[2]), MediaKind.PHOTO))
            }
            if (items.isNotEmpty()) {
                // FIX v1.1.27 (dal log di Ale: "mi sono usciti certi file di un
                // post vecchio che non c'entrano un cazzo"): l'HTML della
                // pagina storia contiene anche il vassoio del feed (storie di
                // ALTRI account). Se nell'URL c'e' l'id del media e la pagina
                // NON lo contiene, questi media NON sono della storia giusta:
                // li scarto e lascio proseguire verso la WebView filtrata.
                val storyMediaId = Regex("""/stories/[A-Za-z0-9._]+/(\d+)""").find(url)?.groupValues?.get(1)
                if (storyMediaId != null && !html.contains(storyMediaId)) {
                    com.socialgrab.app.core.AppLogger.log(
                        "IG", "Storia fallback HTML: ${items.size} media trovati ma il pk $storyMediaId non e' nella pagina: SCARTO (vassoio di altri account)"
                    )
                } else {
                    val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
                    return ExtractedContent(items.distinctBy { it.url }, "", author, "", 0, ContentType.STORY, usedAccount = true)
                }
            }
        }
        // Fallback 2 (FIX v1.1.17): WebView AUTENTICATA come ultima spiaggia.
        // Con i cookie di sessione nel CookieManager la pagina della storia
        // carica come nel browser e l'hook JS cattura i media anche quando
        // le API rispondono male.
        val username = Regex("/stories/([A-Za-z0-9._]+)/").find(url)?.groupValues?.get(1)
        try {
            val viaWebView = webViewExtractor.extractInstagram(url).copy(usedAccount = true)
            com.socialgrab.app.core.AppLogger.log(
                "IG", "Storia via WebView autenticata: ${viaWebView.media.size} media"
            )
            return viaWebView
        } catch (e: Exception) {
            com.socialgrab.app.core.AppLogger.log("IG", "Storia via WebView non riuscita: ${e.message}")
            val webViewError = e.message.orEmpty()
            if (webViewError.contains("update_risky_contactpoint") ||
                webViewError.contains("challenge_context") ||
                webViewError.contains("/challenge/") ||
                webViewError.contains("/accounts/login")
            ) {
                // FIX v1.1.34 (dal log del 22/12): Instagram dirotta OGNI pagina
                // sulla verifica di sicurezza update_risky_contactpoint quando
                // la sessione e' mezza bloccata (o la manda al login se scaduta).
                // La storia non c'entra: serve rifare il login e completare la
                // verifica. Errore chiaro e niente minuti persi sui siti.
                throw SessionBlockedException(
                    "Instagram ha bloccato o fatto scadere la sessione: apri Impostazioni, " +
                        "rifai il login e COMPLETA la verifica di sicurezza che ti propone (email o telefono)"
                )
            }
        }
        throw ExtractionException(
            if (!username.isNullOrBlank())
                "Nessuna storia attiva trovata per @$username: le storie durano 24 ore, " +
                    "quella del link potrebbe essere scaduta (provati: API storie, pagina, WebView)"
            else "Storia non disponibile: potrebbe essere scaduta o eliminata"
        )
    }
}
