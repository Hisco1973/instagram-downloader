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
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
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

    companion object {
        private const val KEY_COOKIES = "threads_cookies"

        @Volatile
        private var instance: ThreadsSession? = null

        fun get(context: Context): ThreadsSession =
            instance ?: ThreadsSession(context.applicationContext).also { instance = it }
    }
}
