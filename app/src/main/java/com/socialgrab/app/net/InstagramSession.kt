package com.socialgrab.app.net

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Sessione Instagram persistente: i cookie di sessione sono salvati in
 * EncryptedSharedPreferences (mai in chiaro) e riusati per ogni richiesta.
 * Il login viene fatto una sola volta; il refresh dei cookie e' silenzioso.
 */
class InstagramSession(context: Context) {

    private val appContext = context.applicationContext

    private val prefs by lazy {
        // v1.1.71 (richiesta di Ale: "perche' tra un aggiornamento e l'altro
        // la sessione si perde?"): se il Keystore invalida la chiave master
        // (capita su alcune ROM proprio dopo un aggiornamento), le prefs
        // cifrate diventano illeggibili e OGNI accesso alla sessione
        // crashava. Ora si ricreano vuote: il login va rifatto, ma l'app
        // non si pianta mai sulla sessione.
        runCatching { createEncryptedPrefs() }.getOrElse {
            com.socialgrab.app.core.AppLogger.log(
                "SESSIONE",
                "Prefs cifrate illeggibili (keystore invalidato?), le ricreo: " + (it.message ?: it.javaClass.simpleName)
            )
            runCatching { appContext.deleteSharedPreferences("instagram_session") }
            runCatching { createEncryptedPrefs() }.getOrThrow()
        }
    }

    private fun createEncryptedPrefs(): android.content.SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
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

    /**
     * v1.1.71 (richiesta di Ale): controllo VERO lato server, non solo
     * "i cookie esistono". Chiede il vassoio reels_media del PROPRIO account
     * (lo stesso metodo collaudato delle storie): se Instagram risponde
     * require_login, la sessione e' rifiutata dal server anche se i cookie
     * sono ancora nel telefono.
     */
    suspend fun checkAlive(): SessionCheck = withContext(Dispatchers.IO) {
        if (!isLoggedIn()) {
            return@withContext SessionCheck.Dead("Nessun cookie di sessione salvato: serve il login.")
        }
        val userId = rawCookies()
            ?.split(";")
            ?.firstOrNull { it.trim().startsWith("ds_user_id=") }
            ?.substringAfter("=")?.trim()
        if (userId.isNullOrBlank()) {
            return@withContext SessionCheck.Dead("Cookie ds_user_id assente: sessione incompleta, rifai il login.")
        }
        if (DomainRateLimiter.get().isPaused("instagram.com")) {
            return@withContext SessionCheck.Unknown("Instagram e' in pausa anti rate limit (troppi tentativi di recente): riprova tra poco.")
        }
        DomainRateLimiter.get().awaitTurn("instagram.com")
        val request = okhttp3.Request.Builder()
            .url("https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=" + userId)
            .header("User-Agent", StealthHttpClient.ua())
            .header("Accept", "*/*")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
            .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
            .header("X-ASBD-ID", "359341")
            .header("X-IG-WWW-Claim", "0")
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                com.socialgrab.app.core.AppLogger.log(
                    "SESSIONE",
                    "checkAlive IG: HTTP " + response.code + ", " + body.length + " byte, body=" + body.take(300)
                )
                val lower = body.lowercase()
                when {
                    lower.contains("require_login") || lower.contains("session_expired") ->
                        SessionCheck.Dead("Instagram RIFIUTA la sessione (scaduta o invalidata): rifai il login.")
                    lower.contains("attendi qualche minuto") || lower.contains("please wait") ->
                        SessionCheck.Unknown("Instagram sta rallentando le richieste (rate limit): non riesco a verificare ora, riprova tra poco.")
                    response.code == 401 || response.code == 403 ->
                        SessionCheck.Dead("Instagram risponde HTTP " + response.code + ": sessione rifiutata, rifai il login.")
                    response.isSuccessful && body.trimStart().startsWith("{") ->
                        SessionCheck.Alive("Instagram riconosce la sessione: sei loggato a tutti gli effetti.")
                    else ->
                        SessionCheck.Unknown("Risposta inattesa (HTTP " + response.code + "): non riesco a verificare ora.")
                }
            }
        } catch (e: Exception) {
            com.socialgrab.app.core.AppLogger.log("SESSIONE", "checkAlive IG errore: " + (e.message ?: e.javaClass.simpleName))
            SessionCheck.Unknown("Errore di rete (" + (e.message ?: e.javaClass.simpleName) + "): non riesco a verificare ora.")
        }
    }

    companion object {
        private const val KEY_COOKIES = "ig_cookies"
        private const val KEY_USERNAME = "ig_username"

        @Volatile
        private var instance: InstagramSession? = null

        fun get(context: Context): InstagramSession =
            instance ?: InstagramSession(context.applicationContext).also { instance = it }
    }
}
