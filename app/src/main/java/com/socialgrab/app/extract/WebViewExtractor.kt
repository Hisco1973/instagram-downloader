package com.socialgrab.app.extract

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Estrattore headless basato su WebView: carica la pagina del contenuto con
 * un browser Android REALE (TLS, JavaScript e cookie autentici) e intercetta
 * gli URL dei media richiesti dalla pagina, oltre a quelli incorporati
 * nell'HTML finale. Il WebView gira sul main thread (unica configurazione
 * affidabile su tutti i dispositivi); il chiamante resta bloccato sul suo
 * thread in attesa del risultato.
 */
class WebViewExtractor(private val context: Context) {

    private class CaptureResult(
        val mediaUrls: List<String>,
        val html: String,
        val title: String?,
        val finalUrl: String = "",
        val pageUrls: List<String> = emptyList()
    )

    private val captured = Collections.synchronizedSet(LinkedHashSet<String>())
    /** Media catturati dallo sniffer delle risposte /api/graphql. */
    private val apiCapturedMedia = Collections.synchronizedList(mutableListOf<MediaItem>())

    /** Legge l'HTML della pagina via JavaScript; se e' la pagina vera, chiude l'attesa. */
    private fun evaluateAndCapture(
        view: WebView,
        finishedUrl: String,
        latch: CountDownLatch,
        resultRef: AtomicReference<CaptureResult?>,
        done: AtomicBoolean,
        pageUrls: MutableList<String>
    ) {
        if (done.get()) return
        view.evaluateJavascript(
            "(function(){var m=function(p){var e=document.querySelector('meta[property=\"'+p+'\"]');return e?e.content:''};" +
                "return JSON.stringify({html:document.documentElement.outerHTML,title:document.title," +
                "ogdesc:m('og:description'),ogtitle:m('og:title'),ogvideo:m('og:video'),ogimage:m('og:image')})})()"
        ) { raw ->
            // evaluateJavascript restituisce il valore CODIFICATO in JSON:
            // va decodificato DUE volte (stringa JSON -> oggetto JSON)
            val decoded = if (raw.isNullOrBlank() || raw == "null") "" else {
                runCatching { org.json.JSONObject("{\"r\":$raw}").optString("r") }
                    .getOrDefault(raw)
            }
            val payload = if (decoded.isBlank()) null else {
                runCatching { org.json.JSONObject(decoded) }.getOrNull()
            }
            val html = payload?.optString("html") ?: ""
            val title = payload?.optString("title") ?: ""
            AppLogger.log(
                "WEBVIEW",
                "Lettura HTML: ${html.length} caratteri, titolo='$title', media intercettati=${captured.size}"
            )
            if (title.contains("non è disponibile") || title.contains("non e' disponibile") ||
                title.contains("not available", ignoreCase = true)
            ) {
                AppLogger.log("WEBVIEW", "Instagram/Threads sta mostrando il muro anonimo (titolo='$title')")
            }
            if (html.length > 20000 || captured.isNotEmpty()) {
                if (done.compareAndSet(false, true)) {
                    resultRef.set(CaptureResult(captured.toList(), html, title, finishedUrl, pageUrls.toList()))
                    latch.countDown()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadAndCapture(
        url: String,
        timeoutSeconds: Long,
        stopAtUrl: ((String) -> Boolean)? = null
    ): CaptureResult {
        AppLogger.log("WEBVIEW", "Avvio caricamento pagina: $url")
        captured.clear()
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<CaptureResult?>()
        val done = AtomicBoolean(false)
        val finishCount = AtomicInteger(0)
        val consentTries = AtomicInteger(0)
        val pageUrls = Collections.synchronizedList(mutableListOf<String>())
        val webViewRef = AtomicReference<WebView?>()
        val mainHandler = Handler(Looper.getMainLooper())

        mainHandler.post {
            try {
                val webView = WebView(context.applicationContext)
                webViewRef.set(webView)
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    loadsImagesAutomatically = true
                    mediaPlaybackRequiresUserGesture = false
                    cacheMode = WebSettings.LOAD_DEFAULT
                    userAgentString = StealthHttpClient.UA_CHROME_MOBILE
                }
                runCatching {
                    val cookies = android.webkit.CookieManager.getInstance()
                    cookies.setAcceptCookie(true)
                    cookies.setAcceptThirdPartyCookies(webView, true)
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest
                    ): Boolean {
                        val target = request.url.toString()
                        if (!target.startsWith("http")) {
                            AppLogger.log("WEBVIEW", "deep link bloccato: $target (la pagina resta caricata)")
                            return true
                        }
                        return false
                    }

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val u = request.url.toString()
                        // SNIFFER: le web app caricano i media via /api/graphql (POST con
                        // body non accessibile; le GET le eseguiamo noi e leggiamo il body)
                        if (u.contains("/api/graphql") && request.method.equals("GET", ignoreCase = true)) {
                            sniffApiBody(u)
                        }
                        if (isMediaUrl(u)) {
                            AppLogger.log("WEBVIEW", "Media intercettato: $u")
                            captured.add(u)
                        } else {
                            val lower = u.lowercase()
                            if ((lower.contains("cdninstagram") || lower.contains("scontent") ||
                                    lower.contains("tiktokcdn") || lower.contains("byteoversea")) &&
                                (lower.contains("/v/t") || lower.contains(".mp4") ||
                                    lower.contains(".jpg") || lower.contains(".webp"))
                            ) {
                                AppLogger.log("WEBVIEW", "Richiesta CDN vista (non catturata): $u")
                            }
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView, finishedUrl: String) {
                        // I deep link non web (es. barcelona://) non sono pagine HTML: ignora
                        if (!finishedUrl.startsWith("http")) {
                            AppLogger.log("WEBVIEW", "URL non web ignorato: $finishedUrl")
                            return
                        }
                        pageUrls.add(finishedUrl)
                        AppLogger.log("WEBVIEW", "Pagina caricata: $finishedUrl")
                        // Consenso cookie UE: premi "Accetta tutti" e attendi
                        // il caricamento della pagina vera.
                        val lowerUrl = finishedUrl.lowercase()
                        if ((lowerUrl.contains("consent") || lowerUrl.contains("privacy")) &&
                            consentTries.incrementAndGet() <= 2
                        ) {
                            view.evaluateJavascript(
                                "(function(){var bs=document.querySelectorAll('button,input[type=submit],a[role=button]');" +
                                    "for(var i=0;i<bs.length;i++){var t=((bs[i].textContent||'')+' '+(bs[i].getAttribute('aria-label')||''));" +
                                    "if(/accetta tutti|accept all|allow all|accetto|agree|va bene|ok/i.test(t)){" +
                                    "bs[i].click();return '1'}}return '0'})()"
                            ) { clicked ->
                                if (clicked == "\"1\"") {
                                    AppLogger.log("WEBVIEW", "Consenso cookie accettato, attesa nuova pagina")
                                    return@evaluateJavascript
                                }
                            }
                        }
                        stopAtUrl?.let { predicate ->
                            if (predicate(finishedUrl)) {
                                AppLogger.log("WEBVIEW", "URL target raggiunto: $finishedUrl")
                                if (done.compareAndSet(false, true)) {
                                    resultRef.set(CaptureResult(captured.toList(), "", null, finishedUrl, pageUrls.toList()))
                                    latch.countDown()
                                }
                                return
                            }
                        }
                        // Piu' tentativi di lettura: la pagina vera puo' arrivare dopo
                        // redirect e l'HTML puo' rendersi in ritardo (SPA)
                        for (delay in longArrayOf(4000, 9000, 15000, 21000)) {
                            mainHandler.postDelayed({ evaluateAndCapture(view, finishedUrl, latch, resultRef, done, pageUrls) }, delay)
                        }
                        // Piano B: scroll per forzare il lazy-load dei media
                        mainHandler.postDelayed({
                            if (!done.get()) {
                                view.evaluateJavascript(
                                    "window.scrollTo(0, 3000); " +
                                        "document.querySelectorAll('video').forEach(function(v){try{v.load()}catch(e){}}); " +
                                        "document.querySelectorAll('img').forEach(function(i){i.loading='eager';try{i.src=i.src}catch(e){}});"
                                ) { }
                                AppLogger.log("WEBVIEW", "Piano B: scroll per forzare il lazy-load dei media")
                            }
                        }, 8000)
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: android.webkit.WebResourceError
                    ) {
                        if (request.isForMainFrame) {
                            AppLogger.log("WEBVIEW", "Errore caricamento: ${error.description}")
                        }
                    }
                }
                webView.loadUrl(url)
            } catch (e: Exception) {
                AppLogger.log("WEBVIEW", "Errore creazione WebView: ${e.message}")
                latch.countDown()
            }
        }

        val completed = latch.await(timeoutSeconds, TimeUnit.SECONDS)
        if (!completed) {
            done.set(true)
            AppLogger.log(
                "WEBVIEW",
                "Timeout dopo ${timeoutSeconds}s (html=${resultRef.get()?.html?.length ?: 0} caratteri, " +
                    "media=${captured.size})"
            )
        }
        mainHandler.post {
            runCatching {
                webViewRef.get()?.stopLoading()
                webViewRef.get()?.destroy()
            }
        }
        return resultRef.get() ?: CaptureResult(captured.toList(), "", null, url, pageUrls.toList())
    }

    /**
     * Resolver via WebView per i link di condivisione (es. threads /share/):
     * carica la pagina, segue i redirect JavaScript e restituisce il primo
     * URL che matcha il predicato (es. contiene /post/), senza aspettare
     * il rendering completo.
     */
    suspend fun resolveUrlViaWebView(
        url: String,
        match: (String) -> Boolean,
        timeoutSeconds: Long = 20
    ): String? = withContext(Dispatchers.IO) {
        AppLogger.log("WEBVIEW", "Resolver URL: $url")
        val result = loadAndCapture(url, timeoutSeconds, stopAtUrl = match)
        result.pageUrls.firstOrNull(match)
    }

    /** Sniffer: esegue una GET /api/graphql con OkHttp e cattura i media nel body. */
    private fun sniffApiBody(url: String) {
        Thread {
            runCatching {
                val request = okhttp3.Request.Builder()
                    .url(url)
                    .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
                    .header("Accept", "*/*")
                    .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                    .header("Referer", "https://www.instagram.com/")
                    .build()
                StealthHttpClient.client().newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    AppLogger.log(
                        "WEBVIEW",
                        "Sniffer /api/graphql: HTTP ${response.code}, ${body.length} byte, media prima=${apiCapturedMedia.size}"
                    )
                    extractMediaFromText(body).forEach { apiCapturedMedia.add(it) }
                    AppLogger.log(
                        "WEBVIEW",
                        "Sniffer: dopo estrazione media=${apiCapturedMedia.size}"
                    )
                }
            }
        }.start()
    }

    /** Estrae URL media (video e foto) da un testo JSON/HTML qualsiasi. */
    private fun extractMediaFromText(text: String): List<MediaItem> {
        val media = mutableListOf<MediaItem>()
        Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(text).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        Regex(""""image_versions2":\{"candidates":\[\{"width":(\d+),"height":\d+,"url":"([^"]+)"""")
            .findAll(text).forEach {
                val width = it.groupValues[1].toIntOrNull() ?: 0
                if (width >= 200) {
                    media.add(MediaItem(JsonUtil.unescape(it.groupValues[2]), MediaKind.PHOTO))
                }
            }
        return media.distinctBy { it.url }
    }

    /** Descrizione diagnostica del risultato WebView, inclusa negli errori. */
    private fun diag(result: CaptureResult?): String {
        if (result == null) return "WebView: pagina non caricata (timeout o errore)"
        return "WebView: urlFinale=${result.finalUrl.ifBlank { "-" }}, titolo=${result.title ?: "-"}, " +
            "html=${result.html.length} caratteri, richiesteMedia=${result.mediaUrls.size}"
    }

    private fun isMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        // Escludi risorse statiche dell'app (favicon, icone, sprite) e avatar
        if (lower.contains("/rsrc.php") || lower.contains("static.cdninstagram.com") ||
            lower.contains("static.xx") || lower.contains("s150x150") || lower.contains("s320x320")
        ) return false
        val goodHost = lower.contains("scontent") || lower.contains("cdninstagr.am") ||
            lower.contains("video.cdninstagram") || lower.contains("tiktokcdn") ||
            lower.contains("tiktokv") || lower.contains("byteoversea") || lower.contains("muscdn")
        if (!goodHost) return false
        // I media Instagram a volte non hanno estensione: i media veri vivono
        // sotto /v/t..., quindi accettali anche senza estensione
        if (lower.contains("/v/t")) return true
        return lower.contains(".mp4") || lower.contains(".jpg") || lower.contains(".webp")
    }

    /** Foto plausibili dall'HTML: solo candidate con larghezza >= 400 (no icone/loghi). */
    private fun htmlPhotoUrls(html: String): List<String> {
        val urls = mutableListOf<Pair<Int, String>>()
        Regex(""""display_url":"([^"]+)"""").findAll(html).forEach {
            urls.add(2000 to JsonUtil.unescape(it.groupValues[1]))
        }
        Regex(""""image_versions2":\{"candidates":\[\{"width":(\d+),"height":\d+,"url":"([^"]+)"""")
            .findAll(html).forEach {
                urls.add((it.groupValues[1].toIntOrNull() ?: 0) to JsonUtil.unescape(it.groupValues[2]))
            }
        return urls.filter { it.first >= 200 }.sortedByDescending { it.first }
            .map { it.second }.distinct()
    }

    /**
     * Nel DOM renderizzato i media sono tag, non chiavi JSON: <img> (con
     * srcset), <video src>, <source src> e poster. Esclude risorse statiche,
     * avatar e URL blob.
     */
    private fun parseDomMedia(html: String): List<MediaItem> {
        val media = mutableListOf<MediaItem>()

        Regex("""<(video|source)[^>]*\ssrc="([^"]+)"""").findAll(html).forEach {
            val u = it.groupValues[2]
            if (u.startsWith("blob:")) {
                AppLogger.log("WEBVIEW", "URL blob scartato (non scaricabile)")
            } else if (u.startsWith("http") && u.lowercase().contains(".mp4")) {
                media.add(MediaItem(u.replace("&amp;", "&"), MediaKind.VIDEO))
            }
        }
        Regex("""<video[^>]*\sposter="([^"]+)"""").findAll(html).forEach {
            val u = it.groupValues[1]
            if (u.startsWith("http")) media.add(MediaItem(u.replace("&amp;", "&"), MediaKind.PHOTO))
        }

        Regex("""<img[^>]*>""").findAll(html).forEach { tagMatch ->
            val tag = tagMatch.value
            val srcset = Regex("""srcset="([^"]+)"""").find(tag)?.groupValues?.get(1)
            val plainSrc = Regex("""\ssrc="([^"]+)"""").find(tag)?.groupValues?.get(1)
            var bestUrl: String? = null
            var bestWidth = -1
            if (srcset != null) {
                srcset.split(",").forEach { candidate ->
                    val parts = candidate.trim().split(" ")
                    val u = parts.firstOrNull() ?: return@forEach
                    val w = parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: -1
                    if (u.startsWith("http") && w > bestWidth) {
                        bestWidth = w
                        bestUrl = u
                    }
                }
            }
            if (bestUrl == null) bestUrl = plainSrc?.takeIf { it.startsWith("http") }
            val u = bestUrl ?: return@forEach
            val unescaped = u.replace("&amp;", "&")
            val lower = unescaped.lowercase()
            if (lower.contains("/rsrc.php") || lower.contains("static.cdninstagram") ||
                lower.contains("data:image") || lower.contains("s150x150") ||
                lower.contains("s320x320") || lower.contains("profile_pic")
            ) return@forEach
            if (!(lower.contains("scontent") || lower.contains("cdninstagr.am") ||
                    lower.contains("cdninstagram") || lower.contains("byteoversea") ||
                    lower.contains("tiktokcdn"))
            ) return@forEach
            media.add(MediaItem(unescaped, MediaKind.PHOTO))
        }

        val distinct = media.distinctBy { it.url }
        distinct.take(5).forEach {
            val host = java.net.URI(it.url).host ?: "?"
            val ext = it.url.substringAfterLast('.', "").take(4)
            AppLogger.log("WEBVIEW", "Candidato DOM: $host .${ext.take(4)} (${it.kind})")
        }
        AppLogger.log("WEBVIEW", "DOM: ${distinct.size} media candidati trovati")
        return distinct
    }

    /** Estrae un contenuto Instagram (post, reel, carosello) dalla pagina reale. */
    suspend fun extractInstagram(url: String): ExtractedContent = withContext(Dispatchers.IO) {
        AppLogger.log("IG", "WebView: tentativo estrazione da $url")
        apiCapturedMedia.clear()
        val shortcode = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)

        var result = loadAndCapture(url, 30)
        // Per primo: i media catturati dallo sniffer delle risposte API
        if (apiCapturedMedia.isNotEmpty()) {
            val apiMedia = apiCapturedMedia.distinctBy { it.url }
            AppLogger.log("IG", "Media catturati dalle API GraphQL: ${apiMedia.size}")
            val hasVideo = apiMedia.any { it.kind == MediaKind.VIDEO }
            return@withContext ExtractedContent(
                apiMedia,
                Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                    .find(result.html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty(),
                Regex(""""username":"([^"]+)"""")
                    .find(result.html)?.groupValues?.get(1).orEmpty(),
                "",
                0,
                when {
                    hasVideo && apiMedia.size > 1 -> ContentType.CAROUSEL
                    hasVideo -> ContentType.VIDEO
                    apiMedia.size > 1 -> ContentType.CAROUSEL
                    else -> ContentType.PHOTO
                }
            )
        }
        parseInstagramCapture(url, result, isEmbed = false)?.let {
            AppLogger.log("IG", "WebView: estratti ${it.media.size} media (tipo ${it.contentType})")
            return@withContext it
        }
        // Secondo tentativo con la pagina embed (JS del client ufficiale)
        if (shortcode != null) {
            result = loadAndCapture("https://www.instagram.com/p/$shortcode/embed/captioned/", 30)
            parseInstagramCapture(url, result, isEmbed = true)?.let {
                AppLogger.log("IG", "WebView embed: estratti ${it.media.size} media")
                return@withContext it
            }
        }
        // Ultima spiaggia: nel DOM renderizzato i media sono <img>/<video>
        val dom = parseDomMedia(result.html)
        if (dom.isNotEmpty()) {
            val domVideos = dom.filter { it.kind == MediaKind.VIDEO }
            val domPhotos = dom.filter { it.kind == MediaKind.PHOTO }
            val domMedia: List<MediaItem> = when {
                (url.contains("/reel") || url.contains("/tv")) && domVideos.isNotEmpty() ->
                    listOf(domVideos.first())
                domVideos.isNotEmpty() && domPhotos.isEmpty() -> listOf(domVideos.first())
                domVideos.isNotEmpty() -> domVideos
                else -> domPhotos
            }
            AppLogger.log("IG", "WebView DOM: ${domMedia.size} media estratti")
            val domCaption = Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(result.html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
            val domAuthor = Regex(""""username":"([^"]+)"""")
                .find(result.html)?.groupValues?.get(1).orEmpty()
            return@withContext ExtractedContent(
                domMedia,
                domCaption,
                domAuthor,
                "",
                0,
                if (domMedia.size > 1) ContentType.CAROUSEL
                else if (domMedia.first().kind == MediaKind.VIDEO) ContentType.VIDEO
                else ContentType.PHOTO
            )
        }
        throw ExtractionException("Nessun media trovato nella pagina di Instagram [${diag(result)}]")
    }

    private fun parseInstagramCapture(url: String, capture: CaptureResult, isEmbed: Boolean): ExtractedContent? {
        val media = mutableListOf<MediaItem>()
        val html = capture.html

        Regex(""""video_url":"([^"]+)"""").findAll(html).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        capture.mediaUrls.filter { it.lowercase().contains(".mp4") }.forEach {
            media.add(MediaItem(it, MediaKind.VIDEO))
        }
        htmlPhotoUrls(html).forEach { media.add(MediaItem(it, MediaKind.PHOTO)) }
        capture.mediaUrls
            .filter { !it.lowercase().contains(".mp4") }
            .sortedByDescending { urlWidth(it) }
            .forEach { media.add(MediaItem(it, MediaKind.PHOTO)) }

        val distinct = media.distinctBy { it.url }
        if (distinct.isEmpty()) return null

        // Un reel ha un solo video: tieni solo il video migliore in quel caso
        val videos = distinct.filter { it.kind == MediaKind.VIDEO }
        val photos = distinct.filter { it.kind == MediaKind.PHOTO }
        val finalMedia: List<MediaItem> = when {
            videos.isNotEmpty() && photos.isEmpty() -> listOf(videos.first())
            videos.isNotEmpty() && !isEmbed &&
                (url.contains("/reel") || url.contains("/tv")) -> listOf(videos.first())
            videos.isNotEmpty() -> videos + photos.take(distinct.size)
            else -> photos
        }
        if (finalMedia.isEmpty()) return null

        val caption = Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
            .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
        val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()

        val hasVideo = finalMedia.any { it.kind == MediaKind.VIDEO }
        val type = when {
            hasVideo && finalMedia.size > 1 -> ContentType.CAROUSEL
            hasVideo -> ContentType.VIDEO
            finalMedia.size > 1 -> ContentType.CAROUSEL
            else -> ContentType.PHOTO
        }
        return ExtractedContent(finalMedia, caption, author, "", 0, type)
    }

    private fun urlWidth(url: String): Int =
        Regex("""/s(\d+)x\d+/""").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 640

    /** Estrae un post Threads (testo, foto e video) dalla pagina reale. */
    suspend fun extractThreads(url: String): ExtractedContent = withContext(Dispatchers.IO) {
        AppLogger.log("THREADS", "WebView: tentativo estrazione da $url")
        apiCapturedMedia.clear()
        val result = loadAndCapture(url, 30)
        // Per primo: i media catturati dallo sniffer delle risposte API
        if (apiCapturedMedia.isNotEmpty()) {
            val apiMedia = apiCapturedMedia.distinctBy { it.url }
            AppLogger.log("THREADS", "Media catturati dalle API GraphQL: ${apiMedia.size}")
            val hasVideo = apiMedia.any { it.kind == MediaKind.VIDEO }
            return@withContext ExtractedContent(
                apiMedia,
                Regex(""""text_post_info":\{"text":"((?:[^"\\]|\\.)*)"""")
                    .find(result.html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty(),
                Regex(""""username":"([^"]+)"""")
                    .find(result.html)?.groupValues?.get(1).orEmpty(),
                "",
                0,
                when {
                    hasVideo && apiMedia.size > 1 -> ContentType.CAROUSEL
                    hasVideo -> ContentType.VIDEO
                    apiMedia.size > 1 -> ContentType.ALBUM
                    else -> ContentType.PHOTO
                }
            )
        }
        val media = mutableListOf<MediaItem>()
        val html = result.html

        Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(html).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        result.mediaUrls.filter { it.lowercase().contains(".mp4") }.forEach {
            media.add(MediaItem(it, MediaKind.VIDEO))
        }
        htmlPhotoUrls(html).forEach { media.add(MediaItem(it, MediaKind.PHOTO)) }
        result.mediaUrls
            .filter { !it.lowercase().contains(".mp4") }
            .sortedByDescending { urlWidth(it) }
            .forEach { media.add(MediaItem(it, MediaKind.PHOTO)) }

        val distinct = media.distinctBy { it.url }
        if (distinct.isEmpty()) {
            // Nel DOM renderizzato i media sono <img>/<video>, non chiavi JSON
            val dom = parseDomMedia(result.html)
            if (dom.isNotEmpty()) {
                val domVideos = dom.filter { it.kind == MediaKind.VIDEO }
                val domPhotos = dom.filter { it.kind == MediaKind.PHOTO }
                val domMedia: List<MediaItem> = when {
                    domVideos.isNotEmpty() -> listOf(domVideos.first())
                    else -> domPhotos
                }
                AppLogger.log("THREADS", "WebView DOM: ${domMedia.size} media estratti")
                val domCaption = Regex(""""text_post_info":\{"text":"((?:[^"\\]|\\.)*)"""")
                    .find(result.html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                    ?: Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                        .find(result.html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                    ?: ""
                val domAuthor = Regex(""""username":"([^"]+)"""")
                    .find(result.html)?.groupValues?.get(1).orEmpty()
                return@withContext ExtractedContent(
                    domMedia,
                    domCaption,
                    domAuthor,
                    "",
                    0,
                    if (domMedia.size > 1) ContentType.ALBUM else ContentType.PHOTO
                )
            }
            throw ExtractionException("Nessun media trovato nella pagina Threads [${diag(result)}]")
        }
        // Un post Threads ha al piu' un video; i post foto hanno N immagini reali
        val videos = distinct.filter { it.kind == MediaKind.VIDEO }
        val photos = distinct.filter { it.kind == MediaKind.PHOTO }.take(10)
        val finalMedia: List<MediaItem> = when {
            videos.isNotEmpty() -> listOf(videos.first())
            else -> photos
        }

        val caption = Regex(""""text_post_info":\{"text":"((?:[^"\\]|\\.)*)"""")
            .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: ""
        val author = Regex(""""username":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()

        AppLogger.log("THREADS", "WebView: estratti ${finalMedia.size} media")
        val hasVideo = finalMedia.any { it.kind == MediaKind.VIDEO }
        val type = when {
            hasVideo && finalMedia.size > 1 -> ContentType.CAROUSEL
            hasVideo -> ContentType.VIDEO
            finalMedia.size > 1 -> ContentType.ALBUM
            else -> ContentType.PHOTO
        }
        return@withContext ExtractedContent(finalMedia, caption, author, "", 0, type)
    }

    /** Estrae un video TikTok dalla pagina reale (fallback). */
    suspend fun extractTikTok(url: String): ExtractedContent = withContext(Dispatchers.IO) {
        AppLogger.log("TIKTOK", "WebView: tentativo estrazione da $url")
        val result = loadAndCapture(url, 30)
        val media = mutableListOf<MediaItem>()
        val html = result.html
        Regex(""""playAddr":"((?:[^"\\]|\\.)*)"""").findAll(html).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        result.mediaUrls.filter { it.lowercase().contains(".mp4") }.forEach {
            media.add(MediaItem(it, MediaKind.VIDEO))
        }
        val distinct = media.distinctBy { it.url }
        if (distinct.isEmpty()) {
            throw ExtractionException("Nessun video trovato nella pagina TikTok [${diag(result)}]")
        }
        val caption = Regex(""""desc":"((?:[^"\\]|\\.)*)"""")
            .find(html)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
        val author = Regex(""""uniqueId":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
        AppLogger.log("TIKTOK", "WebView: video trovato")
        return@withContext ExtractedContent(
            listOf(distinct.first()), caption, author, "", 0, ContentType.VIDEO
        )
    }
}
