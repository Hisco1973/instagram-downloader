package com.socialgrab.app.extract

import android.content.Context
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.net.StealthHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Client per il fallback esterno (cobalt). FIX v1.1.23 (richiesta di Ale:
 * "il servizio esterno non ha mai funzionato dal primo giorno"):
 * - gestisce TUTTI gli stati attuali dell'API: tunnel, redirect, picker,
 *   local-processing (array "tunnel") e stream (istanze vecchie);
 * - legge l'istanza PERSONALIZZATA dalle Impostazioni (chiave
 *   "cobalt_instance"): se Ale ne imposta una, viene provata PRIMA delle
 *   altre (le istanze pubbliche cambiano spesso);
 * - log dettagliato di ogni tentativo, cosi' dal log si vede perche' fallisce;
 * - l'endpoint ufficiale api.cobalt.tools e' protetto (richiede chiave API):
 *   tolto dalla lista, tanto risponde sempre 401/403 e si perde solo tempo.
 *
 * FIX v1.1.25 (richiesta di Ale: "perche' non lo fai tu"): le due builtin
 * storiche (cobalt-api.kwiatekmiki.com, co.wuk.sh) sono DOMINI MORTI
 * ("Unable to resolve host" nel log del 20/12). Ora l'app:
 * 1) scarica da sola la lista pubblica delle istanze online
 *    (instances.cobalt.best/instances.json), le prova una a una e cached
 *    le prime che rispondono (TTL 12h se piene, 30min se vuote);
 * 2) ha una lista builtin NUOVA verificata a mano (cblt.fariz.dev risponde
 *    con serverInfo v11.7.1 e supporta instagram);
 * 3) salta per 30 minuti le istanze appena fallite (in memoria), cosi' un
 *    download non riprova 11 volte un servizio morto.
 *
 * NOTA: cobalt NON supporta le storie Instagram (solo post/reel).
 */
class CobaltClient(private val context: Context? = null) {

    companion object {
        private const val PREFS = "settings"
        private const val KEY_CUSTOM = "cobalt_instance"
        private const val KEY_DISCOVERED = "cobalt_discovered"
        private const val KEY_DISCOVERED_AT = "cobalt_discovered_at"
        private const val DISCOVERY_URL = "https://instances.cobalt.best/instances.json"
        private const val DISCOVERY_TTL_OK = 12 * 60 * 60 * 1000L
        private const val DISCOVERY_TTL_EMPTY = 30 * 60 * 1000L

        // istanze fallite di recente (base -> timestamp): evita di riprovarle
        // a ogni download mentre sono giu' (nel log di Ale ogni tentativo
        // morto buttava via ~4 secondi)
        private val recentlyFailed = mutableMapOf<String, Long>()
        private const val FAILED_SKIP_MS = 30 * 60 * 1000L

        private fun markFailed(base: String) {
            synchronized(recentlyFailed) {
                recentlyFailed[base.removeSuffix("/")] = System.currentTimeMillis()
            }
        }

        private fun isRecentlyFailed(base: String): Boolean {
            synchronized(recentlyFailed) {
                val at = recentlyFailed[base.removeSuffix("/")] ?: return false
                if (System.currentTimeMillis() - at > FAILED_SKIP_MS) {
                    recentlyFailed.remove(base.removeSuffix("/"))
                    return false
                }
                return true
            }
        }
    }

    // FIX v1.1.25: lista builtin rinnovata (le vecchie sono domini defunti).
    // cblt.fariz.dev verificata viva con supporto instagram (serverInfo v11.7.1).
    private val builtinInstances = listOf(
        "https://cblt.fariz.dev/",
        "https://cobalt.liubquanti.click/",
        "https://co.meow.gb.net/",
        "https://coapi.kelig.me/",
        "https://ca.haloz.at/",
        "https://nyc1.coapi.ggtyler.dev/",
        "https://cobalt-api.ayo.tf/",
        "https://cobaltapi.clebootin.com/",
        "https://dlapi.miichelle.moe/",
        "https://cobalt.misike.eu/",
        "https://api.cobalt.tacohitbox.com/"
    )

    private fun prefs() = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun customInstance(): String? {
        return prefs()?.getString(KEY_CUSTOM, null)
            ?.trim()
            ?.takeIf { it.startsWith("http") }
            ?.let { if (it.endsWith("/")) it else "$it/" }
    }

    /**
     * FIX v1.1.25: auto-discovery. Scarica la lista pubblica delle istanze,
     * tiene quelle online, le prova con un GET rapido e cached le prime 3
     * che rispondono. Se il sito della lista non e' raggiungibile si riprova
     * dopo 30 minuti (cache del risultato vuoto), non a ogni download.
     */
    private fun discoverInstances(): List<String> {
        readCachedDiscovery()?.let { return it }
        val found = runCatching {
            val client = StealthHttpClient.newBuilder()
                .callTimeout(8, TimeUnit.SECONDS)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder()
                .url(DISCOVERY_URL)
                .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@runCatching emptyList()
                val body = response.body?.string().orEmpty()
                val arr = JSONArray(body)
                val apis = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (!obj.optBoolean("online", false)) continue
                    val api = obj.optString("api").takeIf { it.startsWith("http") } ?: continue
                    apis.add(if (api.endsWith("/")) api else "$api/")
                }
                apis
            }
        }.getOrDefault(emptyList())
        AppLogger.log("COBALT", "Lista pubblica istanze: ${found.size} online")
        // provo le prime 8: le prime 3 che rispondono al probe vanno in cache
        val working = mutableListOf<String>()
        for (base in found.take(8)) {
            if (probeInstance(base)) {
                working.add(base)
                AppLogger.log("COBALT", "Istanza viva trovata: ${base.removeSuffix("/")}")
                if (working.size >= 3) break
            }
        }
        prefs()?.edit()
            ?.putString(KEY_DISCOVERED, JSONArray(working).toString())
            ?.putLong(KEY_DISCOVERED_AT, System.currentTimeMillis())
            ?.apply()
        return working
    }

    /** Cache della discovery: piena vale 12h, vuota solo 30min. */
    private fun readCachedDiscovery(): List<String>? {
        val p = prefs() ?: return null
        val raw = p.getString(KEY_DISCOVERED, null) ?: return null
        val at = p.getLong(KEY_DISCOVERED_AT, 0L)
        val list = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.optString(it) }
        }.getOrNull() ?: return null
        val ttl = if (list.isEmpty()) DISCOVERY_TTL_EMPTY else DISCOVERY_TTL_OK
        if (System.currentTimeMillis() - at > ttl) return null
        return list
    }

    /** GET rapido sull'istanza: viva se risponde entro ~5 secondi. */
    private fun probeInstance(base: String): Boolean {
        return runCatching {
            val client = StealthHttpClient.newBuilder()
                .callTimeout(5, TimeUnit.SECONDS)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder()
                .url(base)
                .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    private fun instances(): List<String> {
        val custom = customInstance()
        val discovered = runCatching { discoverInstances() }.getOrDefault(emptyList())
        val all = (listOfNotNull(custom) + discovered + builtinInstances).distinct()
        // salto le istanze fallite di recente: non buttiamo altri secondi
        val usable = all.filterNot { isRecentlyFailed(it) }
        if (usable.isEmpty() && all.isNotEmpty()) {
            // tutte appena fallite: riprovo comunque la custom, se c'e'
            return listOfNotNull(custom)
        }
        return usable
    }

    suspend fun extract(url: String): ExtractedContent {
        val errors = mutableListOf<String>()
        for (base in instances()) {
            val result = runCatching { extractFrom(base, url) }
            result.getOrNull()?.let { return it }
            val msg = result.exceptionOrNull()?.message ?: "errore sconosciuto"
            errors.add("${base.removeSuffix("/")}: $msg")
            markFailed(base)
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
