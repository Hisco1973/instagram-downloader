package com.socialgrab.app.extract

import android.content.Context
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentType

/**
 * FIX v1.1.32 (richiesta di Ale): fallback SITI DI DOWNLOAD. Quando
 * l'estrazione nativa di un link Instagram fallisce, l'app apre da sola i
 * siti che scaricano da Instagram (lista scelta da Ale), incolla il link
 * (o il nome utente) nel loro form con la WebView headless, preme il
 * bottone e raccoglie i link dei media che il sito produce. I file
 * finiscono nell'archivio come per qualunque altro download.
 *
 * I siti si usano SOLO come ultima spiaggia: prima c'e' sempre il metodo
 * nativo, che resta il piu' veloce e completo.
 *
 * Lista di Ale (dicembre 2026), per tipo di contenuto:
 * - STORIE: storysaver.net (x2 pagine), snapgram.io story, saveclip.app
 * - REEL: snapgram.io reels, saveclip.app
 * - EVIDENZE: storysaver.net, snapgram.io highlights, saveclip.app
 * - POST (foto/video): snapgram.io photo, snapgram.io video,
 *   storysaver.net videos, saveclip.app
 *
 * storysaver.net lavora per NOME UTENTE (non per link): se dal link non
 * si ricava l'username, quel sito viene saltato con un log chiaro.
 */
class SiteFallback(context: Context) {

    private val webView = WebViewExtractor(context.applicationContext)

    private fun log(msg: String) = AppLogger.log("SITI", msg)

    /** Un tentativo = un sito + il valore da incollare nel suo form. */
    private data class SiteAttempt(
        val url: String,
        val value: String,
        val section: String?,
        val needsUsername: Boolean = false
    )

    /**
     * v1.1.54: siteBudgetSeconds = budget PER SITO quando e' Ale a lanciare
     * i siti dal pulsante (10s: lui sta guardando il resoconto, meglio
     * dargli il tempo di fare il lavoro). Null = flusso automatico.
     */
    suspend fun extract(url: String, canonicalUrl: String? = null, siteBudgetSeconds: Long? = null): ExtractedContent {
        val type = LinkParser.infoFor(url)?.contentType ?: ContentType.UNKNOWN
        val username = storyUsername(url)
        val failed = mutableListOf<String>()
        // FIX v1.1.33 (via di Ale): i siti di download si usano anche per i
        // post THREADS ostinati (quelli che non idratano i media senza
        // login, come il post di wackee_san_ai). I link /share/ vanno
        // risolti prima: i siti vogliono l'URL canonico del post.
        var value = url
        val isThreads = url.contains("threads.com") || url.contains("threads.net")
        if (isThreads && url.contains("/share/")) {
            // FIX v1.1.42: se il nativo ha GIA' risolto la share uso il suo
            // canonico (il resolver WebView a volte va in timeout e i siti si
            // beccavano il link /share/ grezzo, che non sanno gestire)
            if (canonicalUrl != null) {
                value = canonicalUrl
                log("Share gia' risolta dal nativo: " + value)
            } else {
                log("Link share Threads: risolvo l'URL canonico prima dei siti")
                value = webView.resolveUrlViaWebView(url, { it.contains("/post/") }, 20) ?: url
                log(if (value == url) "Share non risolta: provo i siti col link share" else "Share risolta: " + value)
            }
        }
        // FIX v1.1.42: i parametri di tracking (?xmt=...&slof=1) spaventano i
        // siti di download: si passa l'URL PULITO
        if (value.contains('?')) {
            value = value.substringBefore('?')
            log("Siti: URL pulito dai parametri di tracking: " + value)
        }
        // FIX v1.1.45 (richiesta di Ale: "ogni post massimo 5 secondi"):
        // al MASSIMO 2 siti per tentativo (i migliori sono i primi del piano):
        // prima 4-6 siti da 40-50s ognuno = anche 5 MINUTI a post per fallire
        // v1.1.51 (richiesta di Ale: "perche' non usi storysaver.net per le
        // storie?"): per le STORIE si provano fino a 3 siti (prima il limite
        // di 2 lasciava storysaver.net per sempre in panchina). Per tutto il
        // resto restano 2: i 5 secondi a post di Ale non cambiano.
        // v1.1.54 (direttiva di Ale del 24/12: "ti ho detto 5 secondi MA SE
        // NON TROVI UN CAZZO PROVI UN ALTRO PAIO DI SITI"): il budget di
        // tempo vale PER SITO, non come TETTO sulla lista. Il take(2) di
        // v1.1.45 tagliava storysaver e saveclip PER SEMPRE: Ale li ha
        // provati a mano e TROVAVANO IL POST che snapgram in WebView nemmeno
        // vedeva. Ora: 3 per storie/evidenze (collectAll lento), 4 per tutto
        // il resto (post, reel, threads: la lista intera).
        val attempts = planFor(type, url, username, value)
            .take(if (type == ContentType.STORY || type == ContentType.HIGHLIGHT) 3 else 4)
        log("Fallback siti: ${attempts.size} candidati per tipo=$type" + (if (isThreads) " (Threads)" else ""))
        for (attempt in attempts) {
            if (attempt.needsUsername && username == null) {
                log("${host(attempt.url)}: saltato, dal link non si ricava il nome utente")
                failed.add("${host(attempt.url)}: saltato (niente nome utente)")
                continue
            }
            log("Provo ${host(attempt.url)}" +
                (attempt.section?.let { " (sezione '$it')" } ?: "") +
                " con '${attempt.value.take(80)}'")
            // v1.1.40 (richiesta di Ale: "prendile tutte e poi cancello"):
            // per storie ed evidenze i siti mostrano TUTTI i media
            // dell'account (non solo quello del link): si raccolgono tutti
            // e Ale cancella poi quello che non vuole
            val collectAll = type == ContentType.STORY || type == ContentType.HIGHLIGHT
            val mediaUrls = try {
                // FIX v1.1.45: budget SECCO per sito: 4s (10s per storie che raccolgono
            // tutto): niente piu' 40-48 secondi a sito
            // v1.1.60 (direttiva di Ale: i siti sono LENTI): budget piu'
            // generoso: 20s per storie/caroselli, 15s per il resto
            val budget = siteBudgetSeconds ?: if (collectAll) 20L else 15L
            webView.extractViaDownloaderSite(attempt.url, attempt.value, attempt.section, budget, collectAll)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                log("${host(attempt.url)} non riuscito: ${e.message}")
                failed.add("${host(attempt.url)}: ${(e.message ?: "errore").take(120)}")
                continue
            }
            if (mediaUrls.isEmpty()) {
                log("${host(attempt.url)}: nessun media trovato")
                failed.add("${host(attempt.url)}: nessun media")
                continue
            }
            val media = mediaUrls
                .map { MediaItem(it, kindFor(it)) }
                .distinctBy { it.url }
            val hasVideo = media.any { it.kind == MediaKind.VIDEO }
            val contentType = when {
                hasVideo && media.size > 1 -> ContentType.CAROUSEL
                hasVideo -> ContentType.VIDEO
                media.size > 1 -> ContentType.ALBUM
                else -> ContentType.PHOTO
            }
            log("${host(attempt.url)}: TROVATI ${media.size} media")
            return ExtractedContent(
                media, "", username.orEmpty(), "", 0, contentType,
                method = "sito: ${host(attempt.url)}",
                failedMethods = failed
            )
        }
        throw ExtractionException("tutti i siti di download hanno fallito: " + failed.joinToString(" | "))
    }

    /**
     * I piani per tipo, nell'ordine esatto scelto da Ale. FIX v1.1.33: per i
     * post Threads si usano i downloader dedicati (Ale aveva detto di usare
     * storysaver/snapgram, ma nessuno dei due HA una sezione Threads:
     * verificato, 404 e redirect. Al loro posto i downloader Threads
     * dedicati emersi dalla ricerca, approvata da Ale).
     */
    private fun planFor(type: ContentType, url: String, username: String?, value: String): List<SiteAttempt> {
        val saveclip = "https://saveclip.app/en8"
        if (url.contains("threads.com") || url.contains("threads.net")) {
            // FIX v1.1.42 (log 23:16): snapgram e' diventato un sito SOLO
            // Instagram (NO_INPUT perpetuo: il form Threads non c'e' piu')
            // e i vecchi siti non trovavano i media dei post che non
            // idratano senza login. Due siti NUOVI dedicati Threads
            // (verificati ora: form semplice, pagine leggere) per primi.
            return listOf(
                SiteAttempt("https://savethread.app/", value, null),
                SiteAttempt("https://threadsvid.com/", value, null),
                SiteAttempt("https://www.threadsdownloader.com/", value, null),
                SiteAttempt("https://snapthread.io/en2", value, null)
            )
        }
        return when (type) {
            ContentType.STORY -> listOf(
                // v1.1.51 (richiesta di Ale): storysaver.net PRIMO per le storie:
                // prima era terzo e il limite di 2 siti (v1.1.45) non lo faceva
                // provare MAI. Con take(3) per le storie arrivano anche i due di
                // riserva se i primi fanno cilecca.
                SiteAttempt("https://www.storysaver.net/en", username.orEmpty(), null, needsUsername = true),
                SiteAttempt("https://www.storysaver.net/en/download-instagram-story", username.orEmpty(), null, needsUsername = true),
                // v1.1.55: value pulito (niente tracking params nei form)
                SiteAttempt(saveclip, value, "stories"),
                SiteAttempt("https://snapinsta.ai/it/instagram-story-download", value, null),
                SiteAttempt("https://www.snapgram.io/instagram-story-downloader/", value, null),
                SiteAttempt("https://storiesig.com/", username.orEmpty(), null, needsUsername = true)
            )
            ContentType.HIGHLIGHT -> listOf(
                SiteAttempt("https://www.storysaver.net/en/download-instagram-story", username.orEmpty(), null, needsUsername = true),
                // v1.1.55: value pulito
                SiteAttempt("https://www.snapgram.io/instagram-highlights-downloader/", value, null),
                SiteAttempt(saveclip, value, "highlights")
            )
            ContentType.VIDEO -> listOf(
                // v1.1.54: saveclip primo anche qui (stesso motivo dei post)
                // v1.1.55: value pulito anche qui
                SiteAttempt(saveclip, value, "reels"),
                SiteAttempt("https://www.snapgram.io/instagram-reels-downloader/", value, null)
            )
            else -> listOf(
                // v1.1.54 (log 24/12: snapgram in WebView headless = NO_INPUT
                // perpetuo, mentre saveclip e storysaver nella WebView hanno
                // sempre funzionato): PRIMA i due affidabili, snapgram dietro
                // come riserva (col form paziente magari torna)
                // v1.1.55 (log 10:26): nei form si incolla VALUE (l'URL PULITO
                // dai parametri di tracking), non url: al sito arrivava
                // ?knvt=... nonostante il log dicesse "URL pulito"
                SiteAttempt(saveclip, value, "photo"),
                SiteAttempt("https://www.storysaver.net/en/download-instagram-videos", value, null),
                SiteAttempt("https://www.snapgram.io/instagram-photo-downloader/", value, null),
                SiteAttempt("https://www.snapgram.io/instagram-video-downloader/", value, null)
            )
        }
    }

    /** Nome utente dalle storie /stories/<utente>/... (per storysaver.net). */
    private fun storyUsername(url: String): String? {
        Regex("""/stories/([A-Za-z0-9._]+)""").find(url)?.let {
            val u = it.groupValues[1]
            if (u.equals("highlights", ignoreCase = true)) return null
            return u
        }
        return null
    }

    /** v1.1.40: i proxy a token (snapcdn/rapidcdn) non hanno estensione:
     * l'URL VERO del media sta decodificato nel payload del JWT del token,
     * e da lì si capisce se e' un video (prima risultavano tutti PHOTO e il
     * tipo del record era sbagliato). */
    private fun kindFor(u: String): MediaKind {
        val lower = u.lowercase()
        if (lower.contains(".mp4") || lower.contains(".webm")) return MediaKind.VIDEO
        if (lower.contains("snapcdn.app") || lower.contains("rapidcdn.app")) {
            val token = u.substringAfter("token=", "")
            val payload = token.substringBefore('&').split(".").getOrNull(1) ?: return MediaKind.PHOTO
            val padded = when (payload.length % 4) {
                2 -> payload + "=="
                3 -> payload + "="
                else -> payload
            }
            val decoded = runCatching {
                String(
                    android.util.Base64.decode(padded, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP),
                    Charsets.UTF_8
                )
            }.getOrNull() ?: return MediaKind.PHOTO
            if (decoded.contains(".mp4") || decoded.contains("video")) return MediaKind.VIDEO
        }
        return MediaKind.PHOTO
    }

    private fun host(u: String): String = try {
        java.net.URI(u).host ?: u
    } catch (e: Exception) {
        u.substringBefore('/')
    }
}
