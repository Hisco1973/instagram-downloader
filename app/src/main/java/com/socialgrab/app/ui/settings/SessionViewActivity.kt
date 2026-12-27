package com.socialgrab.app.ui.settings

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.Gravity
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import com.socialgrab.app.core.AppLogger

/**
 * v1.1.72 (richiesta di Ale: "voglio un pulsante webview che se clicco sia
 * Instagram che Threads mi apre la pagina cosi' che io posso vedere proprio
 * con gli occhi se e' loggato o no"): browser di controllo a occhio nudo.
 *
 * Apre la home del servizio con i cookie di sessione salvati nelle prefs
 * cifrate (spinti nel CookieManager prima del caricamento, cosi' funziona
 * anche dopo un restore dal backup): se la sessione vale Ale vede il suo
 * feed/profilo, se e' morta vede la pagina di login. ZERO interpretazioni
 * dell'app: guarda lui.
 *
 * NON e' un login: niente raccolta cookie, niente Ricomincia (cancellare i
 * cookie qui ucciderebbe la sessione), niente auto-chiusura. Solo un bottone
 * Chiudi. Gli schema non web (instagram:// e simili) restano bloccati come
 * nel login, e l'UA e' pulito dai token WebView come InstagramLoginActivity.
 */
class SessionViewActivity : ComponentActivity() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_COOKIES = "cookies"
        const val EXTRA_COOKIE_HOST = "cookie_host"
    }

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) {
            finish()
            return
        }
        val cookiesRaw = intent.getStringExtra(EXTRA_COOKIES).orEmpty()
        val cookieHost = intent.getStringExtra(EXTRA_COOKIE_HOST).orEmpty()
        AppLogger.log("SESSIONE", "Verifica a occhio: apro " + url)
        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.userAgentString = cleanUa(settings.userAgentString)
            runCatching {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(
                        androidx.webkit.WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST
                    )
                ) {
                    androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(settings, emptySet<String>())
                }
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            if (cookiesRaw.isNotBlank() && cookieHost.isNotBlank()) {
                val parts = cookiesRaw.split(";").map { it.trim() }.filter { it.contains("=") }
                for (host in listOf("https://" + cookieHost + "/", "https://www." + cookieHost + "/")) {
                    parts.forEach { c -> runCatching { CookieManager.getInstance().setCookie(host, c) } }
                }
                CookieManager.getInstance().flush()
                AppLogger.log("SESSIONE", "Cookie di sessione caricati nella WebView: " + parts.size + " cookie")
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    AppLogger.log("SESSIONE", "Verifica a occhio: pagina caricata " + url)
                }

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val scheme = request.url.scheme ?: return false
                    return !(scheme == "http" || scheme == "https")
                }
            }
            loadUrl(url)
        }

        val closeButton = Button(this).apply {
            text = "Chiudi"
            setOnClickListener { finish() }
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
            closeButton,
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
 * UA pulito dai token che gridano "sono una WebView", identico a quello di
 * InstagramLoginActivity: stessa firma di browser per tutte le WebView.
 */
private fun cleanUa(ua: String): String = ua
    .replace("; wv)", ")")
    .replace("; wv;", ";")
    .replace(Regex("""\s*Version/4\.0"""), "")
    .replace(Regex("""\s*WebView/[^\s;)]+"""), "")
    .replace(Regex("""\s{2,}"""), " ")
    .trim()
