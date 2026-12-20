package com.socialgrab.app.extract

import android.content.Context
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.Platform
import com.socialgrab.app.net.InstagramSession

/**
 * Motore di estrazione: METODO A (on-device, zero intermediari) con tutti
 * gli estrattori nativi; METODO B (cobalt) come fallback.
 *
 * FIX v1.1.23 (richieste di Ale): senza login Instagram, i metodi anonimi
 * diretti sono morti (muro login) e al secondo download scatta la pausa
 * "riprova piu' tardi". Ora per i post/reel IG SENZA login si prova PRIMA
 * il servizio esterno (cobalt), che non passa da Instagram con l'IP di Ale;
 * solo se fallisce si proseguono i metodi diretti. Le storie restano solo
 * native (cobalt non le supporta).
 */
class ExtractionEngine(context: Context) {

    private val session = InstagramSession.get(context)
    private val instagram = InstagramExtractor(context, session)
    private val threads = ThreadsExtractor(context)
    private val tiktok = TikTokExtractor(context)
    private val cobalt = CobaltClient(context.applicationContext)

    suspend fun extractDirect(url: String): ExtractedContent {
        val platform = LinkParser.platformOf(url)
        // FIX v1.1.31: anche le evidenze restano solo native (cobalt non capisce
        // i link /s/ delle evidenze, come le storie)
        if (platform == Platform.INSTAGRAM && !session.isLoggedIn() && !url.contains("/stories/") &&
            LinkParser.highlightIdFrom(url) == null) {
            AppLogger.log("COBALT", "Instagram senza login: provo PRIMA il servizio esterno")
            val viaCobalt = runCatching { cobalt.extract(url) }
            viaCobalt.getOrNull()?.let {
                AppLogger.log("COBALT", "Servizio esterno OK: ${it.media.size} media")
                return it
            }
            AppLogger.log(
                "COBALT",
                "Servizio esterno non riuscito: ${viaCobalt.exceptionOrNull()?.message}, proseguo con i metodi diretti"
            )
        }
        return when (platform) {
            Platform.INSTAGRAM -> instagram.extract(url)
            Platform.THREADS -> threads.extract(url)
            Platform.TIKTOK -> tiktok.extract(url)
            else -> throw ExtractionException("Link non supportato")
        }
    }

    suspend fun extractWithFallback(url: String): ExtractedContent {
        return cobalt.extract(url)
    }
}
