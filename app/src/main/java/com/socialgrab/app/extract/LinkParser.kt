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
        return when {
            isIg -> LinkInfo(Platform.INSTAGRAM, igType(lower))
            isTh -> LinkInfo(Platform.THREADS, if ("/post/" in lower || "/p/" in lower) ContentType.PHOTO else ContentType.UNKNOWN)
            isTt -> LinkInfo(Platform.TIKTOK, ttType(lower))
            else -> null
        }
    }

    private fun igType(lower: String): ContentType = when {
        "/reel/" in lower || "/reels/" in lower -> ContentType.VIDEO
        "/stories/" in lower -> ContentType.STORY
        "/tv/" in lower -> ContentType.VIDEO
        "/p/" in lower -> ContentType.PHOTO
        else -> ContentType.UNKNOWN
    }

    private fun ttType(lower: String): ContentType = when {
        "/photo/" in lower -> ContentType.ALBUM
        "/video/" in lower || "/v/" in lower -> ContentType.VIDEO
        else -> ContentType.VIDEO
    }

    fun platformOf(url: String): Platform =
        infoFor(url)?.platform ?: Platform.UNKNOWN
}
