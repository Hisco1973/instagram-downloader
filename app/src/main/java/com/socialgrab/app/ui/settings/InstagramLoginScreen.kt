package com.socialgrab.app.ui.settings

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.net.InstagramSession

/**
 * Login Instagram con una WebView VERA: l'utente digita le credenziali a
 * mano (2FA e challenge gestiti dalla pagina stessa). Per Instagram e' un
 * login da browser normale fatto da un umano: nessun POST da script,
 * rischio di flag al minimo. Quando compaiono i cookie di sessione
 * (sessionid + ds_user_id), vengono salvati cifrati.
 *
 * Correzioni rispetto alla versione con schermo nero:
 * - NIENTE User-Agent custom: il WebView di sistema si presenta per quello
 *   che e' (Chrome reale); l'UA "Chrome/124" finto di prima prendeva pagine
 *   che non renderizzavano.
 * - WebChromeClient con barra di caricamento: mai piu' schermo cieco.
 * - Log di TITOLO e DIMENSIONE della pagina a ogni caricamento: il prossimo
 *   log dice esattamente cosa stava vedendo la WebView.
 * - Sfondo bianco e pulsante Ricarica.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstagramLoginScreen(
    session: InstagramSession,
    onSuccess: () -> Unit,
    onBack: () -> Unit
) {
    AppLogger.log("LOGIN", "Apertura schermata login Instagram (WebView)")
    var progress by remember { mutableStateOf(0) }
    var reloadTick by remember { mutableStateOf(0) }
    var appliedTick by remember { mutableStateOf(0) }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Accedi a Instagram") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Indietro")
                }
            },
            actions = {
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
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    AppLogger.log("LOGIN", "WebView creata, carico accounts/login/ (UA predefinito di sistema)")
                    setBackgroundColor(0xFFFFFFFF.toInt())
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView, newProgress: Int) {
                            progress = newProgress
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            view.evaluateJavascript(
                                "(function(){return document.title+'|'+document.documentElement.outerHTML.length})()"
                            ) { raw ->
                                val decoded = if (raw.isNullOrBlank() || raw == "null") "?" else {
                                    runCatching {
                                        org.json.JSONObject("{\"r\":$raw}").optString("r")
                                    }.getOrDefault(raw)
                                }
                                AppLogger.log("LOGIN", "Pagina caricata: $url | titolo/dimensione: $decoded")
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
                if (reloadTick != appliedTick) {
                    appliedTick = reloadTick
                    AppLogger.log("LOGIN", "Ricarico la pagina di login")
                    w.reload()
                }
            }
        )
    }
}
