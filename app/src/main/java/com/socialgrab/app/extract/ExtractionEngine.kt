package com.socialgrab.app.extract

import android.content.Context
import com.socialgrab.app.data.Platform
import com.socialgrab.app.net.InstagramSession

/**
 * Motore di estrazione: METODO A (on-device, zero intermediari) con tutti
 * gli estrattori nativi; METODO B (cobalt.tools) SOLO su richiesta esplicita
 * dell'utente, perche' invia il link a un server di terze parti.
 */
class ExtractionEngine(context: Context) {

    private val instagram = InstagramExtractor(InstagramSession.get(context))
    private val threads = ThreadsExtractor()
    private val tiktok = TikTokExtractor()
    private val cobalt = CobaltClient()

    suspend fun extractDirect(url: String): ExtractedContent {
        val platform = LinkParser.platformOf(url)
        return when (platform) {
            Platform.INSTAGRAM -> instagram.extract(url)
            Platform.THREADS -> threads.extract(url)
            Platform.TIKTOK -> tiktok.extract(url)
            else -> throw ExtractionException("Link non supportato")
        }
    }

    suspend fun extractWithFallback(url: String): ExtractedContent {
        val platform = LinkParser.platformOf(url)
        return cobalt.extract(url, platform)
    }
}
