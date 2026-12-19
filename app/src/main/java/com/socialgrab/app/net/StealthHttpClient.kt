package com.socialgrab.app.net

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * OkHttp client "stealth": User-Agent realistici, header completi,
 * rate limiting per dominio e backoff esponenziale con jitter su 429/403.
 *
 * Cookie jar condiviso CON MATCHING DI DOMINIO (stile browser): i cookie
 * lasciati dalla pagina www.tiktok.com (dominio .tiktok.com) vengono
 * riusati dal download su v16-webapp-prime.tiktok.com, altrimenti il CDN
 * del video risponde 403. Vale anche per instagram.com <-> i.instagram.com.
 * La versione precedente salvava i cookie per HOST ESATTO: non matchavano
 * mai e i cookie finivano nel nulla.
 */
object StealthHttpClient {

    const val UA_CHROME_MOBILE =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.6367.82 Mobile Safari/537.36"
    const val UA_INSTAGRAM_APP =
        "Instagram 275.0.0.27.98 Android/34 (Pixel 8; 1080x2400; google/google; Pixel 8; husky; husky; en_US; 469180139)"
    const val IG_APP_ID = "936619743392459"

    private val random = SecureRandom()

    /**
     * Cookie jar condiviso in memoria: un cookie con dominio tiktok.com
     * viene inviato a tutti gli host *.tiktok.com (come farebbe un browser
     * vero), uno di instagram.com anche a i.instagram.com.
     */
    private val cookieStore = HashMap<String, List<okhttp3.Cookie>>()

    private val sharedCookieJar = object : okhttp3.CookieJar {
        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            synchronized(cookieStore) {
                for (cookie in cookies) {
                    val key = cookie.domain.removePrefix(".")
                    val existing = cookieStore[key].orEmpty()
                    cookieStore[key] = existing.filter { it.name != cookie.name } + cookie
                }
            }
        }

        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> {
            synchronized(cookieStore) {
                val host = url.host
                val now = System.currentTimeMillis()
                return cookieStore.values.flatten()
                    .filter { c ->
                        (host == c.domain || host.endsWith("." + c.domain)) &&
                            (c.expiresAt == 0L || c.expiresAt > now) &&
                            url.encodedPath.startsWith(c.path)
                    }
                    .distinctBy { it.name }
            }
        }
    }

    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .cookieJar(sharedCookieJar)
        .addInterceptor(stealthInterceptor())
        .build()

    private fun stealthInterceptor() = Interceptor { chain ->
        val request = chain.request()
        DomainRateLimiter.get().awaitTurn(request.url.host)
        proceedWithBackoff(chain, request)
    }

    private fun proceedWithBackoff(chain: Interceptor.Chain, request: Request): Response {
        var attempt = 0
        var lastException: IOException? = null
        while (attempt < 3) {
            try {
                val response = chain.proceed(request)
                if ((response.code == 429 || response.code == 403) && attempt < 2) {
                    response.close()
                    val backoff = (2000L shl attempt) + random.nextInt(1000)
                    try {
                        Thread.sleep(backoff)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    attempt++
                    continue
                }
                return response
            } catch (e: IOException) {
                lastException = e
                attempt++
                if (attempt < 3) {
                    try {
                        Thread.sleep(1000L + random.nextInt(1500))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
        }
        throw lastException ?: IOException("Richiesta fallita dopo piu' tentativi")
    }

    fun client(): OkHttpClient = baseClient

    fun newBuilder(): OkHttpClient.Builder = baseClient.newBuilder()
}
