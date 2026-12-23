package com.socialgrab.app.extract

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebChromeClient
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Estrattore headless basato su WebView: carica la pagina del contenuto con
 * un browser Android REALE (TLS, JavaScript e cookie autentici) e cattura i
 * media in tre modi, in ordine di affidabilita':
 *
 *  1. HOOK fetch/XHR iniettato NELLA pagina: le web app di Threads e
 *     Instagram caricano i media via POST /api/graphql, che non si possono
 *     intercettare da fuori (il body della POST non e' accessibile ad
 *     Android); ma le RISPOSTE si leggono dall'interno della pagina. L'hook
 *     viene PREPENDUTO al primo bundle JS della pagina (o iniettato durante
 *     il caricamento), wrappa fetch e XMLHttpRequest PRIMA che la web app
 *     li usi e salva in window.__sgMedia i body che contengono i media.
 *
 *  2. URL media richiesti dalla pagina (shouldInterceptRequest).
 *
 *  3. HTML/DOM renderizzato (regex sul JSON + tag img/video del DOM).
 *
 * Il WebView gira sul main thread (unica configurazione affidabile su tutti
 * i dispositivi); il chiamante resta bloccato sul suo thread in attesa.
 */
class WebViewExtractor(private val context: Context) {

    private class CaptureResult(
        val mediaUrls: List<String>,
        val html: String,
        val title: String?,
        val finalUrl: String = "",
        val pageUrls: List<String> = emptyList(),
        val apiMedia: List<MediaItem> = emptyList(),
        val apiRaw: List<String> = emptyList(),
        /** FIX v1.1.32: meta og:image/og:video della pagina (ultimi resort) */
        val ogImage: String = "",
        val ogVideo: String = ""
    )

    /**
     * FIX v1.1.27 (dal log di Ale: le storie richieste arrivavano con i media
     * di ALTRI account, tipo serenarossiofficial/gothcons, piu' le pubblicita'
     * del feed): quando la WebView loggata apre una storia, Instagram carica
     * anche il VASSOIO delle storie del feed (tutti gli account seguiti) e
     * l'hook cattura TUTTO. Questo filtro dice quale storia e' quella GIUSTA:
     * lo username del proprietario (dall'URL /stories/{user}/) e/o il pk del
     * media (dall'URL /stories/{user}/{mediaId}). Solo i media dell'oggetto
     * con quel pk, o dentro il sottoalbero di quell'utente, vengono accettati.
     */
    private class StoryFilter(val username: String?, val mediaId: String?)

    /**
     * Hook JS iniettato nella pagina: wrappa fetch e XMLHttpRequest prima
     * che la web app li usi e salva in window.__sgMedia le risposte che
     * contengono i media (video_versions / image_versions2). Idempotente:
     * installarlo due volte non fa niente.
     */
    private val HOOK_JS =
        "if(!window.__sgHookInstalled){window.__sgHookInstalled=1;window.__sgMedia=window.__sgMedia||[];window.__sgBlockedViews=0;" +
            // v1.1.18 ANONIMATO: le chiamate che registrano il "visualizzato"
            // delle storie NON partono proprio. Se l'URL e' un endpoint view/seen
            // oppure il body contiene la mutazione di seen, la richiesta viene
            // ingoiata e la pagina riceve una risposta vuota.
            "function __sgIsViewCall(u,b){try{u=(u||'')+'';b=(b==null?'':b)+'';" +
            "if(/instagram\\.com\\/api\\/v\\d+\\/media\\/.+\\/(view|viewed)/.test(u))return true;" +
            "if(u.indexOf('instagram.com/api')>-1&&/\\/(view|seen)\\/?$/.test(u.split('?')[0]))return true;" +
            "if(b.indexOf('StoryView')>-1||b.indexOf('_seen')>-1||b.indexOf('seen_by')>-1||b.indexOf('markStorySeen')>-1)return true;" +
            "return false}catch(e){return false}};" +
            "try{var of=window.fetch;" +
            "if(of){window.fetch=function(){" +
            "try{var au=(typeof arguments[0]==='string')?arguments[0]:((arguments[0]&&arguments[0].url)||'');" +
            "var ab=(arguments[1]&&arguments[1].body)||'';" +
            "if(__sgIsViewCall(au,ab)){window.__sgBlockedViews++;return Promise.resolve(new Response('{}',{status:200}))}}catch(e){}" +
            "var p=of.apply(this,arguments);" +
            "try{p.then(function(r){try{var c=r.clone();c.text().then(function(t){" +
            "if(t&&t.length<2100000&&(t.indexOf('video_versions')>-1||t.indexOf('image_versions2')>-1))" +
            "{window.__sgMedia.push(t)}}).catch(function(e){})}catch(e){}}).catch(function(e){})}catch(e){}" +
            "return p};}}catch(e){}" +
            "try{var oo=XMLHttpRequest.prototype.open,os=XMLHttpRequest.prototype.send;" +
            "XMLHttpRequest.prototype.open=function(m,u){try{this.__sgUrl=u}catch(e){}return oo.apply(this,arguments)};" +
            "XMLHttpRequest.prototype.send=function(b){var x=this;" +
            "try{if(__sgIsViewCall(x.__sgUrl,b)){window.__sgBlockedViews++;return}}catch(e){}" +
            "try{x.addEventListener('load',function(){try{var t=x.responseText;" +
            "if(t&&t.length<2100000&&(t.indexOf('video_versions')>-1||t.indexOf('image_versions2')>-1))" +
            "{window.__sgMedia.push(t)}}catch(e){}})}catch(e){}" +
            "return os.apply(this,arguments)};}catch(e){}}"

    /** Legge l'HTML della pagina via JavaScript; se ci sono media, chiude l'attesa. */
    private fun evaluateAndCapture(
        view: WebView,
        finishedUrl: String,
        latch: CountDownLatch,
        resultRef: AtomicReference<CaptureResult?>,
        done: AtomicBoolean,
        pageUrls: MutableList<String>,
        captured: MutableSet<String>,
        apiMedia: MutableList<MediaItem>,
        apiRaw: MutableList<String>,
        requireMedia: Boolean,
        wantCode: String?,
        storyFilter: StoryFilter?,
        finishCount: AtomicInteger,
        lastHtmlLen: AtomicInteger
    ) {
        if (done.get()) return
        view.evaluateJavascript(
            "(function(){var m=function(p){var e=document.querySelector('meta[property=\"'+p+'\"]');return e?e.content:''};" +
                "var sg='';try{sg=(window.__sgMedia||[]).slice(0,24).join('\\u0001')}catch(e){}" +
                "return JSON.stringify({html:document.documentElement.outerHTML,title:document.title," +
                "ogdesc:m('og:description'),ogtitle:m('og:title'),ogvideo:m('og:video'),ogimage:m('og:image'),sg:sg})})()"
        ) { raw ->
            if (done.get()) return@evaluateJavascript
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
            val sg = payload?.optString("sg").orEmpty()
            if (sg.isNotBlank()) {
                val texts = sg.split('\u0001').filter { it.isNotBlank() }
                var added = 0
                for (t in texts) {
                    apiRaw.add(t)
                    val found = walkCapturedText(t, wantCode, storyFilter)
                    found.forEach { apiMedia.add(it) }
                    added += found.size
                }
                AppLogger.log(
                    "WEBVIEW",
                    "Hook API: ${texts.size} risposte catturate, $added media estratti (totale ${apiMedia.size})"
                )
            }
            AppLogger.log(
                "WEBVIEW",
                "Lettura HTML: ${html.length} caratteri, titolo='$title', media intercettati=${captured.size}, media API=${apiMedia.size}"
            )
            if (title.contains("non è disponibile") || title.contains("non e' disponibile") ||
                title.contains("not available", ignoreCase = true)
            ) {
                AppLogger.log("WEBVIEW", "Instagram/Threads sta mostrando il muro anonimo (titolo='$title')")
            }
            // FIX v1.1.27: per le STORIE i media contano SOLO se sono della
            // storia giusta (filtro pk/proprietario). Le URL intercettate a
            // rete (captured) sono quasi sempre il vassoio di altri account
            // e le pubblicita': non fanno chiudere l'attesa. Cosi' la WebView
            // resta viva finche' non arriva la risposta della storia GIUSTA.
            val mediaFound = if (storyFilter != null) apiMedia.isNotEmpty()
            else captured.isNotEmpty() || apiMedia.isNotEmpty()
            // FIX v1.1.32 (dal log di Ale del 21/12/2026, post Threads
            // DhKvifxGQUj): con requireMedia la cattura si chiudeva alla
            // TERZA lettura anche con ZERO media, mentre l'HTML stava ANCORA
            // crescendo (356k -> 381k caratteri tra una lettura e l'altra):
            // la pagina non aveva finito di idratare il post e l'app si
            // arrendeva prima che i media spuntassero. Ora con requireMedia e
            // nessun media si chiude solo se l'HTML e' STABILE (entro il 2%
            // tra due letture consecutive): se la pagina sta ancora caricando
            // si continua ad aspettare, fino al timeout della cattura.
            val prevLen = lastHtmlLen.get()
            lastHtmlLen.set(html.length)
            val stable = prevLen <= 0 || kotlin.math.abs(html.length - prevLen) * 100 / prevLen < 2
            val htmlEnough = html.length > 20000 &&
                (!requireMedia || (finishCount.incrementAndGet() >= 3 && stable))
            if (mediaFound || htmlEnough) {
                if (done.compareAndSet(false, true)) {
                    resultRef.set(
                        CaptureResult(
                            captured.toList(), html, title, finishedUrl,
                            pageUrls.toList(), apiMedia.toList(), apiRaw.toList(),
                            payload?.optString("ogimage").orEmpty(),
                            payload?.optString("ogvideo").orEmpty()
                        )
                    )
                    latch.countDown()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun loadAndCapture(
        url: String,
        timeoutSeconds: Long,
        stopAtUrl: ((String) -> Boolean)? = null,
        requireMedia: Boolean = false,
        wantCode: String? = null,
        storyFilter: StoryFilter? = null
    ): CaptureResult {
        AppLogger.log("WEBVIEW", "Avvio caricamento pagina: $url")
        val captured = Collections.synchronizedSet(LinkedHashSet<String>())
        val apiMedia = Collections.synchronizedList(mutableListOf<MediaItem>())
        val apiRaw = Collections.synchronizedList(mutableListOf<String>())
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<CaptureResult?>()
        val done = AtomicBoolean(false)
        val finishCount = AtomicInteger(0)
        val lastHtmlLen = AtomicInteger(0)
        val consentTries = AtomicInteger(0)
        val hookInjected = AtomicBoolean(false)
        val progressHook = AtomicBoolean(false)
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
                webView.webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView, newProgress: Int) {
                        // Backup: se l'iniezione nel bundle JS non e' riuscita,
                        // inietta l'hook appena la pagina inizia a girare
                        if (newProgress in 10..99 && !progressHook.get()) {
                            progressHook.set(true)
                            view.evaluateJavascript(HOOK_JS) { }
                            AppLogger.log("WEBVIEW", "Hook fetch/XHR iniettato (progress $newProgress%)")
                        }
                    }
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
                        // v1.1.18 ANONIMATO (richiesta di Ale): blocca anche a
                        // livello di rete le chiamate che registrano il
                        // "visualizzato" delle storie su instagram.com. La
                        // pagina riceve una risposta vuota: chi ha pubblicato
                        // la storia NON vede Ale nella lista dei visualizzatori.
                        val lowerPath = request.url.encodedPath.orEmpty().lowercase()
                        if ((u.contains("instagram.com") || u.contains("cdninstagram")) &&
                            (lowerPath.endsWith("/view") || lowerPath.endsWith("/view/") ||
                                lowerPath.endsWith("/viewed") || lowerPath.endsWith("/viewed/") ||
                                lowerPath.endsWith("/seen") || lowerPath.endsWith("/seen/"))
                        ) {
                            AppLogger.log("WEBVIEW", "Chiamata 'visualizzato' BLOCCATA: $u")
                            return WebResourceResponse("application/json", "utf-8", java.io.ByteArrayInputStream("{}".toByteArray()))
                        }
                        // INIEZIONE DELL'HOOK: prepend al PRIMO bundle JS della
                        // pagina, cosi' wrappa fetch/XHR prima che la web app
                        // faccia le chiamate /api/graphql (POST: le risposte
                        // si leggono solo dall'interno della pagina)
                        val path = request.url.encodedPath.orEmpty()
                        if (!hookInjected.get() && !request.isForMainFrame &&
                            (path.endsWith(".js") || u.contains(".js?")) &&
                            (u.contains("cdninstagram") || u.contains("instagram") ||
                                u.contains("threads") || u.contains("tiktok"))
                        ) {
                            val injected = injectHookIntoBundle(request)
                            if (injected != null) {
                                hookInjected.set(true)
                                AppLogger.log("WEBVIEW", "Hook fetch/XHR iniettato nel bundle $path")
                                return injected
                            }
                        }
                        if (u.contains("/api/graphql") && request.method.equals("GET", ignoreCase = true)) {
                            sniffApiBody(u, apiMedia, wantCode, storyFilter)
                        }
                        if (isMediaUrl(u)) {
                            AppLogger.log("WEBVIEW", "Media intercettato: $u")
                            // FIX v1.1.41: i video DASH arrivano con parametri di
                            // range (bytestart/byteend): senza strip il download
                            // prendeva un frammento da ~1200 byte
                            captured.add(stripByteRange(u))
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
                                    resultRef.set(
                                        CaptureResult(
                                            captured.toList(), "", null, finishedUrl,
                                            pageUrls.toList(), apiMedia.toList(), apiRaw.toList()
                                        )
                                    )
                                    latch.countDown()
                                }
                                return
                            }
                        }
                        // Piu' tentativi di lettura: la pagina vera puo' arrivare dopo
                        // redirect e l'HTML puo' rendersi in ritardo (SPA)
                        // FIX v1.1.45 (richiesta di Ale: massimo pochi secondi per post):
                        // le letture erano a 3/6/10/14s = 14 secondi SPESI per ogni
                        // pagina che non aveva niente. Ora 1.5/3/4.5s.
                        for (delay in longArrayOf(1500, 3000, 4500)) {
                            mainHandler.postDelayed({
                                evaluateAndCapture(
                                    view, finishedUrl, latch, resultRef, done, pageUrls,
                                    captured, apiMedia, apiRaw, requireMedia, wantCode, storyFilter, finishCount,
                                    lastHtmlLen
                                )
                            }, delay)
                        }
                        // Piano B: scroll per forzare il lazy-load dei media
                        mainHandler.postDelayed({
                            if (!done.get()) {
                                view.evaluateJavascript(
                                    "window.scrollTo(0, 3000); " +
                                        "document.querySelectorAll('video').forEach(function(v){try{v.muted=true;v.load();v.play().catch(function(e){})}catch(e){}}); " +
                                        "document.querySelectorAll('img').forEach(function(i){i.loading='eager';try{i.src=i.src}catch(e){}});"
                                ) { }
                                AppLogger.log("WEBVIEW", "Piano B: scroll per forzare il lazy-load dei media")
                            }
                        }, 2500)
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
                    "media=${captured.size}, mediaAPI=${apiMedia.size})"
            )
        }
        mainHandler.post {
            runCatching {
                webViewRef.get()?.stopLoading()
                webViewRef.get()?.destroy()
            }
        }
        return resultRef.get() ?: CaptureResult(
            captured.toList(), "", null, url, pageUrls.toList(), apiMedia.toList(), apiRaw.toList()
        )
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

    /**
     * FIX v1.1.26 (velocita' Threads, dal log di Ale): durante la risoluzione
     * delle share il WebView gia' carica il post vero e l'hook GIa' intercetta
     * i media. Prima l'app buttava via quella cattura, ricaricava la pagina
     * con i GET diretti e poi faceva una SECONDA WebView uguale: 20-30s di
     * attesa sprecati per lo stesso post. Questo metodo fa UN SOLO passaggio:
     * carica la share, segue il redirect JavaScript al post, cattura tutto e
     * ritorna il post gia' estratto. Se la cattura non produce media ritorna
     * null e il chiamante continua col percorso normale (ma con l'URL
     * canonico gia' risolto, quindi senza il secondo resolver).
     */
    suspend fun extractThreadsShare(
        url: String,
        timeoutSeconds: Long = 30
    ): Pair<ExtractedContent?, String?> = withContext(Dispatchers.IO) {
        AppLogger.log("WEBVIEW", "Share Threads: risoluzione + estrazione in un solo passaggio")
        val result = loadAndCapture(url, timeoutSeconds, requireMedia = true)
        val resolved = (result.pageUrls.firstOrNull { it.contains("/post/") } ?: result.finalUrl)
            .takeIf { it.contains("/post/") }
            ?.substringBefore("?")
        if (resolved != null) {
            AppLogger.log("WEBVIEW", "Share risolta: $resolved")
        }
        // 1) Fast path: media dalle risposte API GraphQL catturate dall'hook
        if (result.apiMedia.isNotEmpty()) {
            val apiMedia = result.apiMedia.distinctBy { mediaKey(it.url) }
            AppLogger.log("THREADS", "Fast path share: ${apiMedia.size} media dalle API GraphQL")
            val raw = result.apiRaw.joinToString("").take(500000)
            val caption = Regex(""""text_post_info":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(raw)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                ?: Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                    .find(raw)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                ?: ""
            val author = Regex(""""username":"([^"]+)"""").find(raw)?.groupValues?.get(1).orEmpty()
            val hasVideo = apiMedia.any { it.kind == MediaKind.VIDEO }
            val type = when {
                hasVideo && apiMedia.size > 1 -> ContentType.CAROUSEL
                hasVideo -> ContentType.VIDEO
                apiMedia.size > 1 -> ContentType.ALBUM
                else -> ContentType.PHOTO
            }
            return@withContext Pair(ExtractedContent(apiMedia, caption, author, "", 0, type), resolved)
        }
        // 2) Fast path: media URL intercettati a rete (immagini/video del CDN)
        if (result.mediaUrls.isNotEmpty()) {
            // FIX v1.1.41 (post Threads che non scaricavano): il player dei
            // video Threads chiede il file a PEZZETTI (DASH, bytestart/byteend
            // gia' ripuliti da stripByteRange alla cattura) e spesso l'hook
            // vede SOLO la traccia AUDIO (efg "..._audio"): scaricare un
            // pezzetto d'audio non e' scaricare il post. Se tra gli mp4 non
            // c'e' nessuna traccia video, lascio perdere il fast path e passo
            // al percorso normale (scan dell'HTML e poi siti esterni, che
            // lavorano lato server come i bot di Telegram).
            val allVideos = result.mediaUrls.filter { it.lowercase().contains(".mp4") }
            val soloAudioDash = allVideos.isNotEmpty() && allVideos.all { efgSaysAudio(it) }
            val videos = if (soloAudioDash) {
                AppLogger.log("THREADS", "Fast path share: solo tracce AUDIO DASH (${allVideos.size} url), niente video vero: passo al percorso normale")
                emptyList()
            } else {
                allVideos
            }
            val photos = result.mediaUrls
                .filter { !it.lowercase().contains(".mp4") }
                .sortedByDescending { urlWidth(it) }
            var media: List<MediaItem> = (if (videos.isNotEmpty()) videos.take(1) else photos.take(10))
                .map { MediaItem(it, if (it.lowercase().contains(".mp4")) MediaKind.VIDEO else MediaKind.PHOTO) }
                .distinctBy { it.url }
            // FIX v1.1.42 (il video del post mancava): il player serve il video
            // via blob/MSE e spesso NON passa dalla rete, ma il JSON SSR
            // dell'HTML gia' caricato ce l'ha. Se tra i catturati non c'e'
            // nessun video, aggiungo i video trovati nell'HTML della pagina.
            if (media.none { it.kind == MediaKind.VIDEO }) {
                val htmlVideos = runCatching { extractMediaFromText(result.html) }.getOrDefault(emptyList())
                    .filter { it.kind == MediaKind.VIDEO }
                    .distinctBy { mediaKey(it.url) }
                if (htmlVideos.isNotEmpty()) {
                    AppLogger.log("THREADS", "Fast path share: +${htmlVideos.size} video dall'HTML della pagina (il player non li serve via rete)")
                    media = (media + htmlVideos).distinctBy { mediaKey(it.url) }
                }
            }
            if (media.isNotEmpty()) {
                AppLogger.log("THREADS", "Fast path share: ${media.size} media URL intercettati")
                val author = resolved
                    ?.let { Regex("""/@([A-Za-z0-9._]+)/post/""").find(it)?.groupValues?.get(1) }
                    .orEmpty()
                val hasVideo = media.any { it.kind == MediaKind.VIDEO }
                val type = when {
                    hasVideo && media.size > 1 -> ContentType.CAROUSEL
                    hasVideo -> ContentType.VIDEO
                    media.size > 1 -> ContentType.ALBUM
                    else -> ContentType.PHOTO
                }
                return@withContext Pair(ExtractedContent(media, "", author, "", 0, type), resolved)
            }
        }
        // 3) Niente catturato: il chiamante prosegue col percorso normale
        //    usando l'URL canonico risolto (se c'e')
        AppLogger.log("WEBVIEW", "Fast path share: nessun media catturato, passo al percorso normale")
        Pair(null, resolved)
    }

    /**
     * Scarica il bundle JS con OkHttp e gli PREPARA davanti l'hook: cosi'
     * l'hook gira come prima istruzione del bundle, prima che la web app
     * definisca le sue chiamate fetch/XHR. Se qualcosa va storto restituisce
     * null e il WebView carica il bundle originale.
     */
    private fun injectHookIntoBundle(request: WebResourceRequest): WebResourceResponse? {
        return runCatching {
            val rb = okhttp3.Request.Builder().url(request.url.toString())
            for ((k, v) in request.requestHeaders) {
                val lk = k.lowercase()
                if (lk == "accept-encoding" || lk == "host" || lk == "connection" ||
                    lk == "content-length" || lk == "cookie"
                ) continue
                rb.header(k, v)
            }
            StealthHttpClient.client().newCall(rb.build()).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string().orEmpty()
                if (body.isBlank() || body.length > 6_000_000) return null
                val ins = ByteArrayInputStream((HOOK_JS + "\n;" + body).toByteArray(Charsets.UTF_8))
                val wrr = WebResourceResponse("application/javascript", "utf-8", ins)
                val headers = mutableMapOf<String, String>()
                for (name in listOf(
                    "Access-Control-Allow-Origin", "Access-Control-Allow-Credentials",
                    "Cache-Control", "ETag", "Vary", "Timing-Allow-Origin"
                )) {
                    response.header(name)?.let { headers[name] = it }
                }
                wrr.responseHeaders = headers
                return wrr
            }
        }.getOrNull()
    }

    /** Sniffer: esegue una GET /api/graphql con OkHttp e cattura i media nel body. */
    private fun sniffApiBody(url: String, apiMedia: MutableList<MediaItem>, wantCode: String?, storyFilter: StoryFilter? = null) {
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
                        "Sniffer /api/graphql GET: HTTP ${response.code}, ${body.length} byte"
                    )
                    // FIX v1.1.27: per le storie l'estrazione regex libera
                    // (senza filtro) immetterebbe il vassoio di altri account:
                    // si usa solo il walk filtrato
                    if (storyFilter == null) {
                        extractMediaFromText(body).forEach { apiMedia.add(it) }
                    }
                    walkCapturedText(body, wantCode, storyFilter).forEach { apiMedia.add(it) }
                }
            }
        }.start()
    }

    /**
     * Estrae i media da una risposta API catturata dall'hook (o sniffata):
     * attraversa RICORSIVAMENTE il JSON cercando gli oggetti con
     * video_versions / image_versions2 (caroselli inclusi). Se wantCode e'
     * impostato (il codice del post nell'URL), i media del post GIUSTO hanno
     * la priorita' su quelli di risposte/quote di altri post.
     *
     * FIX v1.1.27: se storyFilter e' impostato (storie), si accettano SOLO i
     * media della storia giusta: l'oggetto con il pk del media dell'URL, o
     * dentro il sottoalbero dell'utente proprietario. Il vassoio delle storie
     * del feed (altri account) e le pubblicita' vengono scartati.
     */
    private fun walkCapturedText(text: String, wantCode: String?, storyFilter: StoryFilter? = null): List<MediaItem> {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val priority = mutableListOf<MediaItem>()
        val all = mutableListOf<MediaItem>()
        walkJsonNode(json, priority, all, wantCode, 0, storyFilter, false)
        val chosen = if (wantCode != null && priority.isNotEmpty()) priority else all
        return chosen.distinctBy { it.url }
    }

    private fun walkJsonNode(
        node: Any?,
        priority: MutableList<MediaItem>,
        all: MutableList<MediaItem>,
        wantCode: String?,
        depth: Int,
        story: StoryFilter? = null,
        storyMatch: Boolean = false
    ) {
        if (depth > 24) return
        when (node) {
            is JSONObject -> {
                // FIX v1.1.27 (storie): questo oggetto "parla" della storia
                // giusta se ha il pk/id del media dell'URL, o se contiene lo
                // username del proprietario (diretto, in "user" o in
                // "owner"."user"). Il match vale per tutto il sottoalbero.
                val selfMatch = story != null && (
                    (story.mediaId != null &&
                        (node.optString("pk") == story.mediaId || node.optString("id") == story.mediaId)) ||
                        (story.username != null && (
                            node.optString("username") == story.username ||
                                node.optJSONObject("user")?.optString("username") == story.username ||
                                node.optJSONObject("owner")?.optJSONObject("user")?.optString("username") == story.username
                            ))
                    )
                val inMatch = storyMatch || selfMatch
                if (node.has("video_versions") || node.has("image_versions2")) {
                    val items = mutableListOf<MediaItem>()
                    addNodeMedia(items, node)
                    if (story != null) {
                        // Storie: SOLO i media della storia giusta, e MAI i
                        // creativi delle pubblicita' (bucket t45/t51.71878) o
                        // le risorse statiche (t39)
                        if (inMatch) {
                            items.removeAll { isAdOrStaticUrl(it.url) }
                            all.addAll(items)
                        }
                    } else {
                        all.addAll(items)
                        if (wantCode != null && node.optString("code") == wantCode) {
                            priority.addAll(items)
                        }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    walkJsonNode(node.opt(keys.next()), priority, all, wantCode, depth + 1, story, inMatch)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    walkJsonNode(node.opt(i), priority, all, wantCode, depth + 1, story, storyMatch)
                }
            }
        }
    }

    /**
     * FIX v1.1.27: bucket CDN che per le storie NON sono media della storia:
     * t45.* = pubblicita' (la "foto che non c'entra un cazzo" del log),
     * t51.71878 = creativi ads/statici, t39 = risorse statiche dell'app.
     */
    private fun isAdOrStaticUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("t45.") || u.contains("t51.71878") || u.contains("/t39.")
    }

    /**
     * FIX v1.1.27: secondo passaggio per le storie su tutti i testi catturati
     * (risposte API + HTML SSR): riapplica il filtro rigoroso pk/proprietario
     * in due modi: walk JSON filtrato sui testi che sono JSON, e ricerca del
     * needle "pk":"{mediaId}" (con oggetto bilanciato intorno) per l'HTML.
     */
    private fun storyMediaFromTexts(texts: List<String>, username: String?, mediaId: String?): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        for (text in texts) {
            if (text.length < 40) continue
            // 1) walk JSON filtrato (risposte API catturate dall'hook)
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (json != null) {
                walkJsonNode(json, mutableListOf(), out, null, 0, StoryFilter(username, mediaId), false)
            }
            // 2) needle sul pk del media (copre l'HTML, dove il JSON e'
            //    inglobato nella pagina e i pk possono essere senza virgolette)
            if (mediaId != null) {
                for (needle in listOf("\"pk\":\"$mediaId\"", "\"id\":\"$mediaId\"", "\"pk\":$mediaId", "\"id\":$mediaId")) {
                    var idx = text.indexOf(needle)
                    while (idx >= 0) {
                        val obj = enclosingJsonObject(text, idx)
                        if (obj != null) {
                            val parsed = runCatching { JSONObject(obj) }.getOrNull()
                            val found = if (parsed != null && looksLikeMediaNode(parsed)) {
                                collectBestMedia(parsed).map { it.second }
                            } else {
                                extractMediaFromText(obj)
                            }
                            found.forEach { f -> if (!isAdOrStaticUrl(f.url)) out.add(f) }
                        }
                        idx = text.indexOf(needle, idx + needle.length)
                    }
                }
            }
        }
        return out.distinctBy { mediaKey(it.url) }
    }

    /**
     * FIX v1.1.28 (richiesta di Ale): quando si incolla il link di una storia
     * si scarica DA QUELLA IN POI: il pk nell'URL e' l'ANCORA, e si prendono
     * la storia giusta piu' tutte quelle pubblicate DOPO nello stesso reel
     * (link della prima di 15 -> 15 storie). Questo collector tira fuori la
     * lista ORDINATA (pk, media) degli item del reel dell'utente giusto,
     * dedupata per pk tra tutte le risposte catturate.
     */
    private fun storyReelItemsFromTexts(texts: List<String>, username: String?): List<Pair<String, MediaItem>> {
        if (username == null) return emptyList()
        val ordered = mutableListOf<Pair<String, MediaItem>>()
        val seenPk = mutableSetOf<String>()
        for (text in texts) {
            if (text.length < 40) continue
            val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
            collectStoryReelItems(json, username, ordered, seenPk, 0)
        }
        return ordered
    }

    private fun collectStoryReelItems(
        node: Any?,
        username: String,
        out: MutableList<Pair<String, MediaItem>>,
        seenPk: MutableSet<String>,
        depth: Int
    ) {
        if (depth > 24) return
        when (node) {
            is JSONObject -> {
                val items = node.optJSONArray("items")
                if (items != null && reelOwnerUsername(node) == username) {
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        val pk = item.optString("pk").ifBlank { item.optString("id") }
                        if (pk.isBlank() || seenPk.contains(pk)) continue
                        val media = mutableListOf<MediaItem>()
                        addNodeMedia(media, item)
                        val clean = media.filter { !isAdOrStaticUrl(it.url) }
                        if (clean.isNotEmpty()) {
                            seenPk.add(pk)
                            clean.forEach { out.add(pk to it) }
                        }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    collectStoryReelItems(node.opt(keys.next()), username, out, seenPk, depth + 1)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectStoryReelItems(node.opt(i), username, out, seenPk, depth + 1)
                }
            }
        }
    }

    /** Username del proprietario di un oggetto reel (username, user o owner.user). */
    private fun reelOwnerUsername(node: JSONObject): String? =
        node.optString("username").ifBlank { null }
            ?: node.optJSONObject("user")?.optString("username")?.ifBlank { null }
            ?: node.optJSONObject("owner")?.optJSONObject("user")?.optString("username")?.ifBlank { null }

    /**
     * FIX v1.1.31 (evidenze): raccoglie TUTTI gli item del reel evidenza.
     * Il reel evidenza ha id "highlight:<id>" e contiene la cartella
     * intera in "items". wantedId null = accetta qualunque reel
     * "highlight:" (la pagina del link mostra solo la cartella giusta).
     * Cerca sia nelle risposte API pure sia, per l'HTML, negli oggetti
     * bilanciati intorno a ogni chiave "items". L'autore del reel
     * (se presente) finisce in authorOut[0].
     */
    private fun highlightReelItems(
        texts: List<String>,
        wantedId: String?,
        authorOut: Array<String?>
    ): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        val seenPk = mutableSetOf<String>()
        for (text in texts) {
            if (text.length < 40) continue
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (json != null) {
                collectHighlightReel(json, wantedId, out, seenPk, authorOut, 0)
            } else {
                var idx = text.indexOf("\"items\":")
                while (idx >= 0) {
                    val obj = enclosingJsonObject(text, idx)
                    val parsed = obj?.let { o -> runCatching { JSONObject(o) }.getOrNull() }
                    if (parsed != null) collectHighlightReel(parsed, wantedId, out, seenPk, authorOut, 0)
                    idx = text.indexOf("\"items\":", idx + 8)
                }
            }
        }
        return out
    }

    private fun collectHighlightReel(
        node: Any?,
        wantedId: String?,
        out: MutableList<MediaItem>,
        seenPk: MutableSet<String>,
        authorOut: Array<String?>,
        depth: Int
    ) {
        if (depth > 24) return
        when (node) {
            is JSONObject -> {
                val id = node.optString("id")
                val items = node.optJSONArray("items")
                if (items != null && id.startsWith("highlight:") &&
                    (wantedId == null || id == "highlight:$wantedId")
                ) {
                    if (authorOut[0] == null) authorOut[0] = reelOwnerUsername(node)
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        val pk = item.optString("pk").ifBlank { item.optString("id") }
                        if (pk.isBlank() || seenPk.contains(pk)) continue
                        val media = mutableListOf<MediaItem>()
                        addNodeMedia(media, item)
                        val clean = media.filter { !isAdOrStaticUrl(it.url) }
                        if (clean.isNotEmpty()) {
                            seenPk.add(pk)
                            clean.forEach { out.add(it) }
                        }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    collectHighlightReel(node.opt(keys.next()), wantedId, out, seenPk, authorOut, depth + 1)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectHighlightReel(node.opt(i), wantedId, out, seenPk, authorOut, depth + 1)
                }
            }
        }
    }

    /**
     * FIX v1.1.30 (richiesta di Ale: le storie scaricavano SOLO quella del
     * link): il reel ordinato dell'utente spesso non arriva come risposta
     * API pura catturata dall'hook, ma sta DENTRO l'HTML di hydratazione
     * della pagina come JSON inglobato. Si cerca ogni chiave "items" nel
     * testo, si prende l'oggetto bilanciato che la contiene e si applica
     * lo stesso collector ordinato (con filtro proprietario e dedupe pk).
     */
    private fun reelItemsFromHtml(html: String, username: String?): List<Pair<String, MediaItem>> {
        if (username == null || html.length < 40) return emptyList()
        val ordered = mutableListOf<Pair<String, MediaItem>>()
        val seenPk = mutableSetOf<String>()
        var idx = html.indexOf("\"items\":")
        while (idx >= 0) {
            val obj = enclosingJsonObject(html, idx)
            if (obj != null) {
                val parsed = runCatching { JSONObject(obj) }.getOrNull()
                if (parsed != null) {
                    collectStoryReelItems(parsed, username, ordered, seenPk, 0)
                }
            }
            idx = html.indexOf("\"items\":", idx + 8)
        }
        return ordered
    }

    /**
     * FIX v1.1.28: taglia la lista ordinata del reel DALL'ANCORA in poi.
     * Se l'ancora (il pk del link) non si trova nel reel, prende tutto il
     * reel dell'utente (meglio tutte le sue storie che niente).
     */
    private fun sliceStoryFromAnchor(items: List<Pair<String, MediaItem>>, mediaId: String?): List<MediaItem> {
        if (items.isEmpty()) return emptyList()
        if (mediaId == null) return items.map { it.second }
        val idx = items.indexOfFirst { it.first == mediaId }
        return if (idx >= 0) items.subList(idx, items.size).map { it.second }
        else items.map { it.second }
    }

    /** Dal nodo media: il video a larghezza massima, altrimenti la foto migliore (>=200px). */
    private fun addNodeMedia(out: MutableList<MediaItem>, node: JSONObject) {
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
            if (u.startsWith("http") && w > bestImgWidth) {
                bestImgWidth = w
                bestImgUrl = u
            }
        }
        if (bestImgUrl != null && bestImgWidth >= 200) {
            out.add(MediaItem(bestImgUrl, MediaKind.PHOTO))
        }
    }

    /**
     * FIX v1.1.13: il JSON SSR di Threads (e Instagram) vive nei blob
     * data-sjs con le virgolette HTML-escaped (&quot;video_versions&quot;):
     * le regex con virgolette nude non matchavano NIENTE anche con la pagina
     * caricata tutta (1.2MB). Questo riporta il testo a JSON scansionabile.
     * NB: &amp; va sostituito per ULTIMO, come da regola HTML.
     */
    private fun htmlUnescaped(html: String): String {
        if (!html.contains("&")) return html
        return html
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    /**
     * Media del post GIUSTO: nel JSON SSR della pagina ci sono anche i media
     * dei post in risposta/di quote. FIX v1.1.15 (carousel monchi): prima si
     * prende l'oggetto JSON che contiene "code":"<codice>" (match delle
     * grafe): dentro c'e' TUTTO il post, carousel_media compreso. Se non
     * funziona, finestra ampia di 20000 caratteri attorno al code. Se non
     * basta, tutti i media trovati (comportamento di prima).
     */
    private fun mediaNearCode(text: String, code: String?): List<MediaItem> {
        val all = extractMediaFromText(text)
        if (code == null || all.isEmpty()) return all
        val codeIdx = text.indexOf("\"code\":\"$code\"")
        if (codeIdx < 0) return all
        val obj = enclosingJsonObject(text, codeIdx)
        if (obj != null) {
            val inObj = extractMediaFromText(obj)
            if (inObj.isNotEmpty()) return inObj
        }
        val from = maxOf(0, codeIdx - 20000)
        val to = minOf(text.length, codeIdx + 20000)
        val near = extractMediaFromText(text.substring(from, to))
        return if (near.isNotEmpty()) near else all
    }

    /**
     * L'oggetto JSON che contiene l'indice [idx]: cammina all'indietro fino
     * alla '{' che apre l'oggetto (grafe bilanciate) e avanti fino alla '}'
     * che lo chiude. Null se non si trova o se l'oggetto e' gigantesco
     * (probabilmente le grafe dentro le stringhe hanno rotto il bilanciamento).
     */
    private fun enclosingJsonObject(text: String, idx: Int): String? {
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

    /** Estrae URL media (video e foto) da un testo JSON/HTML qualsiasi (regex, ultima spiaggia). */
    private fun extractMediaFromText(text: String): List<MediaItem> {
        val media = mutableListOf<MediaItem>()
        Regex(""""video_versions":\[\{[^}]*?"url":"([^"]+)"""").findAll(text).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        // FIX v1.1.23 (caroselli monchi): le risposte catturate dalla WebView
        // quando si e' loggati sono spesso in FORMATO WEB (Polaris/GraphQL):
        // li' i media sono "video_url" e "display_url", non video_versions /
        // image_versions2. Senza queste regex il match rigoroso non trovava
        // niente e si finiva sulla pagina embed, che di un carosello mostra
        // SOLO la prima foto (il bug di Ale: "prima foto e poi 1 a caso").
        Regex(""""video_url":"([^"]+)"""").findAll(text).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.VIDEO))
        }
        Regex(""""display_url":"([^"]+)"""").findAll(text).forEach {
            media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.PHOTO))
        }
        // FIX v1.1.15 (carousel monchi): la regex vecchia esigeva l'ordine
        // esatto width,height,url nella prima candidate. Nel JSON SSR
        // l'ordine CAMBIA (height prima di width ecc.) e cosi' i carousel
        // da 3 o 10 foto ne restituivano solo 1. Ora si cattura l'oggetto
        // della prima candidate cosi' com'e' e se ne leggono width e url
        // in qualunque posizione si trovino.
        Regex(""""image_versions2":\{"candidates":\[\{([^}]*?)\}""").findAll(text).forEach { m ->
            val candidate = m.groupValues[1]
            val url = Regex(""""url":"([^"]+)"""").find(candidate)?.groupValues?.get(1)
                ?: return@forEach
            val width = Regex(""""width":(\d+)"""").find(candidate)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (width >= 200) {
                media.add(MediaItem(JsonUtil.unescape(url), MediaKind.PHOTO))
            }
        }
        // Fallback: candidate senza width dichiarata (raro): prendile tutte
        if (media.none { it.kind == MediaKind.PHOTO }) {
            Regex(""""image_versions2":\{"candidates":\[\{[^}]*?"url":"([^"]+)"""").findAll(text).forEach {
                media.add(MediaItem(JsonUtil.unescape(it.groupValues[1]), MediaKind.PHOTO))
            }
        }
        return media.distinctBy { it.url }
    }

    /** Descrizione diagnostica del risultato WebView, inclusa negli errori. */
    private fun diag(result: CaptureResult?): String {
        if (result == null) return "WebView: pagina non caricata (timeout o errore)"
        return "WebView: urlFinale=${result.finalUrl.ifBlank { "-" }}, titolo=${result.title ?: "-"}, " +
            "html=${result.html.length} caratteri, richiesteMedia=${result.mediaUrls.size}, " +
            "mediaAPI=${result.apiMedia.size}"
    }

    /**
     * FIX v1.1.41 (post Threads che non scaricavano, log delle 21:28): il
     * player dei video Threads chiede il file a PEZZETTI (streaming DASH)
     * con i parametri bytestart/byteend negli URL: senza questo strip il
     * download prendeva un frammento da ~1200 byte e moriva con "200 ma
     * non ha mandato un video". Senza i parametri di range il CDN serve
     * il file INTERO.
     */
    private fun stripByteRange(url: String): String {
        if (!url.contains("bytestart=")) return url
        var r = Regex("[?&]bytestart=[0-9]+").replace(url, "")
        r = Regex("[?&]byteend=[0-9]+").replace(r, "")
        return r.replace("?&", "?")
    }

    /**
     * FIX v1.1.41: nei video Threads il parametro efg (base64) dice CHE
     * traccia e' quell'URL: "dash_aacp_48_frag_2_audio" = SOLO AUDIO. Se
     * tra gli mp4 catturati ci sono solo tracce audio, non va spacciato
     * l'audio per il video del post.
     */
    private fun efgSaysAudio(url: String): Boolean {
        return try {
            val efg = Regex("[?&]efg=([^&]+)").find(url)?.groupValues?.get(1) ?: return false
            var b64 = java.net.URLDecoder.decode(efg, "UTF-8").replace('-', '+').replace('_', '/')
            while (b64.length % 4 != 0) b64 += "="
            val json = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
            json.contains("audio")
        } catch (e: Exception) {
            false
        }
    }

    private fun isMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        // Escludi risorse statiche dell'app (favicon, icone, sprite) e avatar
        if (lower.contains("/rsrc.php") || lower.contains("static.cdninstagram.com") ||
            lower.contains("static.xx") || lower.contains("s150x150") || lower.contains("s320x320")
        ) return false
        // FIX v1.1.15: il bucket t39.* del CDN e' tutto materiale STATICO
        // (loghi, sticker, sprite dell'app): il "logo di non so cosa"
        // scaricato da un post Threads veniva da qui. I media veri vivono
        // nei bucket t51.*-15/-19.
        if (lower.contains("/t39.")) return false
        val goodHost = lower.contains("scontent") || lower.contains("cdninstagr.am") ||
            lower.contains("cdninstagram") || lower.contains("fna.fbcdn.net") ||
            lower.contains("tiktokcdn") || lower.contains("tiktok.com") ||
            lower.contains("tiktokv") || lower.contains("byteoversea") || lower.contains("muscdn")
        if (!goodHost) return false
        // I media Instagram a volte non hanno estensione: i media veri vivono
        // sotto /v/t..., quindi accettali anche senza estensione
        if (lower.contains("/v/t")) return true
        return lower.contains(".mp4") || lower.contains(".jpg") || lower.contains(".webp")
    }

    /** Foto plausibili dall'HTML: solo candidate con larghezza >= 200 (no icone/loghi). */
    private fun htmlPhotoUrls(html: String): List<String> {
        val urls = mutableListOf<Pair<Int, String>>()
        Regex(""""display_url":"([^"]+)"""").findAll(html).forEach {
            urls.add(2000 to JsonUtil.unescape(it.groupValues[1]))
        }
        // FIX v1.1.15: ordine width/url libero nella prima candidate
        Regex(""""image_versions2":\{"candidates":\[\{([^}]*?)\}""").findAll(html).forEach { m ->
            val candidate = m.groupValues[1]
            val url = Regex(""""url":"([^"]+)"""").find(candidate)?.groupValues?.get(1)
                ?: return@forEach
            val width = Regex(""""width":(\d+)"""").find(candidate)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            urls.add(width to JsonUtil.unescape(url))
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

    /**
     * Estrae un contenuto Instagram (post, reel, carosello, storia) dalla pagina reale.
     * FIX v1.1.19 (lampo di Ale): quando si e' loggati, la pagina del post
     * carica ANCHE feed, suggerimenti e pubblicita', e l'hook cattura TUTTE
     * le risposte API. Restituire l'unione scaricava foto di ALTRI post,
     * notizie e reklamo. Ora, per i post con codice nell'URL, si accettano
     * SOLO i media dell'oggetto JSON che contiene il codice (o il pk) del
     * post giusto: strictPostFromTexts. Se non matcha niente, si prova la
     * pagina embed (anonima, contiene solo il post) PRIMA di arrendersi.
     */
    suspend fun extractInstagram(url: String): ExtractedContent = withContext(Dispatchers.IO) {
        AppLogger.log("IG", "WebView: tentativo estrazione da $url")
        val shortcode = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
        val mediaId = shortcode?.let { shortcodeToMediaId(it) }

        // FIX v1.1.27 (storie): si legge dall'URL il proprietario e il pk del
        // media della storia. Con questo filtro la cattura accetta SOLO i
        // media della storia giusta e aspetta la SUA risposta API invece di
        // chiudersi al primo vassoio che arriva.
        val storyMatch = Regex("""/stories/([A-Za-z0-9._]+)(?:/(\d+))?""").find(url)
