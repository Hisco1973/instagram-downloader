package com.socialgrab.app.extract

import android.content.Context
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.data.Platform
import com.socialgrab.app.net.InstagramSession

/**
 * Motore di estrazione.
 *
 * FIX v1.1.32 (richiesta di Ale): cobalt e' STATO RIMOSSO. Le istanze
 * pubbliche ormai chiedono quasi tutte una chiave API, la lista delle
 * istanze online e' irraggiungibile e ad Ale non ha mai funzionato una
 * volta: era solo tempo perso ad ogni tentativo. Al suo posto, quando
 * l'estrazione NATIVA di un link Instagram fallisce, l'app prova da sola
 * i SITI DI DOWNLOAD (lista di Ale: storysaver.net, snapgram.io,
 * saveclip.app) con la WebView headless: se uno di loro trova i media, i
 * file finiscono nell'archivio come sempre. Ogni download registra QUALE
 * metodo ha funzionato e quali sono falliti (nel dettaglio del post in
 * Cronologia), cosi' Ale sa sempre cosa segnalare.
 *
 * Threads usa i siti di download dal v1.1.33 (downloader dedicati);
 * TikTok resta solo nativo.
 */
class ExtractionEngine(context: Context) {

    private val session = InstagramSession.get(context)
    private val instagram = InstagramExtractor(context, session)
    // v1.1.35: la sessione Threads serve al retry dei post che non idratano
    private val threads = ThreadsExtractor(context, com.socialgrab.app.net.ThreadsSession.get(context))
    private val tiktok = TikTokExtractor(context)
    private val sites = SiteFallback(context.applicationContext)

    suspend fun extractDirect(url: String): ExtractedContent {
        val platform = LinkParser.platformOf(url)
        val failed = mutableListOf<String>()

        // FIX v1.1.36 (richiesta di Ale: "quando non sono loggato parti
        // direttamente con i siti"): per le STORIE senza login il metodo
        // nativo e' quasi sempre sprecato (Instagram mostra solo il vassoio
        // delle storie di altri account): ~30 secondi persi prima dei siti.
        // Ora si parte dai SITI (usano account loro dietro le quinte), il
        // nativo resta SOLO come backup. Con il login attivo il flusso e'
        // quello di sempre (nativo prima).
        val info = LinkParser.infoFor(url)
        if (platform == Platform.INSTAGRAM && info?.contentType == ContentType.STORY && !session.isLoggedIn()) {
            AppLogger.log("ENGINE", "Storia senza login: parto dai SITI di download (nativo solo come backup)")
            val viaSite = try {
                sites.extract(url)
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                failed.add("siti: " + short(e))
                null
            }
            if (viaSite != null) {
                return viaSite.copy(method = viaSite.method.ifBlank { "sito" }, failedMethods = failed + viaSite.failedMethods)
            }
            AppLogger.log("ENGINE", "Siti falliti sulla storia senza login: provo il nativo anonimo come backup")
            try {
                val content = instagram.extract(url)
                return content.copy(method = content.method.ifBlank { "nativo" })
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                failed.add("nativo: " + short(e))
            }
            throw ExtractionException(
                "Storia non scaricata senza login: i siti di download non hanno trovato i media " +
                    "(la storia potrebbe essere scaduta o l'account e' privato) e il metodo nativo " +
                    "non vede le storie degli anonimi. Falliti: " + failed.joinToString(" | ")
            )
        }

        // 1) METODO NATIVO (estrattori diretti dell'app, il piu' veloce)
        try {
            val content = when (platform) {
                Platform.INSTAGRAM -> instagram.extract(url)
                Platform.THREADS -> threads.extract(url)
                Platform.TIKTOK -> tiktok.extract(url)
                else -> throw ExtractionException("Link non supportato")
            }
            return content.copy(method = content.method.ifBlank { "nativo" })
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: SessionBlockedException) {
            // FIX v1.1.34: sessione bloccata dalla verifica di sicurezza di
            // Instagram: i siti di download non c'entrano (il problema e' il
            // nostro login), si fallisce subito col messaggio chiaro per Ale
            throw e
        } catch (e: Exception) {
            // FIX v1.1.33 (via di Ale): i siti di download subentrano anche
            // per i post THREADS che non idratano i media senza login
            if (platform != Platform.INSTAGRAM && platform != Platform.THREADS) throw e
            // v1.1.72 (log di Ale del 27/12: 2 post pubblici finiti a 0 media
            // con ~3 minuti di roulette sui siti a vuoto per ognuno): se il
            // crawler ha GIÀ visto che Threads non serve questo post
            // pubblicamente (niente og:, niente media nel SSR), i siti di
            // download, che sono anonimi di terze parti, non possono vedere
            // piu' di noi: errore onesto subito, zero minuti buttati.
            if (platform == Platform.THREADS && threads.lastPublicEvidence == false) {
                AppLogger.log("ENGINE", "Crawler girato senza trovare niente di pubblico: salto i siti di download, errore onesto subito")
                throw ExtractionException(
                    "Post non scaricabile: Threads non serve i media di questo post a nessun metodo, " +
                        "nemmeno ai siti di download con i loro account. Se lo vedi nell'app Threads " +
                        "ufficiale, esporta il log dalle Impostazioni per farlo sistemare. Falliti: " + short(e)
                )
            }
            failed.add("nativo: " + short(e))
            AppLogger.log("ENGINE", "Estrazione nativa fallita (" + short(e) + "): provo i siti di download")
        }

        // 2) SITI DI DOWNLOAD (solo Instagram, solo come ultima spiaggia)
        // FIX v1.1.42: per i Threads passo ai siti l'URL canonico GIA' risolto
        // dal nativo (se c'e'): niente ri-risoluzione della share (che a
        // volte va in timeout) e niente parametri di tracking.
        val canonicalHint = if (platform == Platform.THREADS) threads.lastCanonicalUrl else null
        val viaSite = try {
            sites.extract(url, canonicalHint)
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            failed.add("siti: " + short(e))
            null
        }
        if (viaSite != null) {
            return viaSite.copy(failedMethods = failed + viaSite.failedMethods)
        }
        // v1.1.53 (direttiva di Ale): l'og: della pagina crawler e' l'ULTIMA
        // spiaggia assoluta, DOPO i siti: meglio un'anteprima che niente, ma
        // solo quando davvero non c'e' stato niente da fare
        if (platform == Platform.INSTAGRAM) {
            val og = instagram.lastResortOg
            if (og != null) {
                AppLogger.log("ENGINE", "Nativo e siti falliti: uso l'og: del crawler come ultima spiaggia")
                return og.copy(method = "og: ultima spiaggia", failedMethods = failed)
            }
        }
        throw ExtractionException("Nessun metodo ha funzionato. Falliti: " + failed.joinToString(" | "))
    }

    private fun short(e: Exception): String {
        val msg = (e.message ?: e.javaClass.simpleName).replace("\n", " ")
        return if (msg.length > 200) msg.take(200) + "..." else msg
    }
}
