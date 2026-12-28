package com.socialgrab.app.extract

import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentRepository
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.delay
import okhttp3.Request

/**
 * v1.1.73 (richiesta di Ale: "prima scarichi tutto, DOPO controlli se hai
 * messo come nome profilo... e scatta un ulteriore giro per recuperare il
 * nome profilo, almeno nel frattempo i file sono in tasca"): recupero del
 * nome dell'account QUANDO I FILE SONO GIA' SALVATI, per i post dove
 * l'estrattore non l'ha trovato.
 */
object AuthorRecovery {

    private const val UA_GOOGLEBOT =
        "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

    private fun log(msg: String) = AppLogger.log("AUTORE", msg)

    /**
     * Recupera il nome dell'account dal link del post. Instagram: pagina
     * embed + pagina del post come Googlebot. Threads: lo username e'
     * nel link stesso (/@nome/). Ritorna null se non si trova niente (e
     * il post resta esattamente come prima).
     */
    suspend fun recoverAuthor(context: android.content.Context, url: String): String? {
        if (url.isBlank()) return null
        // Threads: il nome e' nel link (/@nome/)
        val thUser = Regex("""/@([A-Za-z0-9._]{2,30})(?:/|$)""").find(url)?.groupValues?.get(1)
        if (url.contains("threads.")) {
            return thUser
        }
        // Instagram: serve il codice del post
        val shortcode = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""").find(url)?.groupValues?.get(1)
            ?: return thUser
        val session = InstagramSession.get(context)
        // 1) pagina embed (anonima, leggera, quasi sempre ha l'autore)
        val embedUrl = if (url.contains("/reel")) {
            "https://www.instagram.com/reel/$shortcode/embed/captioned/"
        } else {
            "https://www.instagram.com/p/$shortcode/embed/captioned/"
        }
        runCatching {
            val request = Request.Builder()
                .url(embedUrl)
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .header("Referer", "https://www.instagram.com/")
                .build()
            session.client.newCall(request).execute().use { response ->
                val html = response.body?.string().orEmpty()
                log("embed $shortcode: HTTP ${response.code}, ${html.length} byte")
                findUsernameIn(html)?.let { return it }
            }
        }
        // 2) pagina del post come Googlebot
        runCatching {
            val request = Request.Builder()
                .url("https://www.instagram.com/p/$shortcode/")
                .header("User-Agent", UA_GOOGLEBOT)
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .build()
            session.client.newCall(request).execute().use { response ->
                val html = response.body?.string().orEmpty()
                log("googlebot $shortcode: HTTP ${response.code}, ${html.length} byte")
                findUsernameIn(html)?.let { return it }
            }
        }
        return null
    }

    /** Cerca il nome dell'autore nell'HTML, dalla regex piu' precisa in giu'. */
    private fun findUsernameIn(html: String): String? {
        if (html.isBlank()) return null
        Regex(""""owner":\{"username":"([^"]+)"""").find(html)?.groupValues?.get(1)?.let { return it }
        Regex(""""user":\{"username":"([^"]+)"""").find(html)?.groupValues?.get(1)?.let { return it }
        Regex(""""username":"([A-Za-z0-9._]{2,30})"""").find(html)?.groupValues?.get(1)?.let { return it }
        return null
    }

    /**
     * v1.1.73: ripara i post VECCHI col nome account mancante, una volta
     * sola (flag "author_backfill_done" nelle impostazioni). Un post alla
     * volta con 1,2 secondi di pace tra le richieste: i file non si toccano,
     * si aggiunge solo il nome al record.
     */
    suspend fun backfill(context: android.content.Context) {
        val app = context.applicationContext
        val repo = ContentRepository(app)
        val tutti = runCatching { repo.getAllOnce() }.getOrNull() ?: return
        val daRiparare = tutti.filter {
            it.author.isBlank() && it.status == ContentStatus.SAVED_LOCALLY
        }
        if (daRiparare.isEmpty()) {
            log("Nessun post col nome mancante: niente da riparare")
            return
        }
        log("Da riparare: " + daRiparare.size + " post senza nome account")
        var riparati = 0
        for (post in daRiparare) {
            val nome = runCatching { recoverAuthor(app, post.originalUrl) }.getOrNull()
            if (!nome.isNullOrBlank()) {
                runCatching { repo.updateAuthor(post.id, nome.trim()) }
                riparati++
                log("Riparato #${post.id}: $nome")
            } else {
                log("Nome non trovato per #" + post.id + " (lascio com'e')")
            }
            delay(1200)
        }
        log("Riparazione nomi finita: $riparati su " + daRiparare.size)
    }
}
