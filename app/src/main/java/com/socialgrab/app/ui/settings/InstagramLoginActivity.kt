package com.socialgrab.app.ui.settings

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.net.InstagramSession
import java.util.concurrent.atomic.AtomicBoolean

/**
 * FIX v1.1.34 (la mattina delle storie mute, log del 22/12): il login si
 * chiudeva nell'istante esatto in cui comparivano i cookie sessionid e
 * ds_user_id, che e' lo STESSO istante in cui Instagram mostra la pagina
 * di verifica di sicurezza update_risky_contactpoint. Ale non vedeva niente
 * ("si toglie e mi dice connesso") e la sessione restava mezza bloccata:
 * Instagram dirottava tutte le pagine sulla challenge invisibile e le storie
 * non si scaricavano piu'.
 *
 * Ora:
 * - i cookie vengono salvati ogni volta che ci sono (sempre freschi);
 * - se la pagina corrente e' una challenge di sicurezza, la WebView NON si
 *   chiude: Ale la vede, la completa, e il login si chiude da solo quando
 *   arriva su una pagina normale (oppure col bottone "Fatto");
 * - il retry automatico con l'UA desktop scatta SOLO sulla pagina di login
 *   (mai su una challenge, che verrebbe ricaricata mentre Ale la compila);
 * - bottone "Fatto" in alto a destra per chiudere a mano quando si vuole.
 *
 * Logica storica mantenuta: UA ripulito dai token "wv" (Instagram serve alle
 * WebView una shell degradata), sfondo bianco forzato, schema non web
 * bloccati (instagram:// dell'interstitial "Apri Instagram").
 */
class InstagramLoginActivity : ComponentActivity() {

    private val uaDesktopChrome =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/160.0.0.0 Safari/537.36"

    private var mobileUa: String = ""
    private val autoRetried = AtomicBoolean(false)
    private lateinit var webView: WebView

    /**
     * Pagine in cui il login NON e' finito. FIX v1.1.35: la lista copre
     * TUTTI i passaggi di verifica di Meta. Il passo "Verifica mail" della
     * challenge vive su URL (/emails, confirm_email) che la v1.1.34 non
     * riconosceva: per quello la WebView si chiudeva dicendo "loggato"
     * mentre Ale non aveva ancora messo la password.
     */
    private fun isChallengeUrl(url: String): Boolean =
        url.contains("update_risky_contactpoint") ||
            url.contains("challenge_context") ||
            url.contains("/challenge/") ||
            url.contains("/checkpoint/") ||
            url.contains("/emails") ||
            url.contains("confirm_email") ||
            url.contains("two_factor") ||
            url.contains("/accounts/signup") ||
            url.contains("/signup") ||
            url.contains("/login_activity")

    private fun isLoginUrl(url: String): Boolean =
        url.contains("/accounts/login")

    /**
     * FIX v1.1.35: l'UNICA pagina che chiude il login da sola. Qualsiasi
     * altra pagina NON e' una prova di login riuscito: i cookie nel jar
     * possono essere quelli VECCHI di una sessione in challenge appesa.
     */
    private fun isInstagramHome(url: String): Boolean {
        val host = runCatching { android.net.Uri.parse(url).host }.getOrNull() ?: return false
        val path = runCatching { android.net.Uri.parse(url).path }.getOrNull() ?: ""
        return (host == "instagram.com" || host == "www.instagram.com") &&
            (path.isNullOrEmpty() || path == "/")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.log("LOGIN", "Apertura login in Activity dedicata (niente Compose, niente layer software)")
        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            mobileUa = cleanWebViewUa(settings.userAgentString)
            settings.userAgentString = mobileUa
            // v1.1.67 (audit): spegne l'header X-Requested-With: <package> che la
            // WebView attacca a OGNI richiesta: per Instagram e' la firma che il
            // "browser" e' un'app (fingerprint piu' grosso di tutti)
            runCatching {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(
                        androidx.webkit.WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST
                    )
                ) {
                    androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet<String>())
                }
            }
            AppLogger.log("LOGIN", "UA in uso: " + settings.userAgentString)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            val stale = CookieManager.getInstance().getCookie("https://www.instagram.com/").orEmpty()
            if (stale.contains("sessionid=")) {
                AppLogger.log("LOGIN", "Sessione precedente trovata nella WebView (cookie vecchi): usa Ricomincia per pulire")
            }
            // La cache puo' contenere la shell rotta delle versioni prima
            clearCache(true)
            clearFormData()

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    AppLogger.log("LOGIN", "Pagina caricata: $url | WebView ${view.width}x${view.height}")
                    // Sfondo bianco forzato: se Instagram serve il tema scuro
                    // sopra uno sfondo gia' scuro non si vede nulla
                    view.evaluateJavascript(
                        "(function(){try{document.documentElement.style.backgroundColor='#ffffff';" +
                            "document.body.style.backgroundColor='#ffffff'}catch(e){}})()"
                    ) { }
                    // Diagnostica + retry automatico: se la pagina di login e'
                    // una shell vuota (0 campi input, tipico dell'interstitial
                    // "Apri Instagram"), riprovo con l'UA desktop
                    view.evaluateJavascript(
                        "(function(){try{var b=document.body;" +
                            "return document.querySelectorAll('input').length+'|'+(b?(b.innerText||'').length:0)" +
                            "+'|'+(b?getComputedStyle(b).backgroundColor:'')}catch(e){return 'ERR|'+e}})()"
                    ) { raw ->
                        val decoded = if (raw.isNullOrBlank() || raw == "null") "?|?" else {
                            runCatching { org.json.JSONObject("{\"r\":$raw}").optString("r") }
                                .getOrDefault(raw ?: "?")
                        }
                        AppLogger.log("LOGIN", "Contenuto pagina (input|testo|sfondo): $decoded")
                        val inputs = decoded.substringBefore("|").toIntOrNull() ?: -1
                        // FIX v1.1.34: il retry con UA desktop scatta SOLO
                        // sulla pagina di login: una challenge di sicurezza puo'
                        // avere 0 input per un attimo e NON va mai ricaricata
                        // mentre Ale la sta compilando.
                        if (inputs == 0 && !autoRetried.get() && isLoginUrl(url)) {
                            autoRetried.set(true)
                            AppLogger.log("LOGIN", "Pagina di login senza campi input: riprovo con UA desktop Chrome")
                            switchUa(1)
                        }
                    }
                    val cookies = CookieManager.getInstance()
                        .getCookie("https://www.instagram.com/").orEmpty()
                    val names = cookies.split(";")
                        .mapNotNull { it.substringBefore("=").trim().takeIf { it.isNotBlank() } }
                    AppLogger.log("LOGIN", "Cookie presenti (nomi): ${names.joinToString(",")}")
                    val hasSession = cookies.contains("sessionid=") && cookies.contains("ds_user_id=")
                    if (!hasSession) return
                    // FIX v1.1.34: cookie salvati ogni volta che ci sono,
                    // cosi' restano sempre freschi (anche durante la challenge)
                    InstagramSession.get(applicationContext).saveWebCookies(cookies)
                    when {
                        isChallengeUrl(url) -> {
                            AppLogger.log(
                                "LOGIN",
                                "Verifica di sicurezza Instagram rilevata ($url): NON chiudo, aspetto che Ale la completi"
                            )
                            toast("Instagram chiede una verifica di sicurezza: completala qui (email o telefono), poi premi Fatto")
                        }
                        isLoginUrl(url) -> {
                            AppLogger.log("LOGIN", "Cookie presenti ma siamo ancora sulla pagina di login: aspetto")
                        }
                        isInstagramHome(url) -> {
                            // FIX v1.1.35: l'unica pagina che chiude da sola.
                            AppLogger.log("LOGIN", "Login completo: home di Instagram raggiunta, chiudo")
                            // v1.1.72: ricavo lo username dalla pagina e lo
                            // salvo nella sessione (marker extra dei check)
                            harvestUsername(view)
                            toast("Login riuscito")
                            view.post { finish() }
                        }
                        else -> {
                            // FIX v1.1.35: qualsiasi altra pagina (es. il
                            // passo "Verifica mail" della challenge) NON e'
                            // una prova di login: si aspetta, chiude solo
                            // Ale col bottone Fatto.
                            AppLogger.log("LOGIN", "Pagina " + url + " non e' la home di Instagram: niente auto-chiusura, aspetto (usa Fatto per chiudere)")
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame) {
                        AppLogger.log("LOGIN", "Errore caricamento pagina: ${error.description}")
                    }
                }

                // I pulsanti "Apri Instagram" puntano allo schema instagram://:
                // bloccali, la pagina resta dov'e' (niente errori niente app)
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val scheme = request.url.scheme ?: return false
                    return !(scheme == "http" || scheme == "https")
                }
            }
            loadUrl("https://www.instagram.com/accounts/login/")
        }

        // FIX v1.1.35: bottone "Ricomincia": butta via i cookie VECCHI (una
        // sessione in challenge appesa avvelena la WebView: e' per questo che
        // prima si chiudeva dicendo "loggato" senza che Ale mettesse la
        // password) e ricarica la pagina di login pulita.
        val restartButton = Button(this).apply {
            text = "Ricomincia"
            setOnClickListener {
                AppLogger.log("LOGIN", "Ricomincia: cancello tutti i cookie e ricarico il login da zero")
                autoRetried.set(false)
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().removeSessionCookies(null)
                CookieManager.getInstance().flush()
                webView.clearCache(true)
                webView.reload()
                toast("Cookie azzerati: pagina di login pulita")
            }
        }

        // FIX v1.1.34: bottone "Fatto" sempre visibile: e' Ale che decide
        // quando chiudere, l'auto-chiusura scatta solo su una pagina normale
        val doneButton = Button(this).apply {
            text = "Fatto"
            setOnClickListener {
                val cookies = CookieManager.getInstance()
                    .getCookie("https://www.instagram.com/").orEmpty()
                if (cookies.contains("sessionid=") && cookies.contains("ds_user_id=")) {
                    InstagramSession.get(applicationContext).saveWebCookies(cookies)
                    harvestUsername(webView)
                    val ancoraInVerifica = webView.url?.let { isChallengeUrl(it) || isLoginUrl(it) } == true
                    if (ancoraInVerifica) {
                        AppLogger.log("LOGIN", "Fatto premuto ma la pagina e' ancora una verifica: sessione salvata, verifica NON completata")
                        toast("Sessione salvata, ma la verifica di Instagram non risulta completata: se i download non vanno, rientra e completala")
                    } else {
                        AppLogger.log("LOGIN", "Fatto premuto: cookie di sessione salvati, chiudo")
                        toast("Login salvato")
                    }
                } else {
                    AppLogger.log("LOGIN", "Fatto premuto senza cookie di sessione: login non completato")
                    toast("Login non completato: nessuna sessione trovata")
                }
                finish()
            }
        }

        val root = FrameLayout(this)
        root.addView(
            webView,
            FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            restartButton,
            FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = 32
                marginStart = 32
            }
        )
        root.addView(
            doneButton,
            FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = 32
                marginEnd = 32
            }
        )
        setContentView(root)

        // Indietro: prima nella cronologia della WebView, poi chiudi
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        )
    }

    /**
     * v1.1.72 (log di Ale 27/12: igUser=n/a nei check, lo username non veniva
     * mai salvato): ricava lo username Instagram dalla home loggata (il link
     * al profilo nella nav e' un /nome/ a segmento singolo) e lo VERIFICA con
     * web_profile_info: il pk del profilo deve essere il ds_user_id dei
     * cookie. Solo se combacia viene salvato: niente username sbagliati.
     */
    private fun harvestUsername(view: WebView) {
        view.evaluateJavascript(
            "(function(){try{var hs=Array.from(document.querySelectorAll('a[href]'))" +
                ".map(function(a){return a.getAttribute('href')||''})" +
                ".filter(function(h){return h.indexOf('/')===0&&h.lastIndexOf('/')===h.length-1&&h.length>3});" +
                "var known=['/explore/','/reels/','/direct/','/accounts/','/stories/','/about/','/legal/','/press/','/developers/','/api/','/web/','/emails/','/session/','/challenge/','/signup/','/graphql/','/directory/','/channels/','/help/','/invites/','/notifications/','/topics/','/p/','/reel/','/tv/','/s/','/share/'];" +
                "for(var i=0;i<hs.length;i++){var h=hs[i];var seg=h.substring(1,h.length-1);" +
                "if(seg.indexOf('/')<0){var ok=true;for(var k=0;k<known.length;k++){if(h.indexOf(known[k])===0){ok=false;break}}" +
                "if(ok&&seg.length>1&&seg.length<31){return seg}}}catch(e){}return ''})()"
        ) { raw ->
            val candidate = raw?.trim()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "null" }
            if (candidate.isNullOrBlank() || !Regex("^[A-Za-z0-9._]{2,30}$").matches(candidate)) {
                AppLogger.log("LOGIN", "Username Instagram non trovato nella pagina (niente di grave, solo un marker in meno)")
                return@evaluateJavascript
            }
            AppLogger.log("LOGIN", "Candidate username dalla pagina: @" + candidate + ", verifico con web_profile_info")
            Thread {
                val verified = verifyUsername(candidate)
                if (verified) {
                    InstagramSession.get(applicationContext).saveUsername(candidate)
                    AppLogger.log("LOGIN", "Username Instagram verificato e salvato: @" + candidate)
                } else {
                    AppLogger.log("LOGIN", "Username @" + candidate + " NON verificato (pk diverso dal ds_user_id): non lo salvo")
                }
            }.start()
        }
    }

    /** Verifica che il pk del profilo candidato sia il ds_user_id dei cookie. */
    private fun verifyUsername(candidate: String): Boolean = runCatching {
        val dsUserId = InstagramSession.get(applicationContext).rawCookies()
            ?.split(";")
            ?.firstOrNull { it.trim().startsWith("ds_user_id=") }
            ?.substringAfter("=")?.trim() ?: return false
        val request = okhttp3.Request.Builder()
            .url("https://www.instagram.com/api/v1/users/web_profile_info/?username=" + candidate)
            .header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
            .header("User-Agent", com.socialgrab.app.net.StealthHttpClient.ua())
            .header("Accept", "*/*")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .header("X-IG-App-ID", com.socialgrab.app.net.StealthHttpClient.IG_APP_ID)
            .header("Referer", "https://www.instagram.com/" + candidate + "/")
            .build()
        InstagramSession.get(applicationContext).client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            AppLogger.log("LOGIN", "web_profile_info @" + candidate + ": HTTP " + response.code + ", " + body.length + " byte")
            if (!response.isSuccessful) return false
            val pk = org.json.JSONObject(body)
                .optJSONObject("data")?.optJSONObject("user")?.optString("pk").orEmpty()
            pk.isNotBlank() && pk != "null" && pk == dsUserId
        }
    }.getOrDefault(false)

    private fun switchUa(level: Int) {
        webView.settings.userAgentString = if (level == 1) uaDesktopChrome else mobileUa
        AppLogger.log("LOGIN", "UA alternativo applicato (livello $level), ricarico la pagina")
        webView.clearCache(true)
        webView.reload()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }
}

/**
 * Toglie dall'UA di sistema i token che gridano "sono una WebView":
 * "; wv" dentro le parentesi della piattaforma, "Version/4.0" e "WebView/x".
 * Il risultato e' un Chrome mobile credibile.
 */
private fun cleanWebViewUa(ua: String): String = ua
    .replace("; wv)", ")")
    .replace("; wv;", ";")
    .replace(Regex("""\s*Version/4\.0"""), "")
    .replace(Regex("""\s*WebView/[^\s;)]+"""), "")
    .replace(Regex("""\s{2,}"""), " ")
    .trim()
