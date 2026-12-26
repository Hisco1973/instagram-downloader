package com.socialgrab.app.net

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

/**
 * Sessione Instagram persistente: i cookie di sessione sono salvati in
 * EncryptedSharedPreferences (mai in chiaro) e riusati per ogni richiesta.
 * Il login viene fatto una sola volta; il refresh dei cookie e' silenzioso.
 */
class InstagramSession(context: Context) {

    private val appContext = context.applicationContext

    private val prefs by lazy {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            "instagram_session",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private val cookieJar = object : CookieJar {
        private val store = ConcurrentHashMap<String, List<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val host = url.host.removePrefix("www.")
            val merged = (store[host].orEmpty().filter { old ->
                cookies.none { it.name == old.name }
            } + cookies)
            store[host] = merged
            persist(host, merged)
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val host = url.host.removePrefix("www.")
            return store.getOrPut(host) { restore(host) }
        }

        private fun persist(host: String, cookies: List<Cookie>) {
            if (host != "instagram.com") return
            val joined = cookies.joinToString(";") { "${it.name}=${it.value}" }
            prefs.edit().putString(KEY_COOKIES, joined).apply()
        }

        private fun restore(host: String): List<Cookie> {
            if (host != "instagram.com") return emptyList()
            val raw = prefs.getString(KEY_COOKIES, null) ?: return emptyList()
            return raw.split(";").filter { it.contains("=") }.mapNotNull { part ->
                val idx = part.indexOf('=')
                runCatching {
                    Cookie.Builder()
                        .name(part.substring(0, idx).trim())
                        .value(part.substring(idx + 1))
                        .domain("instagram.com")
                        .path("/")
                        .build()
                }.getOrNull()
            }
        }
    }

    val client: OkHttpClient by lazy {
        StealthHttpClient.newBuilder()
            .cookieJar(cookieJar)
            .build()
    }

    fun isLoggedIn(): Boolean {
        val raw = prefs.getString(KEY_COOKIES, null) ?: return false
        return raw.contains("ds_user_id=") && raw.contains("sessionid=")
    }

    fun username(): String? = prefs.getString(KEY_USERNAME, null)

    /**
     * Importa i cookie scritti dalla WebView del login (l'utente si e'
     * autenticato a mano in un browser vero). Formato "nome=valore; ...",
     * uguale a quello gia' salvato da login ajax.
     */
    fun saveWebCookies(raw: String) {
        prefs.edit().putString(KEY_COOKIES, raw).apply()
        com.socialgrab.app.core.AppLogger.log(
            "SESSIONE",
            "Cookie importati dalla WebView: " + raw.split(";").mapNotNull { it.substringBefore("=").trim().takeIf { it.isNotBlank() } }.joinToString(",")
        )
    }

    /**
     * v1.1.35 (backup): cookie grezzi per l'export del backup e ripristino
     * completo (sessione + username) quando si importa un backup.
     */
    fun rawCookies(): String? = prefs.getString(KEY_COOKIES, null)

    fun restore(cookies: String, savedUsername: String?) {
        prefs.edit().putString(KEY_COOKIES, cookies).apply()
        if (savedUsername != null) prefs.edit().putString(KEY_USERNAME, savedUsername).apply()
    }

    fun logout() {
        prefs.edit().remove(KEY_COOKIES).remove(KEY_USERNAME).apply()
    }

    // v1.1.69 (audit): il login programmatico username/password e' STATO
    // CANCELLATO: non aveva nessun chiamante (il login vero e' quello manuale
    // nella WebView di InstagramLoginActivity) e il suo formato
    // enc_password "#PWD_INSTAGRAM_BROWSER:10" non e' quello di un browser
    // vero (il 10 reale e' AES-GCM): una bomba inattiva, meglio via.

    companion object {
        private const val KEY_COOKIES = "ig_cookies"
        private const val KEY_USERNAME = "ig_username"

        @Volatile
        private var instance: InstagramSession? = null

        fun get(context: Context): InstagramSession =
            instance ?: InstagramSession(context.applicationContext).also { instance = it }
    }
}
