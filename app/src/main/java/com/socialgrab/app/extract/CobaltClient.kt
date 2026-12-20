package com.socialgrab.app.extract

import android.content.Context
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Client per il fallback esterno (cobalt). FIX v1.1.23 (richiesta di Ale:
 * "il servizio esterno non ha mai funzionato dal primo giorno"):
 * - gestisce TUTTI gli stati attuali dell'API: tunnel, redirect, picker,
 *   local-processing (array "tunnel") e stream (istanze vecchie);
 * - legge l'istanza PERSONALIZZATA dalle Impostazioni (chiave
 *   "cobalt_instance"): se Ale ne imposta una, viene provata PRIMA delle
 *   istanze incorporate (le istanze pubbliche cambiano spesso);
 * - log dettagliato di ogni tentativo, cosi' dal log si vede perche' fallisce;
 * - l'endpoint ufficiale api.cobalt.tools e' protetto (richiede chiave API):
 *   tolto dalla lista, tanto risponde sempre 401/403 e si perde solo tempo.
 *
 * NOTA: cobalt NON supporta le storie Instagram (solo post/reel).
 */
class CobaltClient(private val context: Context? = null) {

    private val builtinInstances = listOf(
        "https://cobalt-api.kwiatekmiki.com/",
        "https://co.wuk.sh/"
    )

    private fun instances(): List<String> {
        val custom = context?.getSharedPreferences("settings", Context.MODE_PRIVATE)
            ?.getString("cobalt_instance", null)
            ?.trim()
            ?.takeIf { it.startsWith("http") }
            ?.let { if (it.endsWith("/")) it else "$it/" }
        return if (custom != null) listOf(custom) + builtinInstances else builtinInstances
    }

    suspend fun extract(url: String): ExtractedContent {
        val errors = mutableListOf<String>()
        for (base in instances()) {
            val result = runCatching { extractFrom(base, url) }
            result.getOrNull()?.let { return it }
            val msg = result.exceptionOrNull()?.message ?: "errore sconosciuto"
            errors.add("${base.removeSuffix("/")}: $msg")
            AppLogger.log("COBALT", "Istanza ${base.removeSuffix("/")} non riuscita: $msg")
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
            AppLogger.log("COBALT", "POST $base -> HTTP ${response.code}, ${text.length} byte, body=${text.take(300)}")
            if (response.code == 401 || response.code == 403) {
                throw ExtractionException("istanza con autenticazione obbligatoria (HTTP ${response.code})")
            }
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw ExtractionException("risposta non valida (HTTP ${response.code})")
            }
            when (json.optString("status")) {
                "tunnel", "redirect", "stream" -> {
                    val mediaUrl = json.optString("url")
                    if (mediaUrl.isBlank()) throw ExtractionException("nessun media restituito")
                    val kind = if (mediaUrl.contains(".mp4") || mediaUrl.contains("video")) MediaKind.VIDEO else MediaKind.PHOTO
                    val type = if (kind == MediaKind.VIDEO) ContentType.VIDEO else ContentType.PHOTO
                    return ExtractedContent(listOf(MediaItem(mediaUrl, kind)), "", "", "", 0, type)
                }
                // FIX v1.1.23: stato local-processing (cobalt recente): i file
                // arrivano come ARRAY di tunnel URL da scaricare e unire; per
                // instagram e' raro ma va gestito, altrimenti sembrava "morto"
                "local-processing" -> {
                    val tunnels = json.optJSONArray("tunnel")
                        ?: throw ExtractionException("nessun media restituito")
                    val items = mutableListOf<MediaItem>()
                    for (i in 0 until tunnels.length()) {
                        val u = tunnels.optString(i)
                        if (u.isNotBlank()) {
                            val kind = if (u.contains(".mp4") || u.contains("video")) MediaKind.VIDEO else MediaKind.PHOTO
                            items.add(MediaItem(u, kind))
                        }
                    }
                    if (items.isEmpty()) throw ExtractionException("nessun media restituito")
                    val type = when {
                        items.size > 1 -> ContentType.CAROUSEL
                        items.first().kind == MediaKind.VIDEO -> ContentType.VIDEO
                        else -> ContentType.PHOTO
                    }
                    return ExtractedContent(items, "", "", "", 0, type)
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
                else -> throw ExtractionException("risposta inattesa (HTTP ${response.code}, status=${json.optString("status")})")
            }
        }
    }
}
