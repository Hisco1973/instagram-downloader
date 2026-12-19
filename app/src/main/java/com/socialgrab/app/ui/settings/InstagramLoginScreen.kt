package com.socialgrab.app.ui.settings

import android.annotation.SuppressLint
import androidx.compose.ui.graphics.Color
import android.os.Build
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.net.InstagramSession
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UA desktop di emergenza: se Instagram continua a servire una shell vuota
 * anche al Chrome mobile ripulito, la pagina desktop e' piu' robusta.
 */
private const val UA_DESKTOP_CHROME =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/124.0.0.0 Safari/537.36"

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

/**
 * Login Instagram con una WebView VERA: l'utente digita le credenziali a
 * mano (2FA e challenge gestiti dalla pagina stessa). Quando compaiono i
 * cookie di sessione (sessionid + ds_user_id), vengono salvati cifrati.
 *
 * Round 1.1.13 (il bug dello schermo nero, terzo tentativo):
 * nei log la pagina CARICAVA davvero (titolo Instagram, 383KB di HTML, JS
 * attivo) ma sullo schermo restava il fondo quasi nero della finestra:
 * la WebView non dipingeva nemmeno il suo sfondo bianco. Tre fix insieme:
 *
 *  1. LAYER_TYPE_SOFTWARE: su alcuni dispositivi la superficie hardware
 *     della WebView dentro Compose non dipinge; il layer software dipinge
 *     sempre (costa un po' di fluidita', ma qui e' una pagina di login).
 *  2. UA RIPULITO dai token "wv"/"Version/4.0"/"WebView/x": Instagram serve
 *     alle WebView una shell degradata. Ora l'UA e' un Chrome mobile
 *     pulito; se la pagina arriva comunque vuota (0 campi input) si riprova
 *     DA SOLI con l'UA desktop, e col pulsante globo si alterna a mano.
 *  3. CACHE SVUOTATA al primo avvio + sfondo bianco forzato via CSS: la
 *     cache delle versioni prima poteva contenere la shell rotta.
 *
 * Diagnostica nel log: dimensioni reali della WebView, numero di campi
 * input e testo della pagina a ogni caricamento (il prossimo log dice
 * esattamente se il problema e' la pagina o il rendering).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstagramLoginScreen(
    session: InstagramSession,
    onSuccess: () -> Unit,
    onBack: () -> Unit
) {
    LaunchedEffect(Unit) {
        AppLogger.log("LOGIN", "Apertura schermata login Instagram (WebView)")
    }
    var progress by remember { mutableStateOf(0) }
    var reloadTick by remember { mutableStateOf(0) }
    var appliedTick by remember { mutableStateOf(0) }
    // 0 = Chrome mobile ripulito, 1 = Chrome desktop
    var uaLevel by remember { mutableStateOf(0) }
    var appliedUa by remember { mutableStateOf(0) }
    var mobileUa by remember { mutableStateOf("") }
    val autoRetried = remember { AtomicBoolean(false) }
    val sizeLogged = remember { AtomicBoolean(false) }

    Column(modifier = Modifier.fillMaxSize().background(Color.White)) {
        TopAppBar(
            title = { Text("Accedi a Instagram") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Indietro")
                }
            },
            actions = {
                IconButton(onClick = { uaLevel = if (uaLevel == 0) 1 else 0 }) {
                    Icon(Icons.Filled.Language, contentDescription = "Alterna UA mobile/desktop")
                }
                IconButton(onClick = { reloadTick++ }) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Ricarica")
                }
            }
        )
        if (progress in 1..99) {
            LinearProgressIndicator(
                progress = { progress / 100f },
                modifier = Modifier.fillMaxWidth()
            )
        }

        AndroidView(
            modifier = Modifier.fillMaxSize().background(Color.White),
            factory = { ctx ->
                WebView(ctx).apply {
                    AppLogger.log(
                        "LOGIN",
                        "WebView creata (UA Chrome ripulito, cache svuotata, layer software)"
                    )
                    setBackgroundColor(android.graphics.Color.WHITE)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    // Niente force dark: la pagina deve restare come la serve Instagram
                    if (Build.VERSION.SDK_INT < 33) {
                        runCatching {
                            @Suppress("DEPRECATION")
                            settings.forceDark = WebSettings.FORCE_DARK_OFF
                        }
                    }
                    // Fix schermo nero: il rendering software dipinge anche dove
                    // la superficie hardware dentro Compose non dipinge
                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    mobileUa = cleanWebViewUa(settings.userAgentString)
                    settings.userAgentString = mobileUa
                    AppLogger.log("LOGIN", "UA in uso: ${settings.userAgentString}")
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    // La cache puo' contenere la shell rotta delle versioni prima
                    clearCache(true)
                    clearFormData()

                    viewTreeObserver.addOnGlobalLayoutListener {
                        if (!sizeLogged.get() && width > 0 && height > 0) {
                            sizeLogged.set(true)
                            AppLogger.log("LOGIN", "Dimensioni WebView: ${width}x${height}")
                        }
                    }

                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                            progress = newProgress
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            AppLogger.log(
                                "LOGIN",
                                "Pagina caricata: $url | WebView ${view.width}x${view.height}"
                            )
                            // Sfondo bianco forzato: se Instagram serve il tema scuro
                            // sopra uno sfondo gia' scuro non si vede nulla
                            view.evaluateJavascript(
                                "(function(){try{document.documentElement.style.backgroundColor='#ffffff';" +
                                    "document.body.style.backgroundColor='#ffffff'}catch(e){}})()"
                            ) { }
                            // Diagnostica + retry automatico: se la pagina e' una shell
                            // vuota (0 campi input), riprovo con l'UA desktop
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
                                    AppLogger.log(
                                        "LOGIN",
                                        "Pagina senza campi input: riprovo con UA desktop Chrome"
                                    )
                                    uaLevel = 1
                                }
                            }
                            val cookies = CookieManager.getInstance()
                                .getCookie("https://www.instagram.com/").orEmpty()
                            val names = cookies.split(";")
                                .mapNotNull { it.substringBefore("=").trim().takeIf { it.isNotBlank() } }
                            AppLogger.log("LOGIN", "Cookie presenti (nomi): ${names.joinToString(",")}")
                            if (cookies.contains("sessionid=") && cookies.contains("ds_user_id=")) {
                                AppLogger.log("LOGIN", "Login riuscito: trovo sessionid e ds_user_id")
                                session.saveWebCookies(cookies)
                                view.post { onSuccess() }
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

                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest
                        ): Boolean = false
                    }
                    loadUrl("https://www.instagram.com/accounts/login/")
                }
            },
            update = { w ->
                if (uaLevel != appliedUa) {
                    appliedUa = uaLevel
                    w.settings.userAgentString =
                        if (uaLevel == 1) UA_DESKTOP_CHROME else mobileUa
                    AppLogger.log(
                        "LOGIN",
                        "UA alternativo applicato (livello $uaLevel), ricarico la pagina"
                    )
                    w.clearCache(true)
                    w.reload()
                }
                if (reloadTick != appliedTick) {
                    appliedTick = reloadTick
                    AppLogger.log("LOGIN", "Ricarico la pagina di login")
                    w.reload()
                }
            }
        )
    }
}
