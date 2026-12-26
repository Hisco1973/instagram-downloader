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
import com.socialgrab.app.net.ThreadsSession

/**
 * v1.1.35 (richiesta di Ale): login THREADS separato da quello Instagram.
 * L'account e' lo stesso, ma i cookie di sessione vivono sul dominio
 * threads.net: per questo hanno una loro Activity e una loro scorta cifrata
 * (ThreadsSession). Serve per scaricare i post Threads che da anonimi non
 * idratano i media.
 *
 * Stessa disciplina del login Instagram v1.1.35:
 * - auto-chiusura SOLO sulla home di threads.net (whitelist rigorosa):
 *   cookie vecchi nel jar NON sono una prova di login;
 * - le pagine di verifica (challenge, verifica email, two factor) non si
 *   chiudono da sole: Ale le completa;
 * - bottone "Ricomincia": azzera i cookie e ricarica il login pulito;
 * - bottone "Fatto": chiude Ale, e dice la verita' se la verifica e'
 *   ancora appesa.
 */
class ThreadsLoginActivity : ComponentActivity() {

    private var mobileUa: String = ""
    private lateinit var webView: WebView

    /** Pagine di verifica Meta: qui il login NON e' finito. */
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
        url.contains("/login") || url.contains("/accounts/login")

    /**
     * L'unica pagina che chiude il login da sola: la home di Threads con
     * cookie di sessione presenti. Tutto il resto aspetta.
     */
    private fun isThreadsHome(url: String): Boolean {
        val host = runCatching { android.net.Uri.parse(url).host }.getOrNull() ?: return false
        val path = runCatching { android.net.Uri.parse(url).path }.getOrNull() ?: ""
        // v1.1.69: la home di Threads e' threads.com (Meta ci ha spostato
        // il sito ad aprile 2025); il .net resta per sicurezza
        return (host == "threads.com" || host == "www.threads.com" ||
            host == "threads.net" || host == "www.threads.net") &&
            (path.isNullOrEmpty() || path == "/")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    /**
     * v1.1.69: Meta ha spostato Threads su threads.com (aprile 2025) e
     * threads.net rimbalza li': la sessione vive sul dominio .com. Si
     * leggono i cookie di ENTRAMBI i domini e si fondono (il .net resta
     * come rete di sicurezza per i cookie legacy).
     */
    private fun threadsCookies(): String {
        val cm = CookieManager.getInstance()
        val com = runCatching { cm.getCookie("https://www.threads.com/") }.getOrNull().orEmpty()
        val net = runCatching { cm.getCookie("https://www.threads.net/") }.getOrNull().orEmpty()
        return if (com.isBlank()) net else com + ";" + net
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.log("LOGIN THREADS", "Apertura login Threads in Activity dedicata")
        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            mobileUa = cleanWebViewUa(settings.userAgentString)
            settings.userAgentString = mobileUa
            // v1.1.68 (audit Threads, voluto da Ale): spegne l'header
            // X-Requested-With: <package> che la WebView attacca a OGNI
            // richiesta: threads.net e' Meta come Instagram, stessa
            // firma da app da spegnere anche qui
            runCatching {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(
                        androidx.webkit.WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST
                    )
                ) {
                    androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet<String>())
                }
            }
            AppLogger.log("LOGIN THREADS", "UA in uso: " + settings.userAgentString)
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            val stale = threadsCookies()
            if (stale.contains("sessionid=")) {
                AppLogger.log("LOGIN THREADS", "Sessione precedente trovata nella WebView: usa Ricomincia per pulire")
            }
            clearCache(true)
            clearFormData()

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    AppLogger.log("LOGIN THREADS", "Pagina caricata: " + url)
                    view.evaluateJavascript(
                        "(function(){try{document.documentElement.style.backgroundColor='#ffffff';" +
                            "document.body.style.backgroundColor='#ffffff'}catch(e){}})()"
                    ) { }
                    val cookies = threadsCookies()
                    val names = cookies.split(";")
                        .mapNotNull { it.substringBefore("=").trim().takeIf { it.isNotBlank() } }
                    AppLogger.log("LOGIN THREADS", "Cookie presenti (nomi): " + names.joinToString(","))
                    val hasSession = cookies.contains("sessionid=")
                    if (!hasSession) return
                    ThreadsSession.get(applicationContext).saveWebCookies(cookies)
                    when {
                        isChallengeUrl(url) -> {
                            AppLogger.log("LOGIN THREADS", "Verifica di sicurezza rilevata (" + url + "): NON chiudo, aspetto che Ale la completi")
                            toast("Meta chiede una verifica di sicurezza: completala qui, poi premi Fatto")
                        }
                        isLoginUrl(url) -> {
                            AppLogger.log("LOGIN THREADS", "Cookie presenti ma siamo ancora sul login: aspetto")
                        }
                        isThreadsHome(url) -> {
                            AppLogger.log("LOGIN THREADS", "Login completo: home di Threads raggiunta, chiudo")
                            toast("Login Threads riuscito")
                            view.post { finish() }
                        }
                        else -> {
                            AppLogger.log("LOGIN THREADS", "Pagina " + url + " non e' la home: niente auto-chiusura, aspetto (usa Fatto per chiudere)")
                        }
                    }
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame) {
                        AppLogger.log("LOGIN THREADS", "Errore caricamento pagina: " + error.description)
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val scheme = request.url.scheme ?: return false
                    return !(scheme == "http" || scheme == "https")
                }
            }
            // v1.1.69: si parte dal dominio UFFICIALE (threads.com):
            // threads.net redirecta qui da aprile 2025
            loadUrl("https://www.threads.com/login")
        }

        val restartButton = Button(this).apply {
            text = "Ricomincia"
            setOnClickListener {
                AppLogger.log("LOGIN THREADS", "Ricomincia: cancello tutti i cookie e ricarico il login da zero")
                CookieManager.getInstance().removeAllCookies(null)
                CookieManager.getInstance().removeSessionCookies(null)
                CookieManager.getInstance().flush()
                webView.clearCache(true)
                webView.reload()
                toast("Cookie azzerati: pagina di login pulita")
            }
        }

        val doneButton = Button(this).apply {
            text = "Fatto"
            setOnClickListener {
                val cookies = threadsCookies()
                if (cookies.contains("sessionid=")) {
                    ThreadsSession.get(applicationContext).saveWebCookies(cookies)
                    val ancoraInVerifica = webView.url?.let { isChallengeUrl(it) || isLoginUrl(it) } == true
                    if (ancoraInVerifica) {
                        AppLogger.log("LOGIN THREADS", "Fatto premuto ma la pagina e' ancora una verifica: sessione salvata, verifica NON completata")
                        toast("Sessione salvata, ma la verifica non risulta completata")
                    } else {
                        AppLogger.log("LOGIN THREADS", "Fatto premuto: cookie di sessione salvati, chiudo")
                        toast("Login Threads salvato")
                    }
                } else {
                    AppLogger.log("LOGIN THREADS", "Fatto premuto senza cookie di sessione: login non completato")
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

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }
}

/**
 * Toglie dall'UA di sistema i token che gridano "sono una WebView".
 */
private fun cleanWebViewUa(ua: String): String = ua
    .replace("; wv)", ")")
    .replace("; wv;", ";")
    .replace(Regex("""\s*Version/4\.0"""), "")
    .replace(Regex("""\s*WebView/[^\s;)]+"""), "")
    .replace(Regex("""\s{2,}"""), " ")
    .trim()
