package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.data.Platform

data class LinkInfo(val platform: Platform, val contentType: ContentType)

object LinkParser {

    private val URL_REGEX = Regex("""https?://[^\s"'<>]+""")

    /** Estrae il primo URL da un testo condiviso (le app social aggiungono spesso testo). */
    fun firstUrlIn(text: String): String? =
        URL_REGEX.find(text)?.value?.trimEnd('.', ',', ')')

    fun looksLikeSupportedLink(text: String): Boolean =
        firstUrlIn(text)?.let { infoFor(it) } != null

    fun infoFor(url: String): LinkInfo? {
        val lower = url.lowercase()
        val isIg = lower.contains("instagram.com") || lower.contains("instagr.am")
        val isTh = lower.contains("threads.net") || lower.contains("threads.com")
        val isTt = lower.contains("tiktok.com")
        if (!isIg && !isTh && !isTt) return null
        // v1.1.73 (richiesta di Ale): link di PROFILO intero (instagram.com/nome
        // oppure threads.com|net/@nome): il grabber fa la scansione, chiede
        // ad Ale e solo al SI' nasce il riquadro unico del profilo
        if (profileUsername(url) != null) {
            return LinkInfo(
                if (isTh) Platform.THREADS else Platform.INSTAGRAM,
                ContentType.PROFILE
            )
        }
        return when {
            isIg -> LinkInfo(Platform.INSTAGRAM, igType(lower, url))
            isTh -> LinkInfo(Platform.THREADS, if ("/post/" in lower || "/p/" in lower) ContentType.PHOTO else ContentType.UNKNOWN)
            isTt -> LinkInfo(Platform.TIKTOK, ttType(lower))
            else -> null
        }
    }

    /**
     * v1.1.73: username del profilo se il link e' un PROFILO
     * (instagram.com/nome senza /p/ /reel/ /stories/... oppure
     * threads.com|net/@nome senza /post/). Per gli altri link ritorna null.
     */
    fun profileUsername(url: String): String? {
        val clean = url.substringBefore('?').trimEnd('/')
        val ig = Regex("""https?://(?:www\.)?(?:instagram\.com|instagr\.am)/([A-Za-z0-9._]{1,30})/?$""").find(clean)
        if (ig != null) {
            val name = ig.groupValues[1]
            val riservate = listOf("p", "reel", "reels", "tv", "stories", "s", "explore", "accounts", "direct", "about", "developer", "legal", "share")
            return if (name.lowercase() !in riservate) name else null
        }
        val th = Regex("""https?://(?:www\.)?threads\.(?:com|net)/@([A-Za-z0-9._]{1,30})/?$""").find(clean)
        if (th != null) return th.groupValues[1]
        return null
    }

    private fun igType(lower: String, original: String): ContentType = when {
        "/reel/" in lower || "/reels/" in lower -> ContentType.VIDEO
        "/stories/highlights/" in lower -> ContentType.HIGHLIGHT
        highlightIdFrom(original) != null -> ContentType.HIGHLIGHT
        "/stories/" in lower -> ContentType.STORY
        "/tv/" in lower -> ContentType.VIDEO
        "/p/" in lower -> ContentType.PHOTO
        else -> ContentType.UNKNOWN
    }

    /**
     * FIX v1.1.31 (evidenze): id dell'evidenza da un link, se e' un link di
     * storie in evidenza. Formati riconosciuti: /stories/highlights/<id>/
     * e il link condiviso dall'app /s/<base64> dove il base64 decodifica
     * esattamente "highlight:<id>". Per qualunque altro link ritorna null
     * (i link /s/ di altro tipo restano UNKNOWN come prima).
     */
    fun highlightIdFrom(url: String): String? {
        Regex("""/stories/highlights/(\d+)""").find(url)?.let { return it.groupValues[1] }
        val b64 = Regex("""/s/([A-Za-z0-9_\-]+)""").find(url)?.groupValues?.get(1) ?: return null
        val padded = if (b64.length % 4 != 0) b64 + "=".repeat(4 - b64.length % 4) else b64
        val decoded = runCatching {
            String(android.util.Base64.decode(padded, android.util.Base64.URL_SAFE))
        }.getOrNull() ?: runCatching {
            String(android.util.Base64.decode(padded, android.util.Base64.DEFAULT))
        }.getOrNull() ?: return null
        return decoded.takeIf { it.startsWith("highlight:") }?.removePrefix("highlight:")
    }

    private fun ttType(lower: String): ContentType = when {
        "/photo/" in lower -> ContentType.ALBUM
        "/video/" in lower || "/v/" in lower -> ContentType.VIDEO
        else -> ContentType.VIDEO
    }

    fun platformOf(url: String): Platform =
        infoFor(url)?.platform ?: Platform.UNKNOWN
}
