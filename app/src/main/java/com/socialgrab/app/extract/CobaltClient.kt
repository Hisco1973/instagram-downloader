package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Client per il fallback esterno, usato SOLO dopo conferma esplicita
 * dell'utente. Prova in ordine le istanze pubbliche dell'API di cobalt;
 * l'endpoint ufficiale richiede ormai una chiave API, quindi si affida a
 * istanze community (possono cambiare nel tempo).
 */
class CobaltClient {

    private val instances = listOf(
        "https://cobalt-api.kwiatekmiki.com/",
        "https://co.wuk.sh/",
        "https://api.cobalt.tools/"
    )

    suspend fun extract(url: String): ExtractedContent {
        val errors = mutableListOf<String>()
        for (base in instances) {
            val result = runCatching { extractFrom(base, url) }
            result.getOrNull()?.let { return it }
            result.exceptionOrNull()?.let { errors.add("${base.removeSuffix("/")}: ${it.message}") }
        }
        throw ExtractionException(
            "Servizio esterno non disponibile (" + errors.joinToString("; ") + ")"
        )
    }

    private fun extractFrom(base: String, url: String): ExtractedContent {
        val body = """{"url":"$url","downloadMode":"auto"}"""
        val request = Request.Builder()
            .url(base)
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaType()))
        StealthHttpClient.client().newCall(request.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw ExtractionException("risposta non valida (HTTP ${response.code})")
            }
            when (json.optString("status")) {
                "tunnel", "redirect" -> {
                    val mediaUrl = json.optString("url")
                    if (mediaUrl.isBlank()) throw ExtractionException("nessun media restituito")
                    val kind = if (mediaUrl.contains(".mp4") || mediaUrl.contains("video")) MediaKind.VIDEO else MediaKind.PHOTO
                    val type = if (kind == MediaKind.VIDEO) ContentType.VIDEO else ContentType.PHOTO
                    return ExtractedContent(listOf(MediaItem(mediaUrl, kind)), "", "", "", 0, type)
                }
                "picker" -> {
                    val picker = json.optJSONArray("picker") ?: throw ExtractionException("nessun media restituito")
                    val items = mutableListOf<MediaItem>()
                    for (i in 0 until picker.length()) {
                        val item = picker.optJSONObject(i) ?: continue
                        val mediaUrl = item.optString("url")
                        val kind = if (item.optString("type") == "video") MediaKind.VIDEO else MediaKind.PHOTO
                        if (mediaUrl.isNotBlank()) items.add(MediaItem(mediaUrl, kind))
                    }
                    if (items.isEmpty()) throw ExtractionException("nessun media restituito")
                    val type = when {
                        items.size > 1 -> ContentType.CAROUSEL
                        items.first().kind == MediaKind.VIDEO -> ContentType.VIDEO
                        else -> ContentType.PHOTO
                    }
                    return ExtractedContent(items, "", "", "", 0, type)
                }
                "error" -> {
                    val code = json.optJSONObject("error")?.optString("code") ?: "errore sconosciuto"
                    throw ExtractionException(code)
                }
                else -> throw ExtractionException("risposta inattesa (HTTP ${response.code})")
            }
        }
    }
}
