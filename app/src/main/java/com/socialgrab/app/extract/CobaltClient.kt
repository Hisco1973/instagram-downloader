package com.socialgrab.app.extract

import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Client per l'API di cobalt.tools, usato SOLO dopo conferma esplicita
 * dell'utente (fallback esterno). Il link viene inviato a un server
 * di terze parti.
 */
class CobaltClient {

    suspend fun extract(url: String, platform: com.socialgrab.app.data.Platform): ExtractedContent {
        val body = """{"url":"$url","downloadMode":"auto"}"""
        val request = Request.Builder()
            .url("https://api.cobalt.tools/")
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw ExtractionException("Servizio esterno non disponibile, riprova piu' tardi")
            }
            when (json.optString("status")) {
                "tunnel", "redirect" -> {
                    val mediaUrl = json.optString("url")
                    if (mediaUrl.isBlank()) throw ExtractionException("Il servizio esterno non ha restituito un media")
                    val kind = if (mediaUrl.contains(".mp4") || mediaUrl.contains("video")) MediaKind.VIDEO else MediaKind.PHOTO
                    val type = if (kind == MediaKind.VIDEO) ContentType.VIDEO else ContentType.PHOTO
                    return ExtractedContent(listOf(MediaItem(mediaUrl, kind)), "", "", "", 0, type)
                }
                "picker" -> {
                    val picker = json.optJSONArray("picker") ?: throw ExtractionException("Nessun media dal servizio esterno")
                    val items = mutableListOf<MediaItem>()
                    for (i in 0 until picker.length()) {
                        val item = picker.optJSONObject(i) ?: continue
                        val mediaUrl = item.optString("url")
                        val kind = if (item.optString("type") == "video") MediaKind.VIDEO else MediaKind.PHOTO
                        if (mediaUrl.isNotBlank()) items.add(MediaItem(mediaUrl, kind))
                    }
                    if (items.isEmpty()) throw ExtractionException("Nessun media dal servizio esterno")
                    val type = when {
                        items.size > 1 -> ContentType.CAROUSEL
                        items.first().kind == MediaKind.VIDEO -> ContentType.VIDEO
                        else -> ContentType.PHOTO
                    }
                    return ExtractedContent(items, "", "", "", 0, type)
                }
                "error" -> throw ExtractionException("Servizio esterno: ${json.optString("text", "errore sconosciuto")}")
                else -> throw ExtractionException("Risposta inattesa dal servizio esterno")
            }
        }
    }
}
