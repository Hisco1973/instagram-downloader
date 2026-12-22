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
            "Chrome/124.0.0.0 Safari/537.36"

    private var mobileUa: String = ""
    private val autoRetried = AtomicBoolean(false)
    private lateinit var webView: WebView

    /** Pagine di verifica di sicurezza: qui il login NON e' finito. */
    private fun isChallengeUrl(url: String): Boolean =
        url.contains("update_risky_contactpoint") ||
            url.contains("challenge_context") ||
            url.contains("/challenge/") ||
            url.contains("/checkpoint/")

    private fun isLoginUrl(url: String): Boolean =
        url.contains("/accounts/login")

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
            AppLogger.log("LOGIN", "UA in uso: " + settings.userAgentString)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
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
                        else -> {
                            AppLogger.log("LOGIN", "Login completo: raggiunta una pagina normale, chiudo")
                            toast("Login riuscito")
                            view.post { finish() }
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

        // FIX v1.1.34: bottone "Fatto" sempre visibile: e' Ale che decide
        // quando chiudere, l'auto-chiusura scatta solo su una pagina normale
        val doneButton = Button(this).apply {
            text = "Fatto"
            setOnClickListener {
                val cookies = CookieManager.getInstance()
                    .getCookie("https://www.instagram.com/").orEmpty()
                if (cookies.contains("sessionid=") && cookies.contains("ds_user_id=")) {
                    InstagramSession.get(applicationContext).saveWebCookies(cookies)
                    AppLogger.log("LOGIN", "Fatto premuto: cookie di sessione salvati, chiudo")
                    toast("Login salvato")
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
