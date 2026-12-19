package com.socialgrab.app.ui.settings

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.net.StealthHttpClient

/**
 * Login Instagram con una WebView VERA: l'utente digita le credenziali a
 * mano (2FA e challenge gestiti dalla pagina stessa). Per Instagram e' un
 * login da browser Chrome normale fatto da un umano: nessun POST da
 * script, rischio di flag al minimo. Quando compaiono i cookie di
 * sessione (sessionid + ds_user_id), vengono salvati cifrati.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstagramLoginScreen(
    session: InstagramSession,
    onSuccess: () -> Unit,
    onBack: () -> Unit
) {
    AppLogger.log("LOGIN", "Apertura schermata login Instagram (WebView)")
    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Accedi a Instagram") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Indietro")
                }
            }
        )
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                WebView(context).apply {
                    AppLogger.log("LOGIN", "WebView creata, carico accounts/login/")
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = StealthHttpClient.UA_CHROME_MOBILE
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            AppLogger.log("LOGIN", "Pagina caricata: $url")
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

                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest
                        ): Boolean = false
                    }
                    loadUrl("https://www.instagram.com/accounts/login/")
                }
            }
        )
    }
}
