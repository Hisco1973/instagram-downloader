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
    /**
     * v1.1.55 (log di Ale del 24/12 ore 10:26: il form veniva SUBMITTATO su
     * tutti i siti ma i media non arrivavano): i siti di download prendono
     * il link, chiamano la LORO API via fetch/XHR e la risposta JSON contiene
     * i link dei media. Quel JSON nessuno lo leggeva: certi siti non li
     * disegnano nemmeno nel DOM. Questo hook wrappa fetch/XHR dei siti,
     * scandisce OGNI risposta e accumula gli URL trovati (assoluti e
     * relativi risolti) in window.__sgSiteMedia: il poll li raccoglie e il
     * filtro Kotlin decide chi e' un media vero.
     */
    private val SITE_HOOK_JS =
        "if(!window.__sgSiteHook){window.__sgSiteHook=1;window.__sgSiteMedia=window.__sgSiteMedia||[];" +
            "function __sgAbs(u){try{return new URL(u,location.href).href}catch(e){return ''}}" +
            "function __sgScan(t){" +
            "if(!t||typeof t!=='string'||t.length>2100000)return;" +
            "try{var re=/https?:\\/\\/[a-zA-Z0-9._~:\\/?#@!$&'()*+,;=%-]+/g;var m;var n=0;" +
            "while((m=re.exec(t))!==null&&n<80){var u=__sgAbs(m[0].replace(/[),.;\\]]+$/,''));" +
            "if(u&&window.__sgSiteMedia.indexOf(u)<0){window.__sgSiteMedia.push(u);n++;}}}catch(e){}" +
            "try{var re2=/(?:^|[\"'(=:\\s])\\/(?:download|dl|media|file|proxy|get|api|result)[a-zA-Z0-9._~:\\/?#@!$&'()*+,;=%-]*/g;var m2;var n2=0;" +
            "while((m2=re2.exec(t))!==null&&n2<40){var u2=__sgAbs(m2[0].replace(/^[^a-zA-Z0-9\\/]+/,'').replace(/[),.;\\]]+$/,''));" +
            "if(u2&&window.__sgSiteMedia.indexOf(u2)<0){window.__sgSiteMedia.push(u2);n2++;}}}catch(e){}}" +
            "}" +
            "try{var of=window.fetch;if(of){window.fetch=new Proxy(of,{apply:function(t,th,a){var p=Reflect.apply(t,th,a);" +
            "try{p.then(function(r){try{var c=r.clone();c.text().then(function(t){__sgScan(t)}).catch(function(e){})}catch(e){}}).catch(function(e){})}catch(e){}" +
            "return p}});}}catch(e){}" +
            "try{var oo=XMLHttpRequest.prototype.open,os=XMLHttpRequest.prototype.send;" +
            "XMLHttpRequest.prototype.open=new Proxy(oo,{apply:function(t,th,a){try{th.__sgUrl=a&&a[1]}catch(e){}return Reflect.apply(t,th,a)}});" +
            "XMLHttpRequest.prototype.send=new Proxy(os,{apply:function(t,th,a){var x=th;" +
            "try{x.addEventListener('load',function(){try{__sgScan(x.responseText)}catch(e){}})}catch(e){}" +
            "return Reflect.apply(t,th,a)}});}catch(e){}}"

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
            "if(of){window.fetch=new Proxy(of,{apply:function(t,th,a){" +
            "try{var au=(typeof a[0]==='string')?a[0]:((a[0]&&a[0].url)||'');" +
            "var ab=(a[1]&&a[1].body)||'';" +
            "if(__sgIsViewCall(au,ab)){window.__sgBlockedViews++;return Promise.resolve(new Response('{}',{status:200}))}}catch(e){}" +
            "var p=Reflect.apply(t,th,a);" +
            "try{p.then(function(r){try{var c=r.clone();c.text().then(function(t){" +
            "if(t&&t.length<2100000&&(t.indexOf('video_versions')>-1||t.indexOf('image_versions2')>-1))" +
            "{window.__sgMedia.push(t)}}).catch(function(e){})}catch(e){}}).catch(function(e){})}catch(e){}" +
            "return p}});}}catch(e){}" +
            "try{var oo=XMLHttpRequest.prototype.open,os=XMLHttpRequest.prototype.send;" +
            "XMLHttpRequest.prototype.open=new Proxy(oo,{apply:function(t,th,a){try{th.__sgUrl=a&&a[1]}catch(e){}return Reflect.apply(t,th,a)}});" +
            "XMLHttpRequest.prototype.send=new Proxy(os,{apply:function(t,th,a){var x=th;" +
            "try{if(__sgIsViewCall(x.__sgUrl,(a&&a[0])||'')){window.__sgBlockedViews++;return}}catch(e){}" +
            "try{x.addEventListener('load',function(){try{var t=x.responseText;" +
            "if(t&&t.length<2100000&&(t.indexOf('video_versions')>-1||t.indexOf('image_versions2')>-1))" +
            "{window.__sgMedia.push(t)}}catch(e){}})}catch(e){}" +
            "return Reflect.apply(t,th,a)}});}catch(e){}}"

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
                    userAgentString = StealthHttpClient.ua()
                    // v1.1.67 (audit): la WebView attacca l'header X-Requested-With:
                    // <package> a OGNI richiesta: per Instagram e' la firma che il
                    // "browser" e' un'app. Se il WebView di sistema lo supporta lo si spegne.
                    runCatching {
                        if (androidx.webkit.WebViewFeature.isFeatureSupported(
                                androidx.webkit.WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST
                            )
                        ) {
                            androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet<String>())
                        }
                    }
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
                        // v1.1.67 (audit anti-rilevamento, voluto da Ale):
                        // il Piano B e' STATO ELIMINATO: lo scroll sintetico
                        // e i play() forzati generano eventi non-trusted che
                        // Instagram puo' riconoscere come automazione. I media
                        // arrivano dagli hook sulle API; le letture ritardate
                        // (1.5/3/4.5s) restano.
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
                    .header("User-Agent", StealthHttpClient.ua())
                    .header("Accept", "*/*")
                    .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                    .header("Referer", "https://www.instagram.com/")
                    .header("Sec-Fetch-Site", "same-origin")
                    .header("Sec-Fetch-Mode", "cors")
                    .header("Sec-Fetch-Dest", "empty")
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
     * v1.1.72 (log di Ale del 27/12: i 2 post Threads pubblici che finiscono a
     * 0 media): quando un post si arrende si svuota nel log TUTTO quello che
     * la pagina ha (o non ha) servito: marker nell'HTML, risposte API
     * catturate coi loro flag, URL di rete visti. Il log successivo dice in
     * che formato Threads serve quei media e l'estrazione si aggiusta.
     */
    private fun logZeroMediaDeepDive(result: CaptureResult?) {
        if (result == null) return
        try {
            val html = result.html
            AppLogger.log(
                "THREADS",
                "ZERO-MEDIA html: " + html.length + " caratteri, video_versions=" + html.contains("video_versions") +
                    ", image_versions2=" + html.contains("image_versions2") +
                    ", scontent=" + html.contains("scontent") +
                    ", fbcdn=" + html.contains("fbcdn") +
                    ", tagImg=" + (html.split("<img").size - 1) +
                    ", tagVideo=" + (html.split("<video").size - 1) +
                    ", viewer=" + html.contains("viewer") +
                    ", og:image=" + html.contains("og:image")
            )
            AppLogger.log(
                "THREADS",
                "ZERO-MEDIA rete: richiesteMedia=" + result.mediaUrls.size +
                    ", pageUrls=" + result.pageUrls.size + ", apiRaw=" + result.apiRaw.size
            )
            result.apiRaw.take(10).forEachIndexed { i, body ->
                AppLogger.log(
                    "THREADS",
                    "ZERO-MEDIA apiRaw[" + i + "]: " + body.length + " byte, video_versions=" + body.contains("video_versions") +
                        ", image_versions2=" + body.contains("image_versions2") +
                        ", scontent=" + body.contains("scontent") +
                        ", code=" + body.contains("code")
                )
            }
            result.mediaUrls.take(10).forEach { u ->
                AppLogger.log("THREADS", "ZERO-MEDIA mediaUrl: " + u.take(150))
            }
            result.pageUrls.take(10).forEach { u ->
                AppLogger.log("THREADS", "ZERO-MEDIA pageUrl: " + u.take(150))
            }
        } catch (e: Exception) {
            AppLogger.log("THREADS", "ZERO-MEDIA diagnostica in errore: " + (e.message ?: e.javaClass.simpleName))
        }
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
        val storyUser = storyMatch?.groupValues?.get(1)
        val storyMediaId = storyMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() }

        // FIX v1.1.31 (evidenze): link /s/<base64 "highlight:..."> oppure
        // /stories/highlights/<id>/: l'id della cartella evidenza
        val highlightId = LinkParser.highlightIdFrom(url)

        val mainResult = if (storyMatch != null) {
            loadAndCapture(
                url, 26, requireMedia = true, wantCode = null,
                storyFilter = StoryFilter(storyUser, storyMediaId)
            )
        } else if (highlightId != null) {
            loadAndCapture(url, 26, requireMedia = true, wantCode = null)
        } else {
            loadAndCapture(url, 22, requireMedia = true, wantCode = shortcode)
        }

        // FIX v1.1.31 (evidenze): TUTTA la cartella. Il reel evidenza ha
        // id "highlight:<id>" e in "items" tutti i media della cartella:
        // niente taglio dall'ancora, si scarica dal primo all'ultimo.
        if (highlightId != null) {
            val authorOut = arrayOfNulls<String>(1)
            var reelItems = highlightReelItems(mainResult.apiRaw, highlightId, authorOut)
            if (reelItems.isEmpty()) reelItems = highlightReelItems(mainResult.apiRaw, null, authorOut)
            if (reelItems.isEmpty()) {
                val htmlTexts = listOf(htmlUnescaped(mainResult.html))
                reelItems = highlightReelItems(htmlTexts, highlightId, authorOut)
                if (reelItems.isEmpty()) reelItems = highlightReelItems(htmlTexts, null, authorOut)
            }
            if (reelItems.isNotEmpty()) {
                val author = authorOut[0].orEmpty()
                AppLogger.log(
                    "IG",
                    "Evidenza $highlightId: ${reelItems.size} media di TUTTA la cartella" +
                        (if (author.isNotBlank()) " di @$author" else "")
                )
                return@withContext ExtractedContent(
                    reelItems, "", author, "", 0, ContentType.HIGHLIGHT
                )
            }
            // Fallback morbido: la cartella non e' arrivata nei dati
            // catturati, si salva almeno l'item del link (story_media_id)
            val anchor = Regex("""story_media_id=(\d+)""").find(url)?.groupValues?.get(1)
            if (anchor != null) {
                val single = storyMediaFromTexts(
                    mainResult.apiRaw + listOf(htmlUnescaped(mainResult.html)), null, anchor
                )
                if (single.isNotEmpty()) {
                    AppLogger.log("IG", "Evidenza $highlightId: cartella non catturata, salvo solo l'item del link (${single.size} media)")
                    return@withContext ExtractedContent(
                        single, "", "", "", 0, ContentType.HIGHLIGHT
                    )
                }
            }
            AppLogger.log("IG", "Evidenza $highlightId: reel non trovato, provo i fallback generici")
        }

        if (shortcode != null) {
            // 1. SOLO i media del post giusto: match rigoroso su code/pk
            val texts = mainResult.apiRaw + listOf(htmlUnescaped(mainResult.html))
            val strict = strictPostFromTexts(texts, shortcode, mediaId)
            if (strict != null) {
                AppLogger.log("IG", "WebView: ${strict.media.size} media del post $shortcode (match rigoroso code/pk)")
                return@withContext strict
            }
            AppLogger.log(
                "IG",
                "WebView: nessun match rigoroso per $shortcode (apiRaw=${mainResult.apiRaw.size}, " +
                    "apiMedia=${mainResult.apiMedia.size}): provo la pagina embed"
            )
            // 2. Pagina embed: FIX v1.1.33 (dal log di Ale delle 12:28: il
            // post DgvZJM1Fv7M scaricava 3 foto di ALTRI post col nome del
            // SUO account, perche' l'embed "largo" accettava qualsiasi
            // immagine della pagina, pure le miniature s240x240, e come
            // autore prendeva il primo username nell'HTML, che con il login
            // attivo e' quello di Ale). Ora dall'embed si accetta SOLO il
            // JSON rigoroso del post (match code/pk): carosello INTERO,
            // autore e didascalia GIUSTI. Se il JSON non c'e', errore onesto
            // e subentrano i siti di download.
            val embedResult = loadAndCapture("https://www.instagram.com/p/$shortcode/embed/captioned/", 20)
            val embedStrict = strictPostFromTexts(
                embedResult.apiRaw + listOf(htmlUnescaped(embedResult.html)),
                shortcode, mediaId
            )
            if (embedStrict != null) {
                AppLogger.log(
                    "IG",
                    "WebView embed: JSON rigoroso del post, ${embedStrict.media.size} media (autore='${embedStrict.author}')"
                )
                return@withContext embedStrict
            }
            AppLogger.log("IG", "WebView embed: nessun JSON verificabile del post, niente foto a caso")
            // Niente media VERIFICABILI del post: meglio un errore chiaro che
            // scaricare le foto a caso del feed (era il bug di v1.1.18)
            throw ExtractionException(
                "Il post non ha mostrato i suoi media nella pagina (trovati solo contenuti di altri post, scartati). " +
                    "Riprova tra poco. [${diag(mainResult)}]"
            )
        }

        // Storie (FIX v1.1.27): SOLO i media della storia GIUSTA. Prima si
        // prendeva l'unione di tutto quello che l'hook catturava e, con il
        // login attivo, Instagram carica anche il vassoio delle storie del
        // feed (altri account) e le pubblicita': finivano in archivio i file
        // di serenarossiofficial/gothcons al posto di quelli richiesti.
        if (storyMatch != null) {
            val user = storyUser.orEmpty()
            // FIX v1.1.28 (richiesta di Ale): DA QUELLA STORIA IN POI. Si
            // ricostruisce il reel ORDINATO dell'utente giusto dalle risposte
            // catturate e si taglia dal pk del link in poi (link della prima
            // di 15 -> tutte e 15). Se la struttura del reel non si trova,
            // si va sui fallback qui sotto (media filtrati del walk).
            // FIX v1.1.30: prima di arrendersi si cerca il reel anche
            // nell'HTML di hydratazione (vedi reelItemsFromHtml)
            val reelItems = storyReelItemsFromTexts(mainResult.apiRaw, storyUser)
                .ifEmpty { reelItemsFromHtml(htmlUnescaped(mainResult.html), storyUser) }
            if (reelItems.isNotEmpty()) {
                val sliced = sliceStoryFromAnchor(reelItems, storyMediaId).distinctBy { mediaKey(it.url) }
                if (sliced.isNotEmpty()) {
                    AppLogger.log(
                        "IG",
                        "Storia di @$user: ${sliced.size} media DA QUELLA IN POI (reel ordinato di ${reelItems.size} item)"
                    )
                    return@withContext ExtractedContent(
                        sliced, "", user, "", 0, ContentType.STORY
                    )
                }
            }
            val apiMedia = mainResult.apiMedia.distinctBy { mediaKey(it.url) }
            if (apiMedia.isNotEmpty()) {
                AppLogger.log("IG", "Storia di @$user: ${apiMedia.size} media della storia GIUSTA (filtro pk/proprietario)")
                return@withContext ExtractedContent(
                    apiMedia, "", user, "", 0, ContentType.STORY
                )
            }
            // Secondo passaggio sui testi grezzi (risposte API + HTML SSR):
            // il filtro e' lo stesso del walk, qui incluso l'HTML della pagina
            val texts = mainResult.apiRaw + listOf(htmlUnescaped(mainResult.html))
            val strict = storyMediaFromTexts(texts, storyUser, storyMediaId)
            if (strict.isNotEmpty()) {
                AppLogger.log("IG", "Storia di @$user: ${strict.size} media dal secondo passaggio sui testi")
                return@withContext ExtractedContent(
                    strict, "", user, "", 0, ContentType.STORY
                )
            }
            AppLogger.log(
                "IG",
                "Storia di @$user: NESSUN media della storia giusta catturato (solo vassoio di altri account, scartato)"
            )
            throw ExtractionException(
                "La storia di @$user non e' stata trovata: Instagram ha caricato solo le storie di altri account " +
                    "del feed (scartate) oppure la storia e' scaduta. Riprova tra poco. [${diag(mainResult)}]"
            )
        }
        parseInstagramCapture(url, mainResult, isEmbed = false)?.let {
            AppLogger.log("IG", "WebView: estratti ${it.media.size} media (tipo ${it.contentType})")
            return@withContext it
        }
        // Ultima spiaggia: nel DOM renderizzato i media sono <img>/<video>
        val dom = parseDomMedia(mainResult.html)
        if (dom.isNotEmpty()) {
            return@withContext domContent(dom, mainResult.html, url)
        }
        throw ExtractionException("Nessun media trovato nella pagina di Instagram [${diag(mainResult)}]")
    }

    /** Contenuto dai media del DOM, con caption/autore letti dall'HTML. */
    private fun domContent(dom: List<MediaItem>, html: String, url: String): ExtractedContent {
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
        val htmlx = htmlUnescaped(html)
        val domCaption = Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
            .find(htmlx)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }.orEmpty()
        val domAuthor = Regex(""""username":"([^"]+)"""")
            .find(htmlx)?.groupValues?.get(1).orEmpty()
        return ExtractedContent(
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

    /**
     * Lo shortcode di Instagram e' il media id codificato in base64
     * (alfabeto URL-safe): serve per il match rigoroso sul pk.
     */
    private fun shortcodeToMediaId(shortcode: String): String? {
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

    /**
     * FIX v1.1.19: cerca in tutti i testi catturati (risposte API + HTML) gli
     * oggetti JSON che contengono il CODICE del post ("code"/"shortcode") o
     * il suo pk ("pk"/"media_id"/"id") e restituisce SOLO i media di quegli
     * oggetti, con caption/autore presi dallo stesso oggetto. I media del
     * feed, delle pubblicita' e dei suggerimenti (caricati dalla pagina
     * quando si e' loggati) vengono scartati.
     *
     * FIX v1.1.20 (doppioni): lo stesso post compare in PIU' risposte
     * catturate e nel JSON SSR della pagina, e le URL dei media sono FIRMATE
     * (la firma cambia a ogni risposta): il dedupe sull'URL intero non le
     * riconosceva come doppioni e i file uscivano due volte. Ora la chiave di
     * dedupe e' il PERCORSO dell'URL (senza parametri query), che identifica
     * il file sul CDN; a parita' di percorso vince il candidato piu' largo.
     * Inoltre il media di un nodo video e' SOLO il video (niente immagine
     * poster scaricata insieme).
     */
    private fun strictPostFromTexts(
        texts: List<String>,
        shortcode: String,
        mediaId: String?
    ): ExtractedContent? {
        val needles = mutableListOf(
            "\"code\":\"$shortcode\"",
            "\"shortcode\":\"$shortcode\""
        )
        if (mediaId != null) {
            needles.add("\"pk\":\"$mediaId\"")
            needles.add("\"media_id\":\"$mediaId\"")
            needles.add("\"id\":\"$mediaId\"")
        }
        val best = LinkedHashMap<String, MediaItem>()
        val bestWidth = HashMap<String, Int>()
        var bestObj = ""
        for (text in texts) {
            if (text.length < 40) continue
            for (needle in needles) {
                var idx = text.indexOf(needle)
                while (idx >= 0) {
                    val obj = enclosingJsonObject(text, idx)
                    if (obj != null) {
                        val parsed = runCatching { JSONObject(obj) }.getOrNull()
                        // FIX v1.1.23 (la "foto a caso" di Ale): un match su
                        // pk/id puo' cadere in oggetti che NON sono nodi media
                        // (utenti, commenti, pubblicita'): se l'oggetto non ha
                        // i marcatori di un media, i suoi contenuti si scartano
                        val found = if (parsed != null) {
                            if (!looksLikeMediaNode(parsed)) emptyList()
                            else collectBestMedia(parsed).ifEmpty {
                                extractMediaFromText(obj).map { Triple(mediaKey(it.url), it, 0) }
                            }
                        } else {
                            extractMediaFromText(obj).map { Triple(mediaKey(it.url), it, 0) }
                        }
                        if (found.isNotEmpty()) {
                            for ((key, item, width) in found) {
                                val prevW = bestWidth[key]
                                if (prevW == null || width > prevW) {
                                    best[key] = item
                                    bestWidth[key] = width
                                }
                            }
                            if (obj.length > bestObj.length) bestObj = obj
                        }
                    }
                    idx = text.indexOf(needle, idx + needle.length)
                }
            }
        }
        val distinct = best.values.toList()
        if (distinct.isEmpty()) return null
        AppLogger.log("IG", "Match rigoroso: ${distinct.size} media del post $shortcode (doppioni fusi per percorso URL)")
        val caption = Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
            .find(bestObj)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: Regex(""""edge_media_to_caption":\{"edges":\[\{"node":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(bestObj)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: ""
        val author = Regex(""""username":"([^"]+)"""")
            .find(bestObj)?.groupValues?.get(1).orEmpty()
        val likes = Regex(""""like_count":(\d+)"""")
            .find(bestObj)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val takenAt = Regex(""""taken_at":(\d+)"""")
            .find(bestObj)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val postedAt = if (takenAt > 0) java.text.SimpleDateFormat(
            "dd/MM/yyyy HH:mm", java.util.Locale.ITALY
        ).format(java.util.Date(takenAt * 1000)) else ""
        val hasVideo = distinct.any { it.kind == MediaKind.VIDEO }
        return ExtractedContent(
            distinct,
            caption,
            author,
            postedAt,
            likes,
            when {
                hasVideo && distinct.size > 1 -> ContentType.CAROUSEL
                hasVideo -> ContentType.VIDEO
                distinct.size > 1 -> ContentType.CAROUSEL
                else -> ContentType.PHOTO
            }
        )
    }

    /**
     * FIX v1.1.20: chiave di dedupe di un media = URL senza parametri query
     * (la firma sta nei query params e cambia a ogni risposta: lo stesso file
     * ha percorsi uguali e firme diverse).
     */
    private fun mediaKey(url: String): String =
        url.substringBefore('?').lowercase()

    /**
     * FIX v1.1.23: vero se il nodo JSON ha i marcatori di un media (formato
     * mobile OPPURE web). Serve a scartare gli oggetti che contengono il
     * pk/id del post senza essere media (utenti, commenti, ads).
     */
    private fun looksLikeMediaNode(node: JSONObject): Boolean =
        node.has("image_versions2") || node.has("video_versions") ||
            node.has("carousel_media") || node.has("edge_sidecar_to_children") ||
            node.has("display_url") || node.has("display_resources") ||
            node.has("video_url") || node.has("video_resources")

    /**
     * FIX v1.1.20: percorre l'albero JSON e per ogni nodo media restituisce
     * UN solo media (il video a larghezza massima, OPPURE la foto piu'
     * larga: mai il poster di un video) con la sua chiave di dedupe.
     */
    private fun collectBestMedia(root: Any?): List<Triple<String, MediaItem, Int>> {
        val out = mutableListOf<Triple<String, MediaItem, Int>>()
        fun walk(node: Any?, depth: Int) {
            if (depth > 24) return
            when (node) {
                is JSONObject -> {
                    // FIX v1.1.23: un nodo media puo' essere in formato MOBILE
                    // (image_versions2/video_versions) oppure WEB
                    // (display_url/display_resources, video_url/video_resources):
                    // entrambi vanno raccolti, altrimenti i caroselli in
                    // formato web escono con la sola prima foto.
                    if (node.has("image_versions2") || node.has("video_versions") ||
                        node.has("display_url") || node.has("display_resources") ||
                        node.has("video_url") || node.has("video_resources")
                    ) {
                        bestNodeMedia(node)?.let { out.add(it) }
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        walk(node.opt(keys.next()), depth + 1)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        walk(node.opt(i), depth + 1)
                    }
                }
            }
        }
        walk(root, 0)
        return out
    }

    /** Il migliore media del nodo: il video piu' largo, o la foto piu' larga (>=200px). */
    private fun bestNodeMedia(node: JSONObject): Triple<String, MediaItem, Int>? {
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
            return Triple(mediaKey(bestUrl), MediaItem(bestUrl, MediaKind.VIDEO), bestWidth)
        }
        // FIX v1.1.23: formato WEB (Polaris/GraphQL): video_url / video_resources
        val webVideos = node.optJSONArray("video_resources")
        for (i in 0 until (webVideos?.length() ?: 0)) {
            val v = webVideos!!.optJSONObject(i) ?: continue
            val u = v.optString("src").ifBlank { v.optString("url") }
            val w = v.optInt("width", 0)
            if (u.startsWith("http") && w > bestWidth) {
                bestWidth = w
                bestUrl = u
            }
        }
        if (bestUrl == null) {
            val vu = node.optString("video_url")
            if (vu.startsWith("http")) {
                bestUrl = vu
                bestWidth = 720
            }
        }
        if (bestUrl != null) {
            return Triple(mediaKey(bestUrl), MediaItem(bestUrl, MediaKind.VIDEO), bestWidth)
        }
        val candidates = node.optJSONObject("image_versions2")?.optJSONArray("candidates")
        var bw = -1
        var bu: String? = null
        if (candidates != null) {
            for (i in 0 until candidates.length()) {
                val c = candidates.optJSONObject(i) ?: continue
                val w = c.optInt("width", 0)
                val u = c.optString("url")
                if (u.startsWith("http") && w > bw) {
                    bw = w
                    bu = u
                }
            }
        } else {
            // FIX v1.1.23: formato WEB: display_resources (src + config_width)
            // oppure display_url secco
            val dr = node.optJSONArray("display_resources")
            for (i in 0 until (dr?.length() ?: 0)) {
                val r = dr!!.optJSONObject(i) ?: continue
                val u = r.optString("src")
                val w = r.optInt("config_width", r.optInt("width", 0))
                if (u.startsWith("http") && w > bw) {
                    bw = w
                    bu = u
                }
            }
            if (bu == null) {
                val du = node.optString("display_url")
                if (du.startsWith("http")) {
                    bw = 720
                    bu = du
                }
            }
        }
        if (bu != null && (bw >= 200 || bw < 0)) {
            return Triple(mediaKey(bu), MediaItem(bu, MediaKind.PHOTO), bw)
        }
        return null
    }

    private fun parseInstagramCapture(url: String, capture: CaptureResult, isEmbed: Boolean): ExtractedContent? {
        val media = mutableListOf<MediaItem>()
        // FIX v1.1.13: anche i post Instagram nascondono il JSON nei blob
        // data-sjs con le virgolette HTML-escaped
        val html = htmlUnescaped(capture.html)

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
        val postCode = Regex("""/post/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
        val result = loadAndCapture(url, 30, requireMedia = true, wantCode = postCode)
        // Per primo: i media catturati dall'hook nelle risposte API della pagina
        if (result.apiMedia.isNotEmpty()) {
            val apiMedia = result.apiMedia.distinctBy { mediaKey(it.url) }
            AppLogger.log("THREADS", "Media catturati dalle API GraphQL: ${apiMedia.size}")
            val raw = result.apiRaw.joinToString("").take(500000) + htmlUnescaped(result.html)
            val caption = Regex(""""text_post_info":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(raw)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                ?: Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                    .find(raw)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                ?: ""
            val author = Regex(""""username":"([^"]+)"""")
                .find(raw)?.groupValues?.get(1).orEmpty()
            val hasVideo = apiMedia.any { it.kind == MediaKind.VIDEO }
            return@withContext ExtractedContent(
                apiMedia,
                caption,
                author,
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
        // FIX v1.1.13: il JSON SSR di Threads e' HTML-escaped nei blob data-sjs
        // (&quot;video_versions&quot;): senza unescape le regex non trovavano
        // nulla anche con la pagina caricata tutta
        val htmlx = htmlUnescaped(html)
        AppLogger.log("THREADS", "Scansione HTML: ${html.length} caratteri (${htmlx.length} dopo unescape)")

        media.addAll(mediaNearCode(htmlx, postCode))
        result.mediaUrls.filter { it.lowercase().contains(".mp4") }.forEach {
            media.add(MediaItem(it, MediaKind.VIDEO))
        }
        htmlPhotoUrls(htmlx).forEach { media.add(MediaItem(it, MediaKind.PHOTO)) }
        result.mediaUrls
            .filter { !it.lowercase().contains(".mp4") }
            .sortedByDescending { urlWidth(it) }
            .forEach { media.add(MediaItem(it, MediaKind.PHOTO)) }

        val distinct = media.distinctBy { it.url }
        if (distinct.isEmpty()) {
            // v1.1.50 (dal log v1.1.49, metodo go-threads): i blocchi SSR
            // "result":{"data": precaricati nell'HTML. La WebView e' un
            // browser VERO con TLS VERO: se Meta li serve a qualcuno senza
            // login, li serve a lei.
            val ssrPost = SsrBlocks.findPost(html, postCode) { AppLogger.log("THREADS", it) }
            if (ssrPost != null) {
                val out = mutableListOf<MediaItem>()
                SsrBlocks.mediaFromPost(ssrPost, out)
                if (out.isNotEmpty()) {
                    val ssrDistinct = out.distinctBy { it.url }
                    AppLogger.log("THREADS", "Blocchi SSR: TROVATI ${ssrDistinct.size} media del post $postCode")
                    val ssrVideo = ssrDistinct.any { it.kind == MediaKind.VIDEO }
                    return@withContext ExtractedContent(
                        ssrDistinct,
                        ssrPost.optJSONObject("caption")?.optString("text").orEmpty(),
                        ssrPost.optJSONObject("user")?.optString("username").orEmpty(),
                        "", ssrPost.optLong("like_count", 0L),
                        if (ssrVideo && ssrDistinct.size > 1) ContentType.CAROUSEL
                        else if (ssrVideo) ContentType.VIDEO
                        else if (ssrDistinct.size > 1) ContentType.ALBUM
                        else ContentType.PHOTO
                    )
                }
            }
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
                    .find(htmlUnescaped(result.html))?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                    ?: Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                        .find(htmlUnescaped(result.html))?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
                    ?: ""
                val domAuthor = Regex(""""username":"([^"]+)"""")
                    .find(htmlUnescaped(result.html))?.groupValues?.get(1).orEmpty()
                return@withContext ExtractedContent(
                    domMedia,
                    domCaption,
                    domAuthor,
                    "",
                    0,
                    if (domMedia.size > 1) ContentType.ALBUM else ContentType.PHOTO
                )
            }
            // FIX v1.1.32: ultima spiaggia prima di arrendersi, i meta og: della
            // pagina (og:image / og:video). Threads li mette nell'HTML anche
            // quando la SPA non idrata il post: meglio un media che niente.
            val ogMedia = mutableListOf<MediaItem>()
            if (result.ogVideo.isNotBlank()) {
                ogMedia.add(MediaItem(JsonUtil.unescape(result.ogVideo), MediaKind.VIDEO))
            }
            if (result.ogImage.isNotBlank()) {
                ogMedia.add(MediaItem(JsonUtil.unescape(result.ogImage), MediaKind.PHOTO))
            }
            if (ogMedia.isNotEmpty()) {
                AppLogger.log("THREADS", "WebView: niente nel JSON/DOM, uso i meta og: (" + ogMedia.size + " media)")
                return@withContext ExtractedContent(
                    ogMedia.distinctBy { it.url },
                    "", "", "", 0,
                    if (ogMedia.first().kind == MediaKind.VIDEO) ContentType.VIDEO else ContentType.PHOTO
                )
            }
            // v1.1.72 (log di Ale del 27/12: post pubblici che finiscono a
            // 0 media): prima di arrenderci si svuota nel log TUTTO quello
            // che la pagina ha (o non ha) servito: il log successivo chiude il caso.
            logZeroMediaDeepDive(result)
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
            .find(htmlx)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: Regex(""""caption":\{"text":"((?:[^"\\]|\\.)*)"""")
                .find(htmlx)?.groupValues?.get(1)?.let { JsonUtil.unescape(it) }
            ?: ""
        val author = Regex(""""username":"([^"]+)"""").find(htmlx)?.groupValues?.get(1).orEmpty()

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
    /**
     * FIX v1.1.32 (richiesta di Ale): fallback sui SITI DI DOWNLOAD. Carica
     * un sito tipo storysaver/snapgram/saveclip nella WebView headless, gli
     * incolla il link (o il nome utente) nel form via JavaScript, preme il
     * bottone e raccoglie i link dei media che il sito produce: sia dalle
     * richieste di rete intercettate sia dal DOM dei risultati. Ritorna la
     * lista dei link media trovati (vuota se il sito non ha prodotto nulla).
     */
    suspend fun extractViaDownloaderSite(
        siteUrl: String,
        value: String,
        sectionHint: String?,
        timeoutSeconds: Long = 40,
        collectAll: Boolean = false
    ): List<String> = withContext(Dispatchers.IO) {
        AppLogger.log("SITI", "Apertura " + siteUrl)
        val captured = Collections.synchronizedSet(LinkedHashSet<String>())
        // v1.1.56: URL visti nel DOM ma scartati dai filtri (diagnostica)
        val rejectedUrls = Collections.synchronizedSet(LinkedHashSet<String>())
        // FIX v1.1.37: media che il sito serve come download vero (listener qui sotto)
        val downloadUrls = Collections.synchronizedSet(LinkedHashSet<String>())
        val latch = CountDownLatch(1)
        val done = AtomicBoolean(false)
        val sectionDone = AtomicBoolean(false)
        val submitted = AtomicBoolean(false)
        val webViewRef = AtomicReference<WebView?>()
        val mainHandler = Handler(Looper.getMainLooper())
        val section = sectionHint?.lowercase()
        // v1.1.40 (richiesta di Ale: "prendile tutte e poi cancello"): in
        // modalita' collectAll non si chiude al primo media: si raccoglie
        // finche' il sito non tace per 8s (stabilita'), cosi' tutte le
        // storie del reel arrivano, non solo la prima che il sito auto-carica
        val lastCaptureAt = AtomicLong(0)

        // FIX v1.1.39 (dal log di Ale, IL BUG RADICE): il poll del DOM non ha
        // MAI catturato niente da v1.1.32. POLL_DOM_JS ritornava una STRINGA
        // (JSON.stringify) e evaluateJavascript consegna il valore gia'
        // JSON-encoded, quindi raw arrivava quotato e JSONArray(raw) falliva
        // sempre, in silenzio. Ora POLL_DOM_JS ritorna l'ARRAY e il parse
        // funziona. Inoltre: se tra i catturati non c'e' un video si aspettano
        // 18s prima di chiudere, cosi' il click dei bottoni (a 15s) fa in
        // tempo a far partire il download del video
        val startedAt = System.currentTimeMillis()
        fun hasVideoUrl(): Boolean = captured.any {
            it.lowercase().contains(".mp4") || it.contains("/video") || it.contains("v2?token")
        } || downloadUrls.isNotEmpty()
        fun pollDom(view: WebView) {
            view.evaluateJavascript(POLL_DOM_JS) { raw ->
                if (done.get()) return@evaluateJavascript
                if (raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return@evaluateJavascript
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i)
                    // v1.1.55: contano anche i media serviti dal DOMINIO del
                    // sito (storysaver metteva i risultati come link suoi e il
                    // filtro CDN-only li scartava TUTTI)
                    if (isDownloaderResultUrl(u) || isSiteMediaUrl(u, siteUrl)) {
                        AppLogger.log("SITI", "Media nel DOM del sito: " + u.take(140))
                        captured.add(u)
                        lastCaptureAt.set(System.currentTimeMillis())
                    } else if (rejectedUrls.add(u) && rejectedUrls.size <= 6) {
                        // v1.1.56: i primi URL visti ma scartati finiscono nel
                        // log: si vede COSA offre il sito, non solo silenzio
                        AppLogger.log("SITI", "URL visto e scartato dal filtro: " + u.take(140))
                    }
                }
                if (!collectAll && captured.isNotEmpty() &&
                    (hasVideoUrl() || System.currentTimeMillis() - lastCaptureAt.get() >= 3000) &&
                    done.compareAndSet(false, true)
                ) {
                    latch.countDown()
                }
            }
        }

        // FIX v1.1.36 (dal log di Ale: snapgram rispondeva "NO_INPUT"): molti
        // siti disegnano il form con JavaScript DOPO il caricamento della
        // pagina; prima il form si riempiva UNA volta sola dopo 1.2s e se
        // l'input non era ancora spuntato il sito veniva buttato via. Ora
        // si riprova finche' il form non risulta SUBMITTED.
        fun trySubmit(view: WebView) {
            if (done.get() || submitted.get()) return
            view.evaluateJavascript(fillFormJs(value)) { r ->
                AppLogger.log("SITI", "Form del sito: " + r)
                if (r != null && r.contains("SUBMITTED")) {
                    submitted.set(true)
                }
            }
        }
        // v1.1.54 (log di Ale del 24/12: "sti siti sono pieni di pubblicita',
        // accettazione, finestre che si devono chiudere"): prima di cercare
        // il form si cliccano i bottoni di consenso/chiusura piu' comuni e si
        // nascondono gli overlay a schermo intero che coprono la pagina.
        fun dismissOverlays(view: WebView) {
            view.evaluateJavascript(dismissOverlaysJs()) { r ->
                if (r != null && r.contains("DISMISSED:") && !r.contains("DISMISSED:0") && !r.contains("DISMISSED:null")) {
                    AppLogger.log("SITI", "Banner/popup chiusi: " + r)
                }
            }
        }
        fun scheduleFormFill(view: WebView) {
            // FIX v1.1.45: form riempito IN FRETTA (0.8/1.6/2.4s), niente piu'
            // attese fino a 16 secondi.
            // v1.1.54 (log 24/12: NO_INPUT perpetuo su snapgram): i siti pieni
            // di pubblicita' disegnano il form TARDI, spesso DOPO un banner
            // che va chiuso: colpi ogni 800ms fino a 6.4s, con il cacciatore
            // di banner prima di ogni colpo
            mainHandler.postDelayed({ if (!done.get()) dismissOverlays(view) }, 400)
            // v1.1.60 (direttiva di Ale: i siti sono LENTI): si riempie il
            // form e si aspetta anche 12 secondi prima di arrendersi
            for (delay in longArrayOf(800, 1600, 2400, 3200, 4000, 4800, 5600, 6400, 8000, 10000, 12000)) {
                mainHandler.postDelayed({
                    if (!done.get() && !submitted.get()) {
                        dismissOverlays(view)
                        trySubmit(view)
                    }
                }, delay)
            }
        }

        // FIX v1.1.38 (dal log di Ale): il poll del DOM e il click dei bottoni
        // "download" si programmano UNA volta sola per tentativo, da qualunque
        // ramo di onPageFinished arrivi (il click della sezione su saveclip
        // NON cambia pagina: prima il poll non partiva MAI e i risultati del
        // sito che FUNZIONA non venivano guardati da nessuno).
        val watchScheduled = AtomicBoolean(false)
        fun scheduleResultsWatch(view: WebView) {
            if (!watchScheduled.compareAndSet(false, true)) return
            // FIX v1.1.45: poll del DOM ogni 800ms dentro il budget
            // v1.1.60: 12 colpi extra di poll per i siti lenti
            val polls = ((timeoutSeconds * 1000) / 800).toInt() + 12
            for (i in 1..polls) {
                mainHandler.postDelayed({ if (!done.get()) pollDom(view) }, i * 800L)
            }
            if (collectAll) {
                // v1.1.40: per le storie si cliccano TUTTI i bottoni download
                // delle card del reel (max 12, tre round: i risultati arrivano
                // a ~15s) e si chiude solo dopo 8s di silenzio dall'ultimo
                // media catturato
                // FIX v1.1.45: clicker dentro i primi 5 secondi
                for (at in longArrayOf(2000, 3500, 5000)) {
                    mainHandler.postDelayed({
                        if (!done.get()) {
                            view.evaluateJavascript(clickDownloadButtonsJs(12)) { r ->
                                AppLogger.log("SITI", "Click bottoni storie: " + r)
                            }
                        }
                    }, at)
                }
                // FIX v1.1.45: silenzio da 2.5s (non piu' 8s), check ogni 500ms
                // v1.1.60: 24 controlli extra del watchdog per i siti lenti
                for (i in 1..(timeoutSeconds * 2 + 24).toInt()) {
                    mainHandler.postDelayed({
                        if (done.get()) return@postDelayed
                        val total = captured.size + downloadUrls.size
                        val last = lastCaptureAt.get()
                        if (total > 0 && last > 0 && System.currentTimeMillis() - last >= 2500) {
                            if (done.compareAndSet(false, true)) {
                                AppLogger.log("SITI", "Silenzio da 2.5s con " + total + " media: chiudo la raccolta")
                                latch.countDown()
                            }
                        }
                    }, i * 500L)
                }
            } else {
                // FIX v1.1.45: click dei bottoni a 2s e 3.5s, non piu' 15s e 30s
                // v1.1.54: due round in piu' (5s/6.5s): i risultati spuntano
                // DOPO il submit del form paziente
                // v1.1.60: click anche a 9s e 12s per i siti lenti
                for (at in longArrayOf(2000, 3500, 5000, 6500, 9000, 12000)) {
                    mainHandler.postDelayed({
                        if (!done.get() && !hasVideoUrl()) {
                            view.evaluateJavascript(clickDownloadButtonsJs(4)) { r ->
                                AppLogger.log("SITI", "Click bottoni download: " + r)
                            }
                        }
                    }, at)
                }
            }
        }

        mainHandler.post {
            try {
                val webView = WebView(context.applicationContext)
                webViewRef.set(webView)
                webView.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    loadsImagesAutomatically = false
                    mediaPlaybackRequiresUserGesture = false
                    userAgentString = StealthHttpClient.ua()
                    // v1.1.67 (audit): la WebView attacca l'header X-Requested-With:
                    // <package> a OGNI richiesta: per Instagram e' la firma che il
                    // "browser" e' un'app. Se il WebView di sistema lo supporta lo si spegne.
                    runCatching {
                        if (androidx.webkit.WebViewFeature.isFeatureSupported(
                                androidx.webkit.WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST
                            )
                        ) {
                            androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet<String>())
                        }
                    }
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
                        // i deep link non web restano bloccati, la pagina resta
                        val navUrl = request.url.toString()
                        if (!navUrl.startsWith("http")) return true
                        // v1.1.56 (log 14:56): dopo il submit, le navigazioni
                        // verso ALTRI domini sono pubblicita' o mirror: se la
                        // pagina naviga via, __sgSiteMedia muore con lei e i
                        // risultati non si leggono piu'. Si resta sul sito.
                        if (submitted.get()) {
                            val siteHost = try { java.net.URI(siteUrl).host?.lowercase() } catch (e: Exception) { null }
                            val navHost = try { java.net.URI(navUrl).host?.lowercase() } catch (e: Exception) { null }
                            // v1.2.19 (log 16:55, storia @hitthedoll): il proxy dei media
                            // di storysaver e' un SOTTOdominio del sito (scontent2.storysaver.net/
                            // download-video/...): la navigazione non finiva nel ramo "altro
                            // dominio" (l'endsWith scatta) e la pagina moriva sul proxy senza
                            // catturare niente. Se naviga verso un sottodominio con un URL
                            // che e' un risultato di download, si cattura e si blocca.
                            if (siteHost != null && navHost != null && navHost != siteHost &&
                                navHost.endsWith("." + siteHost) && isDownloaderResultUrl(navUrl)
                            ) {
                                AppLogger.log("SITI", "Media catturato dalla navigazione (proxy del sito): " + navUrl.take(140))
                                downloadUrls.add(navUrl)
                                lastCaptureAt.set(System.currentTimeMillis())
                                if (!collectAll && done.compareAndSet(false, true)) latch.countDown()
                                return true
                            }
                            if (siteHost != null && navHost != null && navHost != siteHost && !navHost.endsWith("." + siteHost)) {
                                // v1.1.62 (log 23:00:14): il click del bottone download
                                // naviga verso il CDN del sito (dl.snapcdn.app): prima la
                                // navigazione veniva bloccata e l'URL buttato via col media
                                // in mano ("nessun media trovato"). Se l'URL e' un risultato
                                // di download si cattura e POI si blocca: la pagina resta viva.
                                if (isDownloaderResultUrl(navUrl)) {
                                    AppLogger.log("SITI", "Media catturato dalla navigazione bloccata: " + navUrl.take(140))
                                    downloadUrls.add(navUrl)
                                    lastCaptureAt.set(System.currentTimeMillis())
                                    if (!collectAll && done.compareAndSet(false, true)) latch.countDown()
                                } else {
                                    AppLogger.log("SITI", "Navigazione bloccata (fuori dal sito): " + navUrl.take(100))
                                }
                                return true
                            }
                        }
                        return false
                    }

                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        val u = request.url.toString()
                        // FIX v1.1.42: molti siti servono i media dal PROPRIO
                        // dominio (es. /download?file=...): prima invisibili
                        if ((isMediaUrl(u) || u.contains("snapcdn") || u.contains("rapidcdn")) && isDownloaderResultUrl(u) ||
                            isSiteMediaUrl(u, siteUrl)
                        ) {
                            AppLogger.log("SITI", "Media intercettato dalla rete: " + u.take(140))
                            captured.add(u)
                            lastCaptureAt.set(System.currentTimeMillis())
                            // v1.1.40: in collectAll NON si chiude al primo media
                            if (!collectAll && done.compareAndSet(false, true)) latch.countDown()
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView, finishedUrl: String) {
                        AppLogger.log("SITI", "Pagina caricata: " + finishedUrl)
                        if (done.get()) return
                        // v1.1.55: hook fetch/XHR del SITO (la sua API risponde
                        // coi link dei media: il JSON va letto, non solo il DOM)
                        view.evaluateJavascript(SITE_HOOK_JS) { }
                        // 1) se serve una sezione (es. saveclip) si clicca prima quella
                        if (section != null && !sectionDone.getAndSet(true)) {
                            view.evaluateJavascript(sectionClickJs(section)) { r ->
                                AppLogger.log("SITI", "Click sezione: " + r)
                            }
                            // la sezione puo' cambiare pagina (nuovo onPageFinished) o
                            // restare nella stessa: comunque il form si riempie dopo poco
                            scheduleFormFill(view)
                            // FIX v1.1.38 (dal log di Ale): su saveclip il click della
                            // sezione NON cambia pagina, quindi il secondo onPageFinished
                            // non arriva MAI e poll/clicker non partivano: si programmano
                            // anche qui, una volta sola
                            scheduleResultsWatch(view)
                            return
                        }
                        // 2) incolla il valore nel form e premi il bottone
                        //    (FIX v1.1.36: con RETRY, vedi scheduleFormFill).
                        //    FIX v1.1.38: dopo il primo SUBMITTED niente piu'
                        //    riempimenti: le pagine dei risultati hanno ancora
                        //    l'input e ricominciare da capo buttava tempo
                        if (!submitted.get()) scheduleFormFill(view)
                        scheduleResultsWatch(view)
                    }
                }
                // FIX v1.1.37 (dal log di Ale): saveclip trova le storie ma i media
                // partono come DOWNLOAD veri (Content-Disposition), che la WebView
                // non naviga: senza questo listener quegli URL andavano persi.
                webView.setDownloadListener { dlUrl, _, _, mime, _ ->
                    val u = dlUrl.orEmpty()
                    // v1.1.62 (log 22:46): snapgram serve il file come BLOB creato
                    // senza fetch visibili: si cerca l'URL vero tra le risorse
                    // caricate, l'hook del sito e il DOM, come nella WebView manuale
                    if (u.startsWith("blob:")) {
                        AppLogger.log("SITI", "Download via blob: cerco l'URL del file nella pagina")
                        mainHandler.post {
                            webView.evaluateJavascript(BLOB_RESOLVE_JS) { raw ->
                                val found = raw?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "null" }
                                if (found != null && found.startsWith("http")) {
                                    AppLogger.log("SITI", "Media risolto dal blob: " + found.take(140))
                                    downloadUrls.add(found)
                                    lastCaptureAt.set(System.currentTimeMillis())
                                    if (!collectAll && done.compareAndSet(false, true)) latch.countDown()
                                } else {
                                    AppLogger.log("SITI", "Dietro il blob nessun URL media (risorse/hook/DOM vuoti)")
                                }
                            }
                        }
                        return@setDownloadListener
                    }
                    if (u.isNotEmpty() && (isDownloaderResultUrl(u) ||
                        (mime ?: "").startsWith("video") || (mime ?: "").startsWith("image"))
                    ) {
                        AppLogger.log("SITI", "Media da download del sito: " + u.take(140))
                        downloadUrls.add(u)
                        lastCaptureAt.set(System.currentTimeMillis())
                        // v1.1.40: in collectAll NON si chiude al primo media
                        if (!collectAll && done.compareAndSet(false, true)) latch.countDown()
                    }
                }
                webView.loadUrl(siteUrl)
            } catch (e: Exception) {
                AppLogger.log("SITI", "Errore creazione WebView: " + e.message)
                latch.countDown()
            }
        }

        // v1.1.60 (direttiva di Ale: i siti sono LENTI): se il budget e'
        // scaduto SENZA nessun media e la pagina si sta ancora caricando
        // (document.readyState != "complete", il "document ready" che in
        // PHP si aspettava), si continua ad aspettare 1 secondo alla volta
        // per altri 8: il media dei siti lenti arriva quando la pagina
        // finisce di caricare
        var arrived = latch.await(timeoutSeconds, TimeUnit.SECONDS)
        if (!arrived && captured.isEmpty() && downloadUrls.isEmpty()) {
            var grace = 8
            while (grace > 0) {
                val ready = arrayOfNulls<String>(1)
                val readyLatch = CountDownLatch(1)
                mainHandler.post {
                    val v = webViewRef.get()
                    if (v == null) readyLatch.countDown()
                    else v.evaluateJavascript("document.readyState") { r ->
                        ready[0] = r
                        readyLatch.countDown()
                    }
                }
                readyLatch.await(2, TimeUnit.SECONDS)
                val rs = (ready[0] ?: "").removeSurrounding("\"")
                if (rs == "complete") {
                    AppLogger.log("SITI", "Pagina completa ma nessun media: chiudo")
                    break
                }
                AppLogger.log("SITI", "Pagina non completa (" + rs + "): aspetto ancora, sito lento")
                arrived = latch.await(1, TimeUnit.SECONDS)
                if (arrived) break
                grace--
            }
        }
        done.set(true)
        // FIX v1.1.36: se il sito non ha prodotto niente, si fotografa la
        // pagina (titolo, testo visibile, link/immagini, captcha?): il log
        // dice PERCHE' e' fallito, non solo "nessun media trovato"
        if (captured.isEmpty()) {
            val diagLatch = CountDownLatch(1)
            mainHandler.post {
                val view = webViewRef.get()
                if (view == null) {
                    diagLatch.countDown()
                } else {
                    // FIX v1.1.42: la diagnostica tornava "null" quando la
                    // pagina stava ancora navigando: 5 tentativi (v1.1.56)
                    // prima di arrendersi, cosi' il log dice COSA c'e' davvero
                    // sul sito (form, errore, bottoni, risultati, hook).
                    fun tryDiag(attempt: Int) {
                        view.evaluateJavascript(DIAG_JS) { raw ->
                            if (raw == "null" && attempt < 5) {
                                mainHandler.postDelayed({ tryDiag(attempt + 1) }, 500)
                            } else {
                                AppLogger.log("SITI", "Diagnostica pagina fallita: " + raw)
                                diagLatch.countDown()
                            }
                        }
                    }
                    tryDiag(1)
                }
            }
            // FIX v1.1.45: diagnostica breve, non ruba tempo
            diagLatch.await(2, TimeUnit.SECONDS)
        }
        mainHandler.post {
            runCatching {
                webViewRef.get()?.stopLoading()
                webViewRef.get()?.destroy()
            }
        }
        return@withContext (captured.toList().filter { isDownloaderResultUrl(it) || isSiteMediaUrl(it, siteUrl) } + downloadUrls.toList()).distinct()
    }

    /**
     * FIX v1.1.42 (post Threads che non scaricavano): molti siti di download
     * servono i media dal PROPRIO dominio (es. threadsdownloader.com/dl/...
     * o /download?file=...) e non dai CDN noti: prima erano invisibili sia
     * alla cattura di rete che al filtro finale. Un URL e' un media del sito
     * se ha estensione video, oppure se e' dello STESSO dominio del sito e il
     * path parla di download/media/file.
     */
    private fun isSiteMediaUrl(u: String, siteUrl: String): Boolean {
        val lower = u.lowercase()
        if (!lower.startsWith("http")) return false
        // FIX v1.1.43: _rsc= e' il prefetch React/Next delle voci di menu del
        // sito, non un media (savethread.app fregava la cattura con quelle)
        if (lower.contains("_rsc=")) return false
        val noQuery = lower.substringBefore('?')
        // FIX v1.1.44 (log 08:35): FONT e ASSET STATICI del sito non sono
        // media: snapgram serve i woff2 da /_next/static/media/ (il segmento
        // "media" del path li faceva passare per foto) e threadsdownloader
        // il logo da /assets/img/logo_512.png
        if (noQuery.endsWith(".woff") || noQuery.endsWith(".woff2") ||
            noQuery.endsWith(".ttf") || noQuery.endsWith(".otf") ||
            noQuery.endsWith(".eot") || noQuery.endsWith(".svg")
        ) return false
        if (listOf("/_next/", "/static/", "/assets/").any { noQuery.contains(it) }) return false
        val fileName = noQuery.substringAfterLast('/', "")
        if (listOf("logo", "icon", "favicon", "sprite", "placeholder", "banner", "avatar", "default")
                .any { fileName.contains(it) }) return false
        // FIX v1.1.44: "download" si cerca nel path SENZA il dominio: l'host
        // dei siti di download contiene "download" (threadsdownloader.com)
        // e la v1.1.43 matchava il logo del sito come foto del post
        val pathOnly = noQuery.substringAfter("://", "").substringAfter('/', "")
        if (noQuery.endsWith(".mp4") || noQuery.endsWith(".m4v") ||
            noQuery.endsWith(".mov") || noQuery.endsWith(".webm")
        ) return true
        if (noQuery.endsWith(".jpg") || noQuery.endsWith(".jpeg") ||
            noQuery.endsWith(".png") || noQuery.endsWith(".webp")
        ) {
            // immagini: solo se il path parla di download/media (no loghi)
            if (pathOnly.contains("download") || noQuery.contains("/media") || noQuery.contains("/dl/")) return true
        }
        val siteHost = try { java.net.URI(siteUrl).host?.lowercase() } catch (e: Exception) { null } ?: return false
        val uHost = try { java.net.URI(u).host?.lowercase() } catch (e: Exception) { null } ?: return false
        if (uHost == siteHost || uHost.endsWith("." + siteHost)) {
            // FIX v1.1.43 (log 07:50): "threads-photo-downloader" e' una PAGINA
            // del sito (contiene "download" come substring) e la v1.1.42 la
            // catturava come media: il download riceveva HTML e falliva, e i
            // siti successivi non venivano MAI provati. Ora contano solo i
            // SEGMENTI ESATTI di path (download, dl, media, file, proxy, get)
            // con qualcosa DOPO il segmento o con un query param di contenuto.
            val path = noQuery.substringAfter("://", "").substringAfter('/', "")
            val segs = path.split('/').filter { it.isNotEmpty() }
            // v1.2.19 (log 16:55): il proxy di storysaver serve i media da
            // /download-video/...: il segmento ESATTO "download" non matchava
            // e il media veniva scartato dal filtro di rete
            val idx = segs.indexOfFirst { it == "download" || it.startsWith("download-") || it == "dl" || it.startsWith("dl-") || it == "media" || it == "file" || it == "proxy" || it == "get" }
            if (idx >= 0) {
                val hasAfter = idx < segs.size - 1
                val q = lower.substringAfter('?', "")
                val hasContentQuery = listOf("file=", "url=", "link=", "video=", "u=", "id=").any { q.contains(it) }
                if (hasAfter || hasContentQuery) return true
            }
        }
        return false
    }

    /** True se l'URL sembra proprio un media scaricabile (CDN noti o estensione media). */
    private fun isDownloaderResultUrl(u: String): Boolean {
        val lower = u.lowercase()
        if (!lower.startsWith("http")) return false
        if (lower.contains("s150x150") || lower.contains("s320x320") || lower.contains("profile_pic") ||
            lower.contains("/rsrc.php") || lower.contains("static.cdninstagram") || lower.contains("/t39.") ||
            // FIX v1.1.39: le miniature di snapinsta arrivano da rapidcdn /thumb:
            // sono anteprime, i media veri sono i link /v2?token=
            lower.contains("rapidcdn.app/thumb")
        ) return false
        val bad = listOf(
            "google", "doubleclick", "googlesyndication", "gstatic", "googletagmanager",
            "analytics", "adservice", "facebook.com/tr", "connect.facebook", "fonts.",
            "recaptcha", "hcaptcha", "cloudflare", "schema.org", "w3.org", "apple.com", "microsoft"
        )
        if (bad.any { lower.contains(it) }) return false
        val goodHosts = listOf(
            "cdninstagram", "scontent", "fbcdn", "snapcdn", "rapidcdn", "byteoversea", "tiktokcdn"
        )
        if (goodHosts.any { lower.contains(it) }) return true
        val noQuery = lower.substringBefore('?')
        return listOf(".mp4", ".jpg", ".jpeg", ".png", ".webp").any { noQuery.endsWith(it) }
    }

    /** Stringa JS quotata in sicurezza (per incollare link/nomi nei form dei siti). */
    private fun jsString(s: String): String {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\""
    }

    /** JS: clicca la sezione giusta del sito (es. "stories" su saveclip). */
    private fun sectionClickJs(section: String): String {
        return "(function(){try{var els=Array.prototype.slice.call(document.querySelectorAll('a,button,[role=tab]'));" +
            "for(var i=0;i<els.length;i++){var t=((els[i].textContent||'')+' '+(els[i].getAttribute('href')||'')).toLowerCase();" +
            "if(t.indexOf(" + jsString(section) + ")>=0&&t.length<80){var r=els[i].getBoundingClientRect();" +
            "if(r.width>0&&r.height>0){els[i].click();return 'CLICKED:'+t.trim();}}}}catch(e){}return 'NO_SECTION';})()"
    }

    /**
     * v1.1.54 (log di Ale del 24/12): i siti di download sono pieni di banner
     * "accetta cookie", popup e overlay pubblicitari che coprono il form.
     * Questo JS clicca i bottoni di consenso/chiusura piu' comuni (solo
     * elementi foglia con testo corto, cosi' non tocca i bottoni del form)
     * e nasconde gli overlay position:fixed riconoscibili da classe/id.
     */
    private fun dismissOverlaysJs(): String {
        return "(function(){try{var n=0;" +
            "var els=document.querySelectorAll('button,a,[role=button],span,div');" +
            "var re=/^(accept|agree|accetto|accetta|got it|ok|okay|continue|chiudi|close|dismiss|allow|capito|ho capito|x)\\s*$/i;" +
            "var re2=/(accept all|accetta tutto|accetto tutti|agree|got it|close ad|chiudi pubblicit|non vender|do not sell|consent)/i;" +
            "for(var i=0;i<els.length&&n<5;i++){var el=els[i];" +
            "if(el.children.length>0)continue;" +
            "var t=((el.textContent||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.getAttribute('title')||'')).trim().toLowerCase();" +
            "if(!t||t.length>40)continue;" +
            "if(re.test(t)||re2.test(t)){el.click();n++;}}" +
            "var ov=document.querySelectorAll('div,section,aside');" +
            "for(var j=0;j<ov.length;j++){var o=ov[j];var cs;try{cs=getComputedStyle(o);}catch(e){continue;}" +
            "var idc=((o.getAttribute('class')||'')+' '+(o.getAttribute('id')||'')).toLowerCase();" +
            "if(/overlay|modal|popup|consent|cookie|gdpr|interstitial|banner|adsbox|ad-box/.test(idc)&&cs.position=='fixed'){o.style.display='none';n++;}}" +
            "return 'DISMISSED:'+n;}catch(e){return 'ERR:'+e.message;}})()"
    }

    /** JS (v1.1.37, dal log di Ale): incolla il valore nel primo input o
     * textarea visibile, CERCANDO ANCHE DENTRO GLI IFRAME same-origin (su
     * snapgram e storiesig l'input non risultava mai visibile nel documento
     * principale), e preme il bottone GIUSTO: prima quello dentro il form
     * dell'input, poi quello nel contenitore vicino, poi uno globale ma
     * escludendo i link di navigazione (su storysaver veniva cliccata la voce
     * "Downloader" del menu' invece del bottone del form). Ultima spiaggia:
     * simula l'invio con il tasto Enter. */
    private fun fillFormJs(value: String): String {
        return "(function(){try{" +
            "function vis(el){var r=el.getBoundingClientRect();return r.width>0&&r.height>0;}" +
            "function inputsOf(doc,v){return Array.prototype.slice.call(doc.querySelectorAll('input,textarea'))" +
            ".filter(function(i){if((i.tagName||'').toLowerCase()=='textarea')return true;" +
            "var t=(i.type||'text').toLowerCase();return t=='text'||t=='url'||t=='search'||t=='tel'||t=='';})" +
            ".filter(function(i){return !v||vis(i);});}" +
            "var doc=document;var ins=inputsOf(doc,true);" +
            "if(ins.length==0){var fr=document.querySelectorAll('iframe');" +
            "for(var f=0;f<fr.length;f++){try{var fd=fr[f].contentDocument;" +
            "if(fd){var fi=inputsOf(fd,true);if(fi.length>0){doc=fd;ins=fi;break;}}}catch(e){}}}" +
            // v1.1.54 (log 24/12, NO_INPUT perpetuo): se nessun input
            // VISIBILE esiste da nessuna parte, si riprovano tutti i
            // documenti SENZA il filtro vis(): certi form vivono in
            // contenitori zero-size finche' la pagina non finisce le sue
            // animazioni/pubblicita'
            "if(ins.length==0){ins=inputsOf(doc,false);" +
            "if(ins.length==0){var fr2=document.querySelectorAll('iframe');" +
            "for(var f2=0;f2<fr2.length;f2++){try{var fd2=fr2[f2].contentDocument;" +
            "if(fd2){var fi2=inputsOf(fd2,false);if(fi2.length>0){doc=fd2;ins=fi2;break;}}}catch(e){}}}}" +
            "if(ins.length==0)return 'NO_INPUT';" +
            "if(ins.length>1){ins.sort(function(a,b){function sc(i){var m=((i.placeholder||'')+' '+(i.getAttribute('aria-label')||'')).toLowerCase();return /instagram|insta|link|url|post|reel|story|video|photo/.test(m)?0:1;}return sc(a)-sc(b);});}" +
            "var inp=ins[0];var pd=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(inp),'value');" +
            "if(pd&&pd.set){pd.set.call(inp," + jsString(value) + ")}else{inp.value=" + jsString(value) + "}" +
            "inp.dispatchEvent(new Event('input',{bubbles:true}));inp.dispatchEvent(new Event('change',{bubbles:true}));" +
            "function txt(el){return ((el.textContent||'')+' '+(el.value||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.getAttribute('title')||'')).toLowerCase();}" +
            "function pick(list){for(var i=0;i<list.length;i++){var el=list[i];" +
            "if(!/download|scarica|search|cerca|start|convert|submit|get|load|paste|incolla|go|invia/.test(txt(el)))continue;" +
            "if(!vis(el))continue;" +
            "if(el.tagName=='A'){var h=el.getAttribute('href')||'';if(h&&h.charAt(0)!='#'&&h.indexOf('javascript')!=0)continue;}" +
            "return el;}return null;}" +
            "var btn=null;" +
            "if(inp.form){btn=pick(Array.prototype.slice.call(inp.form.querySelectorAll('button,input[type=submit],a[role=button]')));" +
            "if(!btn){btn=inp.form.querySelector('button[type=submit],input[type=submit],button:not([type=button])');}}" +
            "if(!btn){var pc=inp.closest('div,section,fieldset');" +
            "if(pc){btn=pick(Array.prototype.slice.call(pc.querySelectorAll('button,input[type=submit],a[role=button]')));}}" +
            "if(!btn){btn=pick(Array.prototype.slice.call(doc.querySelectorAll('button,input[type=submit],a[role=button]')));}" +
            "if(btn&&vis(btn)){btn.click();return 'SUBMITTED';}" +
            "try{inp.dispatchEvent(new KeyboardEvent('keydown',{bubbles:true,key:'Enter',keyCode:13,which:13}));" +
            "inp.dispatchEvent(new KeyboardEvent('keyup',{bubbles:true,key:'Enter',keyCode:13,which:13}));}catch(e){}" +
            "return 'NO_BUTTON_ENTER';}catch(e){return 'ERR:'+e.message;}})()"
    }

    /** JS (v1.1.39, dal log di Ale): clicca i bottoni "Download" dei risultati
     * dando PRIORITA' ai video (poi immagini, poi miniature): su saveclip la
     * prima voce di ogni card e' "Download Thumbnail" e la v1.1.38 la cliccava
     * per prima chiudendo il tentativo con la miniatura. Ora si matchano anche
     * [onclick] e i div/span foglia (i bottoni di saveclip non sono ne'
     * <button> ne' <a>: la diagnostica dl non li vedeva). I link di navigazione
     * reali restano VIETATI. */
    private fun clickDownloadButtonsJs(maxClicks: Int = 4): String {
        // v1.1.56 (log 14:56): il clicker ricliccava il BOTTONE DEL FORM (su
        // snapgram/storysaver si chiama proprio "Download"): ogni click
        // ricaricava la pagina e azzerava __sgSiteMedia, l'hook moriva con
        // lei. Ora il form del link e' intoccabile e i link che puntano gia'
        // a un media si raccolgono senza click.
        return "(function(){try{var cands=[];var got=0;" +
            "window.__sgSiteMedia=window.__sgSiteMedia||[];" +
            "function vis(b){var r=b.getBoundingClientRect();return r.width>0&&r.height>0;}" +
            "var bs=Array.prototype.slice.call(document.querySelectorAll('button,a,[role=button],[onclick],div,span'));" +
            "for(var i=0;i<bs.length;i++){var b=bs[i];" +
            "var t=((b.textContent||'')+' '+(b.getAttribute('aria-label')||'')+' '+(b.getAttribute('title')||'')).toLowerCase();" +
            "if(!/download|scarica|salva|save/.test(t))continue;if(/downloader|downloading/.test(t))continue;if(!vis(b))continue;" +
            // v1.1.56: MAI cliccare dentro il form del link: e' il bottone del
            // submit, ricliccarlo ricarica la pagina e azzera l'hook
            "var f=b.closest('form');if(f&&f.querySelector('input:not([type=submit]):not([type=button]):not([type=checkbox]):not([type=radio]):not([type=hidden]),textarea'))continue;" +
            "if(b.tagName=='A'){var h=b.getAttribute('href')||'';" +
            "var real=h&&h.charAt(0)!='#'&&h.indexOf('javascript')!=0;" +
            "if(real){if(/play\\.google|apps\\.apple/i.test(h))continue;" +
            // v1.1.56: l'href che e' GIA' un media si mette da parte SENZA
            // cliccare: il click naviga e la pagina (con l'hook) muore
            "if(b.hasAttribute('download')||/snapcdn|rapidcdn|scontent|cdninstagram|fbcdn|\\.mp4|\\.jpg|\\.jpeg|\\.png|\\.webp/i.test(h)){var ha=b.href||h;if(ha&&window.__sgSiteMedia.indexOf(ha)<0){window.__sgSiteMedia.push(ha);}got++;continue;}" +
            "if(!b.hasAttribute('download'))continue;}}" +
            "if((b.tagName=='DIV'||b.tagName=='SPAN')&&b.children.length>0)continue;" +
            "var p=b.closest('div,li,article,section');" +
            "var score=(p&&p.querySelector('img,video'))?2:0;" +
            "if(/video/.test(t))score+=4;else if(/image|foto|photo/.test(t))score+=3;else if(/thumb|miniatura/.test(t))score+=1;" +
            "cands.push([score,i,b]);}" +
            "cands.sort(function(x,y){return y[0]-x[0]||x[1]-y[1];});" +
            "var n=0;for(var j=0;j<cands.length&&n<" + maxClicks + ";j++){cands[j][2].click();n++;}" +
            "return 'CLICKED:'+n+(got>0?('/GOT:'+got):'');}catch(e){return 'ERR:'+e.message;}})()"
    }

    /** JS (v1.1.39): fotografia della pagina quando un sito non produce media.
     * dl = href o tag dei primi 8 bottoni "download" (gli href relativi che
     * iniziano con / sono rumore di menu' e vengono saltati), dh = outerHTML
     * dei primi 3 elementi con testo esatto "Download Video"/"Download
     * Thumbnail"/"Download Image"/"Scarica video" (dal log: i bottoni di
     * saveclip non sono ne' <button> ne' <a>, cosi' la prossima volta si vede
     * il tag esatto), imgs = i primi 3 src delle immagini. */
    private val DIAG_JS = "(function(){try{var t=(document.title||'').slice(0,80);" +
        "var txt=((document.body&&document.body.innerText)||'').replace(/\\s+/g,' ').slice(0,300);" +
        "var links=document.querySelectorAll('a[href]').length;" +
        "var imgs=document.querySelectorAll('img').length;" +
        "var vids=document.querySelectorAll('video').length;" +
        "var captcha=document.querySelector('iframe[src*=captcha],iframe[src*=challenge],[class*=captcha],[id*=captcha]')?1:0;" +
        "var dls=[];var es=document.querySelectorAll('a,button,[role=button],[onclick]');" +
        "for(var i=0;i<es.length&&dls.length<8;i++){var el=es[i];" +
        "var et=((el.textContent||'')+' '+(el.getAttribute('aria-label')||'')).toLowerCase();" +
        "if(/download|scarica|salva/.test(et)){var hh=el.getAttribute('href')||('btn:'+el.tagName);" +
        "if(hh.charAt(0)=='/')continue;dls.push(hh.slice(0,90));}}" +
        "var dh=[];try{var snap=document.evaluate(\"//*[text()='Download Video' or text()='Download Thumbnail' or text()='Download Image' or text()='Scarica video']\",document,null,XPathResult.ORDERED_NODE_SNAPSHOT_TYPE,null);" +
        "for(var q=0;q<snap.snapshotLength&&dh.length<3;q++){dh.push((snap.snapshotItem(q).outerHTML||'').slice(0,150));}}catch(e){}" +
        "var isrc=[];var ims=document.querySelectorAll('img');" +
        "for(var j=0;j<ims.length&&isrc.length<3;j++){isrc.push((ims[j].src||'').slice(0,100));}}" +
        "var sg=[];try{var sm=window.__sgSiteMedia||[];for(var k2=0;k2<sm.length&&sg.length<8;k2++){sg.push(String(sm[k2]).slice(0,120));}sg.unshift('n='+sm.length);}catch(e){}" +
        "return JSON.stringify({titolo:t,testo:txt,link:links,img:imgs,video:vids,captcha:captcha,dl:dls,dh:dh,imgs:isrc,sg:sg});}catch(e){return 'ERR:'+e.message;}})()"

    /** JS: raccoglie tutti gli URL media presenti nel DOM dei risultati del sito. */
    /** JS (v1.1.39): raccoglie tutti gli URL media del DOM dei risultati
     * (anche dentro gli iframe same-origin) e in piu' scanna l'HTML della
     * pagina con una regex per i proxy CDN a token (snapcdn/rapidcdn): i
     * link dei video spesso stanno negli script o negli attributi, non
     * ancora nel DOM visibile. FIX RADICE (log di Ale del 22/12): prima
     * ritornava JSON.stringify(out), cioe' una STRINGA, e evaluateJavascript
     * consegna il valore gia' JSON-encoded, quindi arrivava quotata e il
     * parse lato Kotlin falliva sempre, in silenzio. Ora ritorna l'ARRAY. */
    private val POLL_DOM_JS = "(function(){var out=[];var seen={}" +
        "function add(u){if(u&&u.indexOf('http')==0&&!seen[u]){seen[u]=1;out.push(u);}}" +
        "function scan(doc){var as=doc.querySelectorAll('a[href]');for(var i=0;i<as.length;i++){add(as[i].href);}" +
        "var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++){add(vs[i].currentSrc||vs[i].src);" +
        "var s=vs[i].querySelector('source');if(s){add(s.src);}}" +
        "var im=doc.querySelectorAll('img');for(var i=0;i<im.length;i++){add(im[i].src);}}" +
        "try{scan(document);}catch(e){}" +
        "try{var sm=window.__sgSiteMedia||[];for(var k=0;k<sm.length;k++){add(sm[k]);}}catch(e){}" +
        "try{var fr=document.querySelectorAll('iframe');for(var f=0;f<fr.length;f++){if(fr[f].contentDocument){scan(fr[f].contentDocument);}}}catch(e){}" +
        "try{var html=document.documentElement.innerHTML;" +
        "var re=/https?:\\/\\/[a-zA-Z0-9.-]*(snapcdn|rapidcdn)\\.app\\/[a-zA-Z0-9]+\\?token=[A-Za-z0-9._-]+/g;" +
        "var m;while((m=re.exec(html))!==null){add(m[0]);}}catch(e){}" +
        "return out;})()"

    /**
     * v1.1.62: dietro un download blob del sito si cerca l'URL VERO del
     * file: risorse caricate dal browser (performance), URL raccolti
     * dall'hook dei siti e elementi media del DOM. Come SEEN_FULL_JS
     * della WebView manuale, ma legge anche __sgSiteMedia.
     */
    private val BLOB_RESOLVE_JS = """(function(){
  var bad = /doubleclick|googlesyndication|google-analytics|analytics|recaptcha|hcaptcha|facebook\.com\/tr/i;
  function ok(u){
    if (!u || u.indexOf('http') !== 0 || bad.test(u)) return false;
    if (/(snapcdn|rapidcdn|scontent|cdninstagram|fbcdn|byteoversea|tiktokcdn)/i.test(u)) return true;
    if (/\.(mp4|m4v|mov|webm|jpg|jpeg|png|webp)(\?|$)/i.test(u)) return true;
    return /(download|dl|proxy|saveinsta|media|file)\/?[a-z0-9]*\?token=/i.test(u);
  }
  try {
    var es = performance.getEntriesByType('resource');
    for (var j = es.length - 1; j >= 0; j--) { if (ok(es[j].name)) return es[j].name; }
  } catch (e) {}
  try {
    var sm = window.__sgSiteMedia || [];
    for (var i = sm.length - 1; i >= 0; i--) { if (ok(sm[i])) return sm[i]; }
  } catch (e) {}
  try {
    var els = document.querySelectorAll('video,source,img,a');
    for (var k = els.length - 1; k >= 0; k--) {
      var el = els[k];
      var c = [el.currentSrc, el.src, el.href];
      for (var m = 0; m < 3; m++) { if (ok(c[m])) return c[m]; }
    }
  } catch (e) {}
  return '';
})()"""
}
