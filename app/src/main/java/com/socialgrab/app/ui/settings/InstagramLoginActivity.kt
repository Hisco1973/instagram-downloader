package com.socialgrab.app.ui.settings

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.net.InstagramSession
import java.util.concurrent.atomic.AtomicBoolean

/**
 * FIX v1.1.15 (login visibile ma NON CLICCABILE): la WebView di login viveva
 * DENTRO Compose (AndroidView) con layer software: sul telefono la pagina si
 * intravedeva ma NESSUN tocco arrivava alla WebView. Questa e' una Activity
 * pura: la WebView e' l'unica view della finestra, niente interop Compose,
 * niente layer software, touch e rendering sono quelli standard del sistema.
 *
 * Logica di prima mantenuta: UA ripulito dai token "wv"/"Version/4.0"
 * (Instagram serve alle WebView una shell degradata), retry automatico con
 * UA desktop se la pagina arriva senza campi input (interstitial "Apri
 * Instagram"), sfondo bianco forzato, cookie di sessione salvati cifrati
 * appena compaiono sessionid + ds_user_id.
 *
 * I link con schema non web (instagram://, il pulsante "Apri Instagram"
 * dell'interstitial) vengono bloccati: la pagina resta caricata invece di
 * morire in errore.
 */
class InstagramLoginActivity : ComponentActivity() {

    private val uaDesktopChrome =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Safari/537.36"

    private var mobileUa: String = ""
    private val autoRetried = AtomicBoolean(false)
    private lateinit var webView: WebView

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
            AppLogger.log("LOGIN", "UA in uso: ${settings.userAgentString}")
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
                    // Diagnostica + retry automatico: se la pagina e' una shell
                    // vuota (0 campi input, tipico dell'interstitial "Apri
                    // Instagram"), riprovo con l'UA desktop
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
                        if (inputs == 0 && !autoRetried.get()) {
                            autoRetried.set(true)
                            AppLogger.log("LOGIN", "Pagina senza campi input: riprovo con UA desktop Chrome")
                            switchUa(1)
                        }
                    }
                    val cookies = CookieManager.getInstance()
                        .getCookie("https://www.instagram.com/").orEmpty()
                    val names = cookies.split(";")
                        .mapNotNull { it.substringBefore("=").trim().takeIf { it.isNotBlank() } }
                    AppLogger.log("LOGIN", "Cookie presenti (nomi): ${names.joinToString(",")}")
                    if (cookies.contains("sessionid=") && cookies.contains("ds_user_id=")) {
                        AppLogger.log("LOGIN", "Login riuscito: trovo sessionid e ds_user_id")
                        InstagramSession.get(applicationContext).saveWebCookies(cookies)
                        view.post { finish() }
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
        setContentView(webView)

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
