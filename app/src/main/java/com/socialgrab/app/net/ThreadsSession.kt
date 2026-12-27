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
 * v1.1.35 (richiesta di Ale): sessione THREADS persistente. L'account e'
 * quello Instagram ("Accedi con Instagram") ma i cookie di sessione vivono
 * sul dominio di Threads: per questo hanno una scorta cifrata separata,
 * gemella di quella Instagram. Serve per ritentare i post Threads che da
 * anonimi non idratano i media.
 *
 * v1.1.69: Meta ha spostato Threads su threads.com (aprile 2025) e
 * threads.net rimbalza li' con un redirect: la sessione vive sul .com.
 * Ogni host Threads (.com o .net, con o senza www) viene normalizzato a
 * "threads.com": i cookie salvati dal login sul .com partono con tutte
 * le richieste Threads, comprese quelle al .net (che redirecta comunque).
 */
class ThreadsSession(context: Context) {

    private val appContext = context.applicationContext

    private val prefs by lazy {
        // v1.1.71: come per Instagram, se il Keystore invalida la chiave
        // master le prefs cifrate diventano illeggibili: si ricreano vuote
        // invece di crashare a ogni accesso alla sessione.
        runCatching { createEncryptedPrefs() }.getOrElse {
            com.socialgrab.app.core.AppLogger.log(
                "SESSIONE",
                "Prefs cifrate Threads illeggibili (keystore invalidato?), le ricreo: " + (it.message ?: it.javaClass.simpleName)
            )
            runCatching { appContext.deleteSharedPreferences("threads_session") }
            runCatching { createEncryptedPrefs() }.getOrThrow()
        }
    }

    private fun createEncryptedPrefs(): android.content.SharedPreferences {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            appContext,
            "threads_session",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private val cookieJar = object : CookieJar {
        private val store = ConcurrentHashMap<String, List<Cookie>>()

        private fun normalizeHost(host: String): String? =
            when (host.removePrefix("www.")) {
                "threads.com", "threads.net" -> "threads.com"
                else -> null
            }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val host = normalizeHost(url.host) ?: return
            val merged = (store[host].orEmpty().filter { old ->
                cookies.none { it.name == old.name }
            } + cookies)
            store[host] = merged
            persist(host, merged)
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val host = normalizeHost(url.host) ?: return emptyList()
            return store.getOrPut(host) { restore(host) }
        }

        private fun persist(host: String, cookies: List<Cookie>) {
            if (host != "threads.com") return
            val joined = cookies.joinToString(";") { it.name + "=" + it.value }
            prefs.edit().putString(KEY_COOKIES, joined).apply()
        }

        private fun restore(host: String): List<Cookie> {
            if (host != "threads.com") return emptyList()
            val raw = prefs.getString(KEY_COOKIES, null) ?: return emptyList()
            return raw.split(";").filter { it.contains("=") }.mapNotNull { part ->
                val idx = part.indexOf('=')
                runCatching {
                    Cookie.Builder()
                        .name(part.substring(0, idx).trim())
                        .value(part.substring(idx + 1))
                        .domain("threads.com")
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
        return raw.contains("sessionid=")
    }

    /** v1.1.35 (backup): cookie grezzi per l'export del backup. */
    fun rawCookies(): String? = prefs.getString(KEY_COOKIES, null)

    /**
     * Importa i cookie scritti dalla WebView del login (l'utente si e'
     * autenticato a mano in un browser vero, di solito con "Accedi con
     * Instagram"). Formato "nome=valore; ...".
     */
    fun saveWebCookies(raw: String) {
        prefs.edit().putString(KEY_COOKIES, raw).apply()
        com.socialgrab.app.core.AppLogger.log(
            "SESSIONE THREADS",
            "Cookie importati dalla WebView: " + raw.split(";").mapNotNull { it.substringBefore("=").trim().takeIf { it.isNotBlank() } }.joinToString(",")
        )
    }

    fun logout() {
        prefs.edit().remove(KEY_COOKIES).apply()
    }

    /**
     * v1.1.71 (richiesta di Ale): controllo VERO lato server anche per
     * Threads: apre la home di threads.com con i cookie di sessione e
     * guarda se il server serve la pagina da LOGGATO (i dati del viewer
     * nel bootstrap) o da ANONIMO: nel secondo caso la sessione non vale
     * piu' anche se i cookie sono ancora nel telefono.
     */
    suspend fun checkAlive(): SessionCheck = withContext(Dispatchers.IO) {
        if (!isLoggedIn()) {
            return@withContext SessionCheck.Dead("Nessun cookie di sessione salvato: serve il login.")
        }
        if (DomainRateLimiter.get().isPaused("threads.com")) {
            return@withContext SessionCheck.Unknown("Threads e' in pausa anti rate limit: riprova tra poco.")
        }
        DomainRateLimiter.get().awaitTurn("threads.com")
        val igUsername = runCatching { InstagramSession.get(appContext).username() }.getOrNull()
        val request = okhttp3.Request.Builder()
            .url("https://www.threads.com/")
            .header("User-Agent", StealthHttpClient.ua())
            .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val mViewer = body.contains("\u0022viewer\u0022:{")
                val mUserId = body.contains("\u0022userID\u0022:\u0022")
                val mLogged1 = body.contains("\u0022isLoggedIn\u0022:true")
                val mLogged2 = body.contains("\u0022is_logged_in\u0022:true")
                val mIgUser = !igUsername.isNullOrBlank() && body.contains(igUsername)
                val alive = mViewer || mUserId || mLogged1 || mLogged2 || mIgUser
                com.socialgrab.app.core.AppLogger.log(
                    "SESSIONE",
                    "checkAlive Threads: HTTP " + response.code + ", " + body.length + " byte, viewer=" + alive +
                        " (marker: " + (if (mViewer) "viewer," else "") + (if (mUserId) "userID," else "") +
                        (if (mLogged1) "isLoggedIn," else "") + (if (mLogged2) "is_logged_in," else "") +
                        (if (mIgUser) "igUser" else "") + "), igUser=" + (igUsername ?: "n/a")
                )
                when {
                    response.isSuccessful && alive ->
                        SessionCheck.Alive("Threads riconosce la sessione: sei loggato a tutti gli effetti.")
                    response.isSuccessful ->
                        SessionCheck.Dead("Threads serve la pagina da ANONIMO: la sessione non vale piu', rifai il login.")
                    else ->
                        SessionCheck.Unknown("Threads risponde HTTP " + response.code + ": non riesco a verificare ora.")
                }
            }
        } catch (e: Exception) {
            com.socialgrab.app.core.AppLogger.log("SESSIONE", "checkAlive Threads errore: " + (e.message ?: e.javaClass.simpleName))
            SessionCheck.Unknown("Errore di rete (" + (e.message ?: e.javaClass.simpleName) + "): non riesco a verificare ora.")
        }
    }

    companion object {
        private const val KEY_COOKIES = "threads_cookies"

        @Volatile
        private var instance: ThreadsSession? = null

        fun get(context: Context): ThreadsSession =
            instance ?: ThreadsSession(context.applicationContext).also { instance = it }
    }
}
