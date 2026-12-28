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
     * v1.1.72: salva lo username Instagram (il login lo ricava dalla pagina
     * e lo verifica col pk): marker extra nei check sessione e "accesso
     * effettuato come X" nelle Impostazioni.
     */
    fun saveUsername(value: String) {
        prefs.edit().putString(KEY_USERNAME, value).apply()
    }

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
     * v1.1.72 (log di Ale del 27/12: reels_media risponde HTTP 500 SEMPRE,
     * loggato o sloggato che sia: endpoint inutilizzabile per il check):
     * controllo VERO rifatto con lo STESSO metodo del check Threads, che il
     * log ha dimostrato dire la verita': si apre la home di Instagram con i
     * cookie di sessione e si guarda se il server serve la pagina da LOGGATO
     * (dati del viewer nel bootstrap) o rimbalza sulla pagina di login.
     */
    suspend fun checkAlive(): SessionCheck = withContext(Dispatchers.IO) {
        if (!isLoggedIn()) {
            return@withContext SessionCheck.Dead("Nessun cookie di sessione salvato: serve il login.")
        }
        if (DomainRateLimiter.get().isPaused("instagram.com")) {
            return@withContext SessionCheck.Unknown("Instagram e' in pausa anti rate limit (troppi tentativi di recente): riprova tra poco.")
        }
        DomainRateLimiter.get().awaitTurn("instagram.com")
        val igUsername = runCatching { username() }.getOrNull()
        val request = okhttp3.Request.Builder()
            .url("https://www.instagram.com/")
            .header("User-Agent", StealthHttpClient.ua())
            .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val finalUrl = response.request.url.toString()
                val lower = body.lowercase()
                val mViewerId = body.contains("\u0022viewerId\u0022:")
                val mViewer = body.contains("\u0022viewer\u0022:{")
                val mLogged1 = body.contains("\u0022isLoggedIn\u0022:true")
                val mLogged2 = body.contains("\u0022is_logged_in\u0022:true")
                val mIgUser = !igUsername.isNullOrBlank() && body.contains(igUsername)
                val alive = mViewerId || mViewer || mLogged1 || mLogged2 || mIgUser
                val loginWall = finalUrl.contains("/accounts/login") || finalUrl.contains("/login") ||
                    lower.contains("loginandsignuppage") || lower.contains("logintwofactor")
                com.socialgrab.app.core.AppLogger.log(
                    "SESSIONE",
                    "checkAlive IG: HTTP " + response.code + ", " + body.length + " byte, urlFinale=" + finalUrl.take(80) +
                        ", viewer=" + alive + ", loginWall=" + loginWall + ", igUser=" + (igUsername ?: "n/a")
                )
                when {
                    lower.contains("attendi qualche minuto") || lower.contains("please wait") ->
                        SessionCheck.Unknown("Instagram sta rallentando le richieste (rate limit): non riesco a verificare ora, riprova tra poco.")
                    response.code == 429 ->
                        SessionCheck.Unknown("Instagram risponde 429 (rate limit): non riesco a verificare ora, riprova tra poco.")
                    !response.isSuccessful ->
                        SessionCheck.Unknown("Instagram risponde HTTP " + response.code + ": non riesco a verificare ora.")
                    alive ->
                        SessionCheck.Alive("Instagram riconosce la sessione: sei loggato a tutti gli effetti.")
                    loginWall ->
                        SessionCheck.Dead("Instagram rimbalza sulla pagina di login: la sessione non vale piu', rifai il login.")
                    else -> {
                        // v1.1.73 (log di Ale del 27/12 16:16): la home IG serve
                        // HTTP 200 SENZA i marker del viewer e SENZA il muro di
                        // login anche da loggato: i marker non stanno nell'HTML
                        // iniziale della home di Instagram. Il vero segnale di
                        // sessione morta e' il redirect/muro di login (che gli
                        // anonimi ricevono sempre): 200 senza muro = VIVA.
                        com.socialgrab.app.core.AppLogger.log(
                            "SESSIONE",
                            "checkAlive IG: HTTP 200 senza viewer e senza muro di login: sessione VIVA"
                        )
                        SessionCheck.Alive("La home risponde senza muro di login: la sessione vale.")
                    }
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
