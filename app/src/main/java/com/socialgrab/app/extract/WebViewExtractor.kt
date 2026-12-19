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
        val finalUrl: String = ""
    )

    private val captured = Collections.synchronizedSet(LinkedHashSet<String>())

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadAndCapture(url: String, timeoutSeconds: Long): CaptureResult {
        AppLogger.log("WEBVIEW", "Avvio caricamento pagina: $url")
        captured.clear()
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<CaptureResult?>()
        val finishedOnce = AtomicBoolean(false)
        val consentTries = AtomicInteger(0)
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
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val u = request.url.toString()
                        if (isMediaUrl(u)) {
                            AppLogger.log("WEBVIEW", "Media intercettato: $u")
                            captured.add(u)
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView, finishedUrl: String) {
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
                                    view.postDelayed({ latch.countDown() }, 12000)
                                    return@evaluateJavascript
                                }
                            }
                        }
                        if (!finishedOnce.compareAndSet(false, true)) return
                        view.postDelayed({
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
                                    "HTML finale: ${html.length} caratteri, titolo='$title', media intercettati=${captured.size}"
                                )
                                resultRef.set(
                                    CaptureResult(captured.toList(), html, title, finishedUrl)
                                )
                                latch.countDown()
                            }
                        }, 6000)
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
            AppLogger.log("WEBVIEW", "Timeout dopo ${timeoutSeconds}s (pagina: ${resultRef.get() != null})")
        }
        mainHandler.post {
            runCatching {
                webViewRef.get()?.stopLoading()
                webViewRef.get()?.destroy()
            }
        }
        return resultRef.get() ?: CaptureResult(captured.toList(), "", null)
    }

    /** Descrizione diagnostica del risultato WebView, inclusa negli errori. */
    private fun diag(result: CaptureResult?): String {
        if (result == null) return "WebView: pagina non caricata (timeout o errore)"
        return "WebView: urlFinale=${result.finalUrl.ifBlank { "-" }}, titolo=${result.title ?: "-"}, " +
            "html=${result.html.length} caratteri, richiesteMedia=${result.mediaUrls.size}"
    }

    private fun isMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        val goodHost = lower.contains("cdninstagram.com") || lower.contains("cdninstagr.am") ||
            lower.contains("tiktokcdn") || lower.contains("tiktokv") ||
            lower.contains("byteoversea") || lower.contains("muscdn")
        if (!goodHost) return false
        // Escludi avatar, icone e miniature piccole (pattern sNNNxNNN nell'URL)
        val sizeHint = Regex("""/s(\d+)x\d+/""").find(lower)?.groupValues?.get(1)?.toIntOrNull()
        if (sizeHint != null && sizeHint < 400) return false
        if (lower.contains("s150x150") || lower.contains("s320x320") || lower.contains("static.xx")) return false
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
        return urls.filter { it.first >= 400 }.sortedByDescending { it.first }
            .map { it.second }.distinct()
    }

    /** Estrae un contenuto Instagram (post, reel, carosello) dalla pagina reale. */
    suspend fun extractInstagram(url: String): ExtractedContent = withContext(Dispatchers.IO) {
        AppLogger.log("IG", "WebView: tentativo estrazione da $url")
        val shortcode = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)

        var result = loadAndCapture(url, 30)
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
        val result = loadAndCapture(url, 30)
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
