package com.socialgrab.app.extract

import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.Platform
import com.socialgrab.app.download.MediaDownloader
import com.socialgrab.app.net.InstagramSession
import com.socialgrab.app.net.StealthHttpClient
import com.socialgrab.app.util.ThumbnailGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** v1.1.73: una cartella di evidenze del profilo (id + titolo + quanti item). */
data class ProfileHighlightInfo(val id: String, val title: String, val mediaCount: Int)

/**
 * v1.1.73 (richiesta di Ale): risultato della SCANSIONE di un profilo.
 * Finisce nel dialog ("Trovati: N post, N storie..."): Ale decide se
 * scaricare tutto, e solo al Si' nasce il riquadro unico.
 * v1.1.74: la scansione e' VELOCE (prima pagina/batch + conteggi dichiarati:
 * 5-10 secondi); la paginazione COMPLETA la fa il download col cursore
 * (userId + cursor + hasNextPage), cosi' un profilo da 1000 post non si
 * ferma piu' a 30 pagine: si leggono TUTTI durante lo scarico.
 */
data class ProfileScan(
    val platform: Platform,
    val username: String,
    val profilePicUrl: String?,
    val postUrls: List<String>,
    val totalPosts: Int,
    val storyCount: Int,
    val highlights: List<ProfileHighlightInfo>,
    val notes: List<String>,
    /** v1.1.74: id interno del profilo (pk Instagram / userID Threads) per paginare nel download */
    val userId: String? = null,
    /** v1.1.74: cursore della pagina successiva (se c'e' altro da leggere) */
    val cursor: String? = null,
    val hasNextPage: Boolean = false,
    /** v1.1.74: token LSD pubblico della pagina Threads (v1.2.18: non serve piu', il GraphQL crawler usa lsd fisso "t"; campo tenuto per compatibilita') */
    val lsdToken: String? = null,
    /** v1.1.74: la lettura del profilo ha girato con i cookie di Ale? */
    val accountUsed: Boolean = false
)

/**
 * v1.1.73 (richiesta di Ale): il grabber del PROFILO INTERO. Un profilo = UN
 * riquadro solo nell'app, coi file divisi in sezioni (posts/, stories/,
 * highlights/, profile/). v1.1.74: la SCANSIONE legge solo la prima pagina
 * (conteggi + cursore, veloce), il DOWNLOAD pagina tutto il profilo col
 * cursore. Il manifest done.txt nella cartella del record ricorda cosa e'
 * gia' arrivato: un nuovo giro sullo stesso riquadro aggiunge solo i post
 * nuovi e riprova i falliti.
 *
 * v1.2.18 (report di Ale: "scarica profilo non funziona: 0 media, o di
 * meno, o non parte"): ENTRAMBI i percorsi di lettura erano MORTI.
 *  - INSTAGRAM: web_profile_info risponde 404 pure da loggati (Meta l'ha
 *    chiuso: 401 da settembre 2026, 404 da dicembre 2026; nei log di Ale il
 *    404 c'e' dal 29/12). Si usa la catena GraphQL WEB che fa il browser
 *    loggato (stessa di instaloader 4.16, attiva a ottobre 2026): token
 *    fb_dtsg/lsd/av dalla home -> ricerca utente (doc_id 26347858941511777)
 *    -> metadati profilo (doc_id 27937681195819736, v1.2.19: il 25980296051578533 e' stato
 *    chiuso da Meta a gennaio 2027, "GraphQL document not found") -> feed post
 *    (doc_id 29104886249145907, "after" come cursore). web_profile_info
 *    resta SOLO come fallback d'emergenza.
 *  - THREADS: il GraphQL anonimo vecchio (doc_id 6232751443445612, senza
 *    flag) risponde 403 muro login (log 01/01 ore 03:15). Si usa la ricetta
 *    CRAWLER (threads-cli, attiva 2026): flag relay __relay_internal__pv__
 *    Barcelona... nel variables, lsd fisso "t", UA Googlebot, endpoint
 *    /api/graphql, doc_id 33773912952222602 (con quello vecchio come
 *    backup), cursore "after". Zero cookie di Ale: resta tutto anonimo.
 *  - STORIE: reels_media (il conteggio) risponde 500 da sempre, quindi
 *    storyCount restava -1 e le storie NON venivano MAI messe nello scarico.
 *    Ora da loggati le storie si provano SEMPRE (best-effort): se non ce
 *    ne sono, non conta come fallimento.
 */
object ProfileGrabber {

    private const val UA_GOOGLEBOT =
        "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

    private fun log(msg: String) = AppLogger.log("PROFILO", msg)

    // v1.2.21 (log 02/01: "missing_required_variable_value"): il doc_id del
    // GraphQL Threads RUOTA ogni pochi mesi e i numeri hardcodati muoiono.
    // Questo e' quello letto A RUNTIME dai bundle JS della pagina: cached
    // in memoria 12 ore (niente disco: se Meta lo ruota basta riaprire).
    @Volatile private var threadsDocIdRuntime: String? = null
    @Volatile private var threadsDocIdAt: Long = 0L

    /** Scorre il link del profilo e legge la prima pagina + i conteggi. */
    suspend fun scan(context: android.content.Context, url: String): ProfileScan {
        val username = LinkParser.profileUsername(url)
            ?: throw ExtractionException("Non riesco a capire di che profilo si tratta dal link")
        val platform = if (url.contains("threads.")) Platform.THREADS else Platform.INSTAGRAM
        log("Scansione profilo @$username (${platform.name.lowercase()}): prima pagina + conteggi, il resto lo leggo nello scarico")
        return if (platform == Platform.THREADS) scanThreads(username) else scanInstagram(context, username)
    }

    // ================ Instagram ================

    /** I token che il browser loggato manda alle query api/graphql di Instagram. */
    private class IgWebTokens(val fbDtsg: String, val lsd: String, val av: String)

    /**
     * v1.2.18: fb_dtsg/lsd/av dalla home di Instagram (come fa il browser).
     * Senza fb_dtsg la sessione NON e' vista come loggata: instaloader usa
     * proprio questo per capire se il login e' vivo.
     */
    private fun fetchIgWebTokens(session: InstagramSession): IgWebTokens? {
        return runCatching {
            val request = Request.Builder()
                .url("https://www.instagram.com/")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            session.client.newCall(request).execute().use { response ->
                val html = response.body?.string().orEmpty()
                log("Home IG per i token web: HTTP ${response.code}, ${html.length} byte")
                if (!response.isSuccessful) return@runCatching null
                val fbDtsg = Regex(""""DTSGInitialData",\[\],\{"token":"([^"]+)"""")
                    .find(html)?.groupValues?.get(1)
                val lsd = Regex(""""LSD",\[\],\{"token":"([^"]+)"""")
                    .find(html)?.groupValues?.get(1)
                val av = Regex(""""IG_USER_EIMU":"?(\d+)"""")
                    .find(html)?.groupValues?.get(1)
                log(
                    "Token web IG: fb_dtsg=" + (if (fbDtsg.isNullOrBlank()) "MANCA" else "ok") +
                        ", lsd=" + (if (lsd.isNullOrBlank()) "MANCA" else "ok") +
                        ", av=" + (av ?: "MANCA")
                )
                // senza fb_dtsg la pagina e' da sloggato: sessione da rifare
                if (fbDtsg.isNullOrBlank()) return@runCatching null
                IgWebTokens(fbDtsg, lsd ?: "", av ?: "0")
            }
        }.getOrNull()
    }

    /**
     * v1.2.18: UNA query api/graphql del web app di Instagram (metodo POST,
     * form con av/fb_dtsg/lsd/doc_id/variables, header X-FB-LSD e CSRF).
     * E' la stessa chiamata che fa il browser loggato: niente di esotico.
     */
    private fun igGraphql(
        session: InstagramSession,
        tokens: IgWebTokens,
        docId: String,
        variables: JSONObject,
        referer: String
    ): JSONObject? {
        return runCatching {
            val body = FormBody.Builder()
                .add("av", tokens.av)
                .add("fb_dtsg", tokens.fbDtsg)
                .add("lsd", tokens.lsd)
                .add("doc_id", docId)
                .add("variables", variables.toString())
                .add("server_timestamps", "true")
                .build()
            val csrf = session.rawCookies()?.split(";")
                ?.firstOrNull { it.trim().startsWith("csrftoken=") }
                ?.substringAfter("=")
            val builder = Request.Builder()
                .url("https://www.instagram.com/api/graphql")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Origin", "https://www.instagram.com")
                .header("Referer", referer)
                .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
                .header("X-ASBD-ID", "359341")
                .header("X-FB-LSD", tokens.lsd)
                .header("Accept", "*/*")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Dest", "empty")
                .header("X-Requested-With", "XMLHttpRequest")
            if (!csrf.isNullOrBlank()) builder.header("X-CSRFToken", csrf)
            session.client.newCall(builder.post(body).build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                log("IG graphql (doc_id=$docId): HTTP ${response.code}, ${text.length} byte, inizio=" + text.take(160).replace("\n", " "))
                if (!response.isSuccessful || !text.trimStart().startsWith("{")) return@runCatching null
                val root = JSONObject(text)
                root.optJSONArray("errors")?.optJSONObject(0)?.optString("message")?.let {
                    log("IG graphql errore del server: $it")
                }
                root
            }
        }.getOrNull()
    }

    /** v1.2.18: utente via ricerca GraphQL (web_profile_info e' morto: 404). */
    private fun searchIgUser(session: InstagramSession, tokens: IgWebTokens, username: String): JSONObject? {
        val variables = JSONObject().apply {
            put("hasQuery", true)
            put("query", username)
        }
        val data = igGraphql(session, tokens, "26347858941511777", variables, "https://www.instagram.com/")
            ?: return null
        val users = data.optJSONObject("data")
            ?.optJSONObject("xdt_api__v1__fbsearch__non_profiled_serp")
            ?.optJSONArray("users")
        log("Ricerca utente @$username: ${users?.length() ?: 0} risultati")
        if (users == null) {
            log("Ricerca: chiavi data=" + data.optJSONObject("data")?.keys()?.asSequence()?.joinToString(","))
            return null
        }
        for (i in 0 until users.length()) {
            val u = users.optJSONObject(i) ?: continue
            if (u.optString("username").equals(username, ignoreCase = true)) return u
        }
        return null
    }

    /** v1.2.18: metadati del profilo (foto hd, conteggio post, privato?) via GraphQL. */
    private fun igProfileMetadata(session: InstagramSession, tokens: IgWebTokens, pk: String): JSONObject? {
        val variables = JSONObject().apply {
            put("id", pk)
            put("render_surface", "PROFILE")
            put("__relay_internal__pv__PolarisCannesGuardianExperienceEnabledrelayprovider", true)
            put("__relay_internal__pv__PolarisCASB976ProfileEnabledrelayprovider", false)
            put("__relay_internal__pv__PolarisRepostsConsumptionEnabledrelayprovider", false)
            // v1.2.20 (il "missing_required_variable_value" del log 01/01
            // 17:33): instaloader PR#2795 mostra che la query vuole ANCHE
            // queste due, altrimenti il server rifiuta
            put("__relay_internal__pv__PolarisWebSchoolsEnabledrelayprovider", false)
            put("enable_integrity_filters", true)
        }
        val data = igGraphql(session, tokens, "27937681195819736", variables, "https://www.instagram.com/")
            ?: return null
        return data.optJSONObject("data")?.optJSONObject("user")
    }

    /**
     * v1.2.18: UNA pagina del feed post del profilo (PolarisProfilePostsTabContentQuery,
     * doc_id 29104886249145907, cursore "after"). Ritorna (edges, cursore, hasNext)
     * o null. I nodi sono in formato API (campo "code").
     */
    private fun igPostsPage(
        session: InstagramSession,
        tokens: IgWebTokens,
        username: String,
        after: String?
    ): Triple<JSONArray, String?, Boolean>? {
        val variables = JSONObject().apply {
            put("data", JSONObject().apply {
                put("count", 12)
                put("include_reel_media_seen_timestamp", true)
                put("include_relationship_info", true)
                put("latest_besties_reel_media", true)
                put("latest_reel_media", true)
            })
            put("first", 12)
            put("include_multi_captions", true)
            put("username", username)
            put("__relay_internal__pv__PolarisMultiCaptionCarouselEnabledrelayprovider", true)
            put("__relay_internal__pv__PolarisShortDramaEnabledrelayprovider", true)
            put("__relay_internal__pv__PolarisSEOIsCrawlerrelayprovider", false)
            put("__relay_internal__pv__PolarisThreadsStyleCommentsEnabledrelayprovider", false)
            put("__relay_internal__pv__PolarisReelsRecoDebugOverlayEnabledrelayprovider", false)
            if (after != null) {
                put("after", after)
                put("before", JSONObject.NULL)
                put("last", JSONObject.NULL)
            }
        }
        val data = igGraphql(session, tokens, "29104886249145907", variables, "https://www.instagram.com/$username/")
            ?: return null
        val conn = data.optJSONObject("data")
            ?.optJSONObject("xdt_api__v1__feed__user_timeline_graphql_connection")
        if (conn == null) {
            log("IG feed post: connessione timeline assente, chiavi data=" + data.optJSONObject("data")?.keys()?.asSequence()?.joinToString(","))
            return null
        }
        val edges = conn.optJSONArray("edges") ?: JSONArray()
        val pi = conn.optJSONObject("page_info")
        val cursor = pi?.optString("end_cursor")?.takeIf { it.isNotBlank() && it != "null" }
        val hasNext = pi?.optBoolean("has_next_page", false) ?: false
        log("IG feed post: ${edges.length()} post in pagina, hasNext=$hasNext, cursor=" + (cursor?.take(16) ?: "nessuno"))
        return Triple(edges, cursor, hasNext)
    }

    private fun collectShortcodes(edges: JSONArray, out: MutableList<String>) {
        for (i in 0 until edges.length()) {
            val node = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
            // v1.2.18: il feed nuovo ha "code", il vecchio aveva "shortcode": li legge entrambi
            val code = node.optString("shortcode").takeIf { it.isNotBlank() && it != "null" }
                ?: node.optString("code").takeIf { it.isNotBlank() && it != "null" }
                ?: continue
            out.add("https://www.instagram.com/p/$code/")
        }
    }

    /**
     * v1.2.18: la scansione Instagram con la catena GraphQL del browser
     * loggato. Anonimo non si puo' piu' (Meta ha chiuso tutto nel 2026):
     * messaggio onesto se non c'e' login.
     */
    private fun scanInstagram(context: android.content.Context, username: String): ProfileScan {
        val session = InstagramSession.get(context)
        val notes = mutableListOf<String>()
        if (!session.isLoggedIn()) {
            throw ExtractionException(
                "Instagram oggi fa leggere i profili solo a chi e' collegato: apri Impostazioni, entra una volta con il tuo account e riprova"
            )
        }
        // 1) token del web (fb_dtsg/lsd/av) come il browser
        val tokens = fetchIgWebTokens(session)
            ?: throw ExtractionException(
                "La sessione Instagram non e' piu' riconosciuta (la home non serve il token del login): apri Impostazioni e rifai il login"
            )
        // 2) l'utente: ricerca GraphQL nuova, web_profile_info come fallback d'emergenza
        var user = searchIgUser(session, tokens, username)
        var viaRicerca = true
        if (user == null) {
            viaRicerca = false
            user = fetchWebProfileInfo(session, username)
            log("Ricerca fallita: web_profile_info di emergenza ha dato " + (if (user != null) "il profilo" else "niente"))
        }
        if (user == null) {
            throw ExtractionException(
                "Profilo @$username non trovato: nome sbagliato, profilo privato o Instagram che rallenta le richieste (riprova tra poco)"
            )
        }
        val pk = user.optString("pk").takeIf { it.isNotBlank() && it != "null" }
            ?: user.optString("id").takeIf { it.isNotBlank() && it != "null" }
            ?: throw ExtractionException("Profilo @$username letto ma senza id interno: riprova tra poco")
        // 3) metadati (foto hd + conteggio dichiarato)
        val meta = igProfileMetadata(session, tokens, pk)
        val picRaw = meta?.opt("hd_profile_pic_url_info")
        val profilePicUrl = when (picRaw) {
            is JSONObject -> picRaw.optString("url").takeIf { it.startsWith("http") }
            else -> (meta?.optString("hd_profile_pic_url_hd")?.takeIf { it.startsWith("http") }
                ?: meta?.optString("profile_pic_url")?.takeIf { it.startsWith("http") }
                ?: user.optString("profile_pic_url_hd").takeIf { it.startsWith("http") }
                ?: user.optString("profile_pic_url").takeIf { it.startsWith("http") })
        }
        val totalPosts = meta?.optInt("media_count", -1)
            ?: user.optInt("media_count", user.optJSONObject("edge_owner_to_timeline_media")?.optInt("count", -1) ?: -1)
        if (meta != null && meta.optBoolean("is_private", false)) {
            notes.add("Il profilo e' PRIVATO: se non lo segui, i post non si vedono")
        }
        // 4) prima pagina di post + cursore
        val postUrls = mutableListOf<String>()
        var cursor: String? = null
        var hasNext = false
        if (viaRicerca) {
            val page = igPostsPage(session, tokens, username, null)
            if (page != null) {
                collectShortcodes(page.first, postUrls)
                cursor = page.second
                hasNext = page.third
            } else {
                notes.add("Il feed dei post non e' arrivato ora: riprova tra poco, o parti con quello che c'e'")
            }
        } else {
            // fallback web_profile_info: la prima pagina e' nelle edges vecchie
            val timeline = user.optJSONObject("edge_owner_to_timeline_media")
            timeline?.optJSONArray("edges")?.let { collectShortcodes(it, postUrls) }
            timeline?.optJSONObject("page_info")?.let { pi ->
                hasNext = pi.optBoolean("has_next_page", false)
                cursor = pi.optString("end_cursor").takeIf { it.isNotBlank() && it != "null" }
            }
        }
        if (totalPosts > postUrls.size) {
            notes.add(
                "Il profilo dichiara $totalPosts post: li leggo TUTTI durante il download (la scansione resta veloce)"
            )
        }
        // 5) storie + evidenze (conteggio best-effort: reels_media e' instabile)
        val storyCount = countStories(session, tokens, pk)
        if (storyCount < 0) {
            notes.add("Le storie non si contano da qui (le provo comunque durante lo scarico)")
        }
        val highlights = fetchHighlights(session, tokens, pk)
        return ProfileScan(
            Platform.INSTAGRAM, username, profilePicUrl, postUrls.distinct(),
            totalPosts, storyCount, highlights, notes,
            userId = pk,
            cursor = cursor,
            hasNextPage = hasNext,
            accountUsed = true
        )
    }

    /** Dati del profilo via web_profile_info (MORTO dal 12/2026: solo fallback d'emergenza). */
    private fun fetchWebProfileInfo(session: InstagramSession, username: String): JSONObject? {
        return runCatching {
            val request = Request.Builder()
                .url("https://www.instagram.com/api/v1/users/web_profile_info/?username=$username")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Dest", "empty")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "*/*")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "https://www.instagram.com/$username/")
                .build()
            session.client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                log("web_profile_info @$username (emergenza): HTTP ${response.code}, ${body.length} byte")
                if (!response.isSuccessful) return@runCatching null
                if (body.isBlank() || body.trimStart().startsWith("<")) return@runCatching null
                JSONObject(body).optJSONObject("data")?.optJSONObject("user")
            }
        }.getOrNull()
    }

    /**
     * v1.2.20: gli item di un reel (storie del profilo o di una evidenza)
     * via GraphQL (PolarisStoriesV3ReelPageStandaloneQuery, ricetta
     * instaloader PR#2801): reels_media REST e' MORTO (500 da mesi) e la
     * pagina /stories/ non si lascia piu' leggere. [reelId] e' il pk
     * dell'utente per le storie attive, o "highlight:<id>" per le
     * evidenze. Ritorna gli item (anche VUOTO = nessuna storia attiva) o
     * null se la query non ha risposto.
     */
    private fun fetchStoryItems(session: InstagramSession, tokens: IgWebTokens, reelId: String): JSONArray? {
        val variables = JSONObject().apply {
            put("media_id", JSONObject.NULL)
            put("reel_ids_arr", JSONArray().put(reelId))
            put("__relay_internal__pv__PolarisCommunityNoteStoriesLabelEnabledrelayprovider", true)
        }
        val data = igGraphql(session, tokens, "29341065465524437", variables, "https://www.instagram.com/")
            ?: return null
        val reels = data.optJSONObject("data")
            ?.optJSONObject("xdt_api__v1__feed__reels_media")
            ?.optJSONArray("reels_media")
        if (reels == null) {
            log("Storie GraphQL: risposta senza reels_media, chiavi data=" + data.optJSONObject("data")?.keys()?.asSequence()?.joinToString(","))
            return null
        }
        for (i in 0 until reels.length()) {
            val reel = reels.optJSONObject(i) ?: continue
            val items = reel.optJSONArray("items")
            if (items != null) return items
        }
        return JSONArray()
    }

    /** L'URL DIRETTO del CDN per una storia: la versione con la larghezza maggiore. */
    private fun storyMediaUrl(item: JSONObject): Pair<String, MediaKind>? {
        val mediaType = item.optInt("media_type", 1)
        return if (mediaType == 2) {
            val vids = item.optJSONArray("video_versions") ?: return null
            var best: String? = null
            var bestW = -1
            for (i in 0 until vids.length()) {
                val v = vids.optJSONObject(i) ?: continue
                val w = v.optInt("width", 0)
                val url = v.optString("url").takeIf { it.startsWith("http") }
                if (w > bestW && url != null) { bestW = w; best = url }
            }
            best?.let { it to MediaKind.VIDEO }
        } else {
            val cands = item.optJSONObject("image_versions2")?.optJSONArray("candidates") ?: return null
            var best: String? = null
            var bestW = -1
            for (i in 0 until cands.length()) {
                val c = cands.optJSONObject(i) ?: continue
                val w = c.optInt("width", 0)
                val url = c.optString("url").takeIf { it.startsWith("http") }
                if (w > bestW && url != null) { bestW = w; best = url }
            }
            best?.let { it to MediaKind.PHOTO }
        }
    }

    /** Quante storie attive ha il profilo (via GraphQL; -1 = non si sa). */
    private fun countStories(session: InstagramSession, tokens: IgWebTokens, pk: String): Int {
        return fetchStoryItems(session, tokens, pk)?.length() ?: -1
    }

    /**
     * v1.2.20: le evidenze via GraphQL (ProfileStoryHighlightsTrayContentQuery,
     * ricetta instaloader PR#2801): highlights_tray REST e' MORTO (404 da
     * mesi). Gli id arrivano col prefisso "highlight:" e servono COSI'
     * nella query degli item (reel_ids_arr).
     */
    private fun fetchHighlights(session: InstagramSession, tokens: IgWebTokens, pk: String): List<ProfileHighlightInfo> {
        val variables = JSONObject().apply { put("user_id", pk) }
        val data = igGraphql(session, tokens, "38168009559465141", variables, "https://www.instagram.com/")
            ?: return emptyList()
        val edges = data.optJSONObject("data")?.optJSONObject("highlights")?.optJSONArray("edges")
        if (edges == null) {
            log("Evidenze GraphQL: risposta senza highlights, chiavi data=" + data.optJSONObject("data")?.keys()?.asSequence()?.joinToString(","))
            return emptyList()
        }
        val out = mutableListOf<ProfileHighlightInfo>()
        for (i in 0 until edges.length()) {
            val node = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
            val id = node.optString("id").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val title = node.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: "Evidenza"
            out.add(ProfileHighlightInfo(id, title, 0))
        }
        return out
    }

    // ================ Threads ================

    private fun unescapeHtml(s: String): String {
        if (!s.contains("&")) return s
        return s
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    private fun findThreadsUserId(s: String): String? = listOf(
        Regex(""""userID":"(\d+)""""),
        Regex(""""user_id":"(\d+)""""),
        Regex(""""pk_id":"(\d+)""""),
        Regex(""""pk":"(\d+)"""")
    ).firstNotNullOfOrNull { it.find(s)?.groupValues?.get(1) }

    /**
     * v1.2.18: scansione Threads con la ricetta CRAWLER (threads-cli 2026):
     * la pagina Googlebot porta il profilo precaricato (userID + post
     * incorporati), il GraphQL con i flag relay del crawler pagina il resto
     * SENZA login (il vecchio GraphQL senza flag rispondeva 403 muro login).
     */
    private fun scanThreads(username: String): ProfileScan {
        val client = StealthHttpClient.newBuilder().build()
        val notes = mutableListOf<String>()
        // 1) pagina Googlebot: SSR col profilo intero precaricato
        val htmlBot = fetchThreadsPage(client, "https://www.threads.com/@$username", googlebot = true)
        val unescBot = unescapeHtml(htmlBot)
        var userId = findThreadsUserId(htmlBot) ?: findThreadsUserId(unescBot)
        var totalDeclared = Regex(""""post_count":(\d+)"""").find(unescBot)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        var profilePicUrl = findOgImage(htmlBot)
        // 2) post incorporati nella pagina crawler (solo i blocchi CHE HANNO post: veloce)
        val embedded = mutableListOf<String>()
        collectEmbeddedThreadPosts(htmlBot, username, embedded)
        log(
            "Threads @$username: userID=" + (userId ?: "NON TROVATO") + " (pagina googlebot)" +
                ", og:image=" + (if (profilePicUrl.isNullOrBlank()) "no" else "si'") +
                ", post incorporati=" + embedded.distinct().size +
                (if (totalDeclared > 0) ", post dichiarati=$totalDeclared" else "")
        )
        // 3) se la pagina crawler e' vuota, prova la pagina del browser
        var html: String? = null
        if (userId == null || embedded.isEmpty()) {
            html = fetchThreadsPage(client, "https://www.threads.com/@$username")
            val unesc = unescapeHtml(html)
            if (userId == null) userId = findThreadsUserId(html) ?: findThreadsUserId(unesc)
            if (totalDeclared <= 0) {
                totalDeclared = Regex(""""post_count":(\d+)"""").find(unesc)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            }
            if (profilePicUrl.isNullOrBlank()) profilePicUrl = findOgImage(html)
            collectEmbeddedThreadPosts(html, username, embedded)
        }
        // 4) GraphQL del crawler: primo batch + cursore (il resto lo pagina il download)
        if (userId != null) {
            val batch = threadsGraphqlPage(client, userId, null, username)
            if (batch != null && batch.first.isNotEmpty()) {
                val merged = (embedded + batch.first).distinct()
                if (batch.second != null) {
                    notes.add("Il resto dei post lo leggo col cursore durante il download")
                } else {
                    notes.add("Threads non ha servito il cursore: scarico i post letti finora")
                }
                val totale = if (totalDeclared > 0) totalDeclared else merged.size
                if (totalDeclared > merged.size) {
                    notes.add("Il profilo dichiara $totalDeclared post")
                }
                return ProfileScan(
                    Platform.THREADS, username, profilePicUrl, merged,
                    totale, 0, emptyList(), notes,
                    userId = userId,
                    cursor = batch.second,
                    hasNextPage = batch.second != null,
                    accountUsed = false
                )
            }
            notes.add("GraphQL del profilo non riuscito: scarico i post incorporati nella pagina")
        } else {
            notes.add("userID non trovato: scarico i post incorporati nella pagina")
        }
        val distinct = embedded.distinct()
        if (totalDeclared > distinct.size) {
            notes.add("ATTENZIONE: vedo solo ${distinct.size} post ma il profilo ne dichiara ${totalDeclared}: mandami il log")
        }
        notes.add("Threads non ha storie ne' evidenze: qui si scaricano i post e la foto del profilo")
        return ProfileScan(
            Platform.THREADS, username, profilePicUrl, distinct,
            distinct.size, 0, emptyList(), notes,
            accountUsed = false
        )
    }

    /**
     * og:image da una pagina Threads (i due ordini di attributi possibili).
     * v1.2.19: il valore va HTML-unescapato: gli URL dei CDN Instagram hanno
     * le & entizzate (&amp;) e scaricarli cosi' com' fanno beccare un 403
     * (log 01/01: FOTO_PROFILO caduta 3 volte su 3 per colpa dell'URL sporco).
     */
    private fun findOgImage(html: String): String? {
        val url = Regex("""property=["']og:image["'][^>]*content=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""content=["']([^"']+)["'][^>]*property=["']og:image["']""").find(html)?.groupValues?.get(1)
        return url?.let { unescapeHtml(it) }
    }

    private fun fetchThreadsPage(client: OkHttpClient, pageUrl: String, googlebot: Boolean = false): String {
        return runCatching {
            val request = Request.Builder()
                .url(pageUrl)
                .header("User-Agent", if (googlebot) UA_GOOGLEBOT else StealthHttpClient.ua())
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                log("Threads pagina $pageUrl (googlebot=$googlebot): HTTP ${response.code}, ${body.length} byte")
                if (response.isSuccessful) body else ""
            }
        }.getOrDefault("")
    }

    /**
     * I post incorporati nei blocchi JSON della pagina (solo i blocchi con
     * "like_count", cioe' quelli che CONTENGONO post: gli altri si saltano
     * senza sprecare tempo a parserli).
     */
    private fun collectEmbeddedThreadPosts(pagina: String, username: String, out: MutableList<String>) {
        Regex("""<script type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(pagina)
            .forEach { m ->
                val raw = m.groupValues[1]
                if (!raw.contains("like_count")) return@forEach
                // v1.2.19: il blob puo' essere OGGETTO o ARRAY a livello radice
                // (log 01/01: pagina googlebot piena ma 0 post incorporati perche'
                // JSONObject() falliva in silenzio sugli array). Decodifico entrambi.
                val unesc = JsonUtil.unescape(raw)
                val node: Any? = runCatching { JSONObject(unesc) }.getOrNull()
                    ?: runCatching { JSONArray(unesc) }.getOrNull()
                node?.let { collectThreadCodes(it, username, out) }
            }
    }

    /**
     * v1.2.18: UNA pagina di post del profilo Threads via GraphQL CRAWLER
     * (ricetta threads-cli 2026): endpoint /api/graphql, lsd fisso "t", UA
     * Googlebot, flag relay Barcelona nel variables, cursore "after".
     * Ritorna (codici post, cursore prossimo) o null. Prova il doc_id nuovo
     * e, se risponde a vuoto, quello vecchio.
     */
    private fun threadsGraphqlPage(
        client: OkHttpClient,
        userId: String,
        cursor: String?,
        username: String
    ): Pair<List<String>, String?>? {
        // v1.2.21: cascata cached-runtime (TTL 12h) -> hardcodati -> lettura
        // A RUNTIME dai bundle JS della pagina. Il doc_id NON sta nell'HTML:
        // sta nei ~17 bundle JS che la pagina dichiara (ricerca agenttoolworks
        // nov 2026), e si puo' leggere quando serve.
        if (threadsDocIdRuntime != null &&
            System.currentTimeMillis() - threadsDocIdAt > 12L * 60L * 60L * 1000L
        ) {
            log("Threads: doc_id cached $threadsDocIdRuntime scaduto (12 ore): lo butto")
            threadsDocIdRuntime = null
            threadsDocIdAt = 0L
        }
        val candidati = mutableListOf<String>()
        threadsDocIdRuntime?.let { candidati.add(it) }
        candidati.addAll(listOf("33773912952222602", "6232751443445612"))
        for (docId in candidati) {
            val r = threadsGraphqlDoc(client, docId, userId, cursor, username)
            if (r != null) {
                if (threadsDocIdRuntime != docId) {
                    threadsDocIdRuntime = docId
                    threadsDocIdAt = System.currentTimeMillis()
                    log("Threads: doc_id $docId FUNZIONA, me lo ricordo in memoria per 12 ore")
                }
                return r
            }
        }
        log("Threads: tutti i doc_id noti rispondono storti: lo cerco A RUNTIME nei bundle JS della pagina")
        val daBundles = threadsDocIdDaBundles(client, username)
        if (daBundles.isEmpty()) {
            log("Threads bundle: nessun candidato trovato nei bundle")
            return null
        }
        for (docId in daBundles) {
            val r = threadsGraphqlDoc(client, docId, userId, cursor, username)
            if (r != null) {
                threadsDocIdRuntime = docId
                threadsDocIdAt = System.currentTimeMillis()
                log("Threads: doc_id $docId letto dai bundle e FUNZIONA: cached 12 ore")
                return r
            }
        }
        log("Threads bundle: provati ${daBundles.size} candidati, nessuno risponde coi post")
        return null
    }

    /**
     * v1.2.21: cerca il doc_id del GraphQL profilo DENTRO i bundle JS che la
     * pagina Threads dichiara di caricare. GET della pagina profilo come
     * googlebot (se la shell e' vuota, retry da browser), regex src="...js"
     * (max 25 bundle), poi in OGNI bundle: (a) doc_id esplicito
     * (doc_id":"123456789012345678), (b) nome di query tipo
     * Profile...Posts...Query / Profile...Threads...Query col numero lungo
     * (15-20 cifre) entro 3000 caratteri dal nome. Torna i candidati in
     * ordine, PROVATI TUTTI dal chiamante: il primo che risponde coi post
     * viene cachato 12 ore.
     */
    private fun threadsDocIdDaBundles(client: OkHttpClient, username: String): List<String> {
        val out = linkedSetOf<String>()
        val pageUrl = "https://www.threads.com/@$username"
        var pagina = fetchThreadsPage(client, pageUrl, googlebot = true)
        if (pagina.length < 50_000) {
            log("Threads bundle: pagina googlebot vuota (${pagina.length} byte), retry da browser")
            pagina = fetchThreadsPage(client, pageUrl, googlebot = false)
        }
        if (pagina.isBlank()) return emptyList()
        val srcs = Regex("src=\"(https?://[^\"]+\\.js[^\"]*)\"")
            .findAll(pagina).map { it.groupValues[1] }.distinct().take(25).toList()
        log("Threads bundle: ${srcs.size} script dichiarati dalla pagina")
        val nomeQuery = Regex("Profile\\w{0,50}(?:Posts|Threads)\\w{0,40}Query")
        val docIdEsplicito = Regex("doc_id[\"']?\\s*[:=]\\s*[\"']?(\\d{15,20})")
        val numeroLungo = Regex("\\d{15,20}")
        for (src in srcs) {
            val js = runCatching {
                client.newCall(
                    Request.Builder().url(src).header("User-Agent", UA_GOOGLEBOT).build()
                ).execute().use { r -> if (r.isSuccessful) r.body?.string().orEmpty() else "" }
            }.getOrDefault("")
            if (js.isBlank()) continue
            val nome = src.substringAfterLast('/')
            docIdEsplicito.findAll(js).forEach { m ->
                val d = m.groupValues[1]
                if (out.add(d)) log("Threads bundle: doc_id esplicito $d (in $nome)")
            }
            nomeQuery.findAll(js).forEach { mq ->
                val da = mq.range.first
                val daFin = (da - 3000).coerceAtLeast(0)
                val aFin = (da + 3000).coerceAtMost(js.length)
                if (aFin > daFin) {
                    numeroLungo.findAll(js.substring(daFin, aFin)).forEach { mn ->
                        val d = mn.value
                        if (out.add(d)) log("Threads bundle: candidato $d vicino a \"${mq.value}\" (in $nome)")
                    }
                }
            }
        }
        return out.toList()
    }

    private fun threadsGraphqlDoc(
        client: OkHttpClient,
        docId: String,
        userId: String,
        cursor: String?,
        username: String
    ): Pair<List<String>, String?>? {
        val variables = JSONObject().apply {
            put("userID", userId)
            if (!cursor.isNullOrBlank()) put("after", cursor)
            put("__relay_internal__pv__BarcelonaIsLoggedInrelayprovider", false)
            put("__relay_internal__pv__BarcelonaIsInternalUserrelayprovider", false)
            put("__relay_internal__pv__BarcelonaIsCrawlerrelayprovider", true)
            put("__relay_internal__pv__BarcelonaOptionalCookiesEnabledrelayprovider", true)
            put("__relay_internal__pv__BarcelonaIsLoggedOutrelayprovider", true)
        }
        val body = FormBody.Builder()
            .add("lsd", "t")
            .add("doc_id", docId)
            .add("variables", variables.toString())
            .build()
        return runCatching {
            val builder = Request.Builder()
                .url("https://www.threads.com/api/graphql")
                .header("User-Agent", UA_GOOGLEBOT)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("X-FB-LSD", "t")
                .header("X-IG-App-ID", "238260118697367")
                .header("Accept", "*/*")
            client.newCall(builder.post(body).build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                log(
                    "Threads GraphQL doc_id=$docId (cursor=" + (cursor?.take(12) ?: "prima") +
                        "): HTTP ${response.code}, ${text.length} byte, inizio=" + text.take(120).replace("\n", " ")
                )
                if (!response.isSuccessful || !text.trimStart().startsWith("{")) {
                    log("Threads GraphQL: risposta non JSON (muro login?), passo oltre")
                    return@runCatching null
                }
                val dataObj = JSONObject(text).optJSONObject("data")
                if (dataObj == null) {
                    log("Threads GraphQL: niente data nel JSON (doc_id storto?)")
                    return@runCatching null
                }
                val codes = mutableListOf<String>()
                collectThreadItems(dataObj, username, codes)
                if (codes.isEmpty()) {
                    log("Threads GraphQL: 0 post nel batch (doc_id $docId storto o profilo vuoto)")
                    return@runCatching null
                }
                val pi = findPageInfo(dataObj)
                val nextCursor = pi?.first
                log("Threads GraphQL doc_id=$docId: ${codes.size} post, cursor=" + (nextCursor?.take(16) ?: "nessuno"))
                Pair(codes.distinct(), nextCursor)
            }
        }.getOrNull()
    }

    /** I post (thread_items) di QUESTO utente, ovunque siano nell'albero della risposta. */
    private fun collectThreadItems(node: Any, username: String, out: MutableList<String>, depth: Int = 0) {
        if (depth > 30) return
        when (node) {
            is JSONObject -> {
                val items = node.optJSONArray("thread_items")
                if (items != null) {
                    for (i in 0 until items.length()) {
                        val post = items.optJSONObject(i)?.optJSONObject("post") ?: continue
                        val code = post.optString("code").takeIf { it.isNotBlank() && it != "null" } ?: continue
                        val owner = post.optJSONObject("user")?.optString("username")
                            ?.takeIf { it.isNotBlank() && it != "null" }
                        if (owner == null || owner == username) {
                            out.add("https://www.threads.com/@$username/post/$code")
                        }
                    }
                }
                node.keys().asSequence().forEach { k ->
                    val child = node.opt(k) ?: return@forEach
                    if (child is JSONObject || child is JSONArray) collectThreadItems(child, username, out, depth + 1)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val child = node.opt(i) ?: continue
                    if (child is JSONObject || child is JSONArray) collectThreadItems(child, username, out, depth + 1)
                }
            }
        }
    }

    /** page_info {end_cursor, has_next_page} ovunque nell'albero della risposta. */
    private fun findPageInfo(node: Any, depth: Int = 0): Pair<String, Boolean>? {
        if (depth > 30) return null
        when (node) {
            is JSONObject -> {
                val pi = node.optJSONObject("page_info")
                if (pi != null) {
                    val c = pi.optString("end_cursor").takeIf { it.isNotBlank() && it != "null" }
                    if (c != null) return Pair(c, pi.optBoolean("has_next_page", true))
                }
                for (k in node.keys().asSequence()) {
                    val child = node.opt(k) ?: continue
                    if (child is JSONObject || child is JSONArray) {
                        findPageInfo(child, depth + 1)?.let { return it }
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val child = node.opt(i) ?: continue
                    if (child is JSONObject || child is JSONArray) {
                        findPageInfo(child, depth + 1)?.let { return it }
                    }
                }
            }
        }
        return null
    }

    /**
     * Raccoglie i codici dei post dentro i blob JSON di Threads.
     * v1.2.19: i post dentro "thread_items" sono i post del profilo (repost
     * inclusi, come fa threads-cli in parsePostsSSR): NON si filtra per
     * proprietario, altrimenti un blob che struttura "user" diverso butta
     * via tutto (log 01/01: 934KB di pagina e 0 post). Fuori dai
     * thread_items resta il filtro per proprietario.
     */
    private fun collectThreadCodes(node: Any, username: String, out: MutableList<String>, inThreadItems: Boolean = false) {
        when (node) {
            is JSONObject -> {
                val code = node.optString("code").takeIf { it.isNotBlank() && it != "null" }
                val owner = node.optJSONObject("user")?.optString("username")
                    ?.takeIf { it.isNotBlank() && it != "null" }
                if (code != null && (owner == username || inThreadItems)) {
                    out.add("https://www.threads.com/@$username/post/$code")
                }
                node.keys().asSequence().forEach { k ->
                    val child = node.opt(k) ?: return@forEach
                    if (child is JSONObject || child is JSONArray) {
                        collectThreadCodes(child, username, out, inThreadItems || k == "thread_items")
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val child = node.opt(i) ?: continue
                    if (child is JSONObject || child is JSONArray) collectThreadCodes(child, username, out, inThreadItems)
                }
            }
        }
    }

    // ================ Scarico del profilo ================

    /**
     * Scarica TUTTO il profilo dentro la cartella di UN record solo, divisa
     * in sezioni. v1.1.74: PRIMA si paginano TUTTI i post (Instagram col
     * cursore graphql senza tetto, Threads col GraphQL del profilo), POI si
     * scarica. Ritorna (percorsi, falliti "url|motivo", accountUsato). Il
     * callback onProgress parte a ogni elemento per riempire il riquadro in
     * tempo reale (percorsi finora, fatti, totali, falliti).
     */
    suspend fun downloadProfile(
        context: android.content.Context,
        recordId: Long,
        scan: ProfileScan,
        onProgress: suspend (List<String>, Int, Int, Int) -> Unit
    ): Triple<List<String>, List<String>, Boolean> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val engine = ExtractionEngine(app)
        val mediaDir = File(
            File(
                File(app.filesDir, "media"),
                SimpleDateFormat("yyyy-MM-dd", Locale.ITALY).format(Date())
            ),
            recordId.toString()
        )
        val sections = mapOf(
            "posts" to File(mediaDir, "posts"),
            "stories" to File(mediaDir, "stories"),
            "highlights" to File(mediaDir, "highlights"),
            "profile" to File(mediaDir, "profile")
        )
        sections.values.forEach { runCatching { it.mkdirs() } }
        val manifest = File(mediaDir, "done.txt")
        val doneUrls = (if (manifest.exists()) manifest.readLines() else emptyList())
            // v1.2.20: le storie/evidenze dirette si deduplicano per PK
            // (l'URL del CDN cambia ogni giorno, il pk no)
            .filter { it.startsWith("http") || it.startsWith("IGSTORY:") || it.startsWith("IGHIGHLIGHT:") }.toMutableSet()
        val paths = mutableListOf<String>()
        // i file di un giro precedente dello stesso riquadro restano
        sections.values.forEach { dir ->
            dir.listFiles()?.filter { it.isFile }?.forEach { paths.add(it.absolutePath) }
        }

        // ---- PAGINAZIONE COMPLETA dei post PRIMA di scaricare ----
        val postUrls = mutableListOf<String>()
        postUrls.addAll(scan.postUrls)
        var accountUsato = scan.accountUsed
        if (scan.platform == Platform.INSTAGRAM && !scan.userId.isNullOrBlank()) {
            // v1.2.18: cursore "after" del feed GraphQL web (instaloader 4.16)
            val session = InstagramSession.get(app)
            val tokens = fetchIgWebTokens(session)
            if (tokens == null) {
                log("Paginazione IG impossibile (token web mancanti): scarico i ${postUrls.size} post della scansione")
            } else {
                val visti = mutableSetOf<String>()
                visti.addAll(postUrls)
                var cursor = scan.cursor
                var pagina = 0
                while (true) {
                    val more = igPostsPage(session, tokens, scan.username, cursor)
                    if (more == null) {
                        log("Paginazione IG interrotta alla pagina $pagina: scarico i ${postUrls.size} post letti")
                        break
                    }
                    pagina++
                    val nuovi = mutableListOf<String>()
                    collectShortcodes(more.first, nuovi)
                    val inediti = nuovi.filter { it !in visti }
                    if (inediti.isEmpty()) {
                        log("Paginazione IG: pagina $pagina senza post nuovi, stop (${postUrls.size} post totali)")
                        break
                    }
                    postUrls.addAll(inediti)
                    visti.addAll(inediti)
                    log("Paginazione IG: pagina $pagina, +${inediti.size} post (totale ${postUrls.size})")
                    if (!more.third || more.second == null) break
                    cursor = more.second
                    // pace tra le pagine: niente raffica contro il server
                    delay(400)
                }
                log("Paginazione IG finita: ${postUrls.size} post da scaricare")
            }
        } else if (scan.platform == Platform.THREADS && !scan.userId.isNullOrBlank() && scan.cursor != null) {
            // v1.2.18: GraphQL crawler col cursore "after"
            val client = StealthHttpClient.newBuilder().build()
            var cursor = scan.cursor
            val visti = mutableSetOf<String>()
            visti.addAll(postUrls)
            var pagina = 1
            while (cursor != null) {
                val batch = threadsGraphqlPage(client, scan.userId!!, cursor, scan.username)
                if (batch == null) {
                    log("Paginazione Threads interrotta alla pagina $pagina: scarico i ${postUrls.size} post letti")
                    break
                }
                val inediti = batch.first.filter { it !in visti }
                if (inediti.isEmpty()) {
                    log("Paginazione Threads: pagina $pagina senza post nuovi, stop (${postUrls.size} post totali)")
                    break
                }
                postUrls.addAll(inediti)
                visti.addAll(inediti)
                cursor = batch.second
                pagina++
                log("Paginazione Threads: pagina $pagina, +${inediti.size} post (totale ${postUrls.size})")
                if (cursor == null) break
                delay(400)
            }
            log("Paginazione Threads finita: ${postUrls.size} post da scaricare")
        }

        // v1.2.20: un lavoro puo' essere un URL da estrarre (come sempre)
        // oppure un file DIRETTO del CDN (storie/evidenze via GraphQL:
        // URL gia' in mano, niente estrazione). La chiave del manifest e'
        // sempre lavoro.url.
        data class Lavoro(
            val url: String,
            val sezione: String,
            val directUrl: String? = null,
            val directKind: MediaKind? = null,
            val directName: String? = null
        )
        val lavori = mutableListOf<Lavoro>()
        // v1.2.20: STORIE ED EVIDENZE DIRETTE via GraphQL (niente piu'
        // roulette /stories/...: reels_media e' morto e la pagina delle
        // storie non si lascia leggere). Per ogni item: URL del CDN gia'
        // in mano. Se una query non risponde, il lavoro vecchio resta
        // come fallback.
        val lavoriDiretti = mutableListOf<Lavoro>()
        if (scan.platform == Platform.INSTAGRAM && !scan.userId.isNullOrBlank()) {
            val session = InstagramSession.get(app)
            val tokens = fetchIgWebTokens(session)
            if (tokens == null) {
                log("Storie via GraphQL impossibili (token web mancanti): resto sulla via vecchia")
            } else {
                val storie = fetchStoryItems(session, tokens, scan.userId!!)
                if (storie == null) {
                    log("Storie via GraphQL senza risposta: provo la via vecchia durante lo scarico")
                } else {
                    for (i in 0 until storie.length()) {
                        val item = storie.optJSONObject(i) ?: continue
                        val pkItem = item.optString("pk").takeIf { it.isNotBlank() && it != "null" } ?: continue
                        val pair = storyMediaUrl(item) ?: continue
                        lavoriDiretti.add(Lavoro("IGSTORY:" + pkItem, "stories", pair.first, pair.second, "storia_" + pkItem))
                    }
                    log("Storie via GraphQL: " + storie.length() + " item, " + lavoriDiretti.size + " con URL diretto")
                }
                for (h in scan.highlights) {
                    val hItems = fetchStoryItems(session, tokens, h.id)
                    if (hItems == null) {
                        log("Evidenza '" + h.title + "' non leggibile via GraphQL: provo la via vecchia")
                        lavoriDiretti.add(Lavoro("https://www.instagram.com/stories/highlights/" + h.id.removePrefix("highlight:") + "/", "highlights"))
                    } else {
                        var aggiunti = 0
                        for (i in 0 until hItems.length()) {
                            val item = hItems.optJSONObject(i) ?: continue
                            val pkItem = item.optString("pk").takeIf { it.isNotBlank() && it != "null" } ?: continue
                            val pair = storyMediaUrl(item) ?: continue
                            val nome = (h.title + "_" + pkItem).replace(Regex("[^A-Za-z0-9_.-]"), "_")
                            lavoriDiretti.add(Lavoro("IGHIGHLIGHT:" + h.id + ":" + pkItem, "highlights", pair.first, pair.second, nome))
                            aggiunti++
                        }
                        log("Evidenza '" + h.title + "' via GraphQL: " + hItems.length() + " item, " + aggiunti + " con URL diretto")
                    }
                }
            }
        }
        // v1.2.19 (richiesta di Ale): la FOTO PROFILO e' il PRIMO file del
        // giro, non l'ultima della coda
        if (!scan.profilePicUrl.isNullOrBlank()) {
            lavori.add(Lavoro("FOTO_PROFILO", "profile"))
        }
        postUrls.forEach { lavori.add(Lavoro(it, "posts")) }
        // v1.2.18: il conteggio storie via API e' morto: da loggati le
        // storie si provano SEMPRE, se non ce ne sono non conta come fallimento
        val storieBestEffort = scan.storyCount < 0
        val storieDirette = lavoriDiretti.any { it.sezione == "stories" && it.directUrl != null }
        if (storieDirette) {
            lavori.addAll(lavoriDiretti)
        } else {
            if (scan.storyCount > 0 || (storieBestEffort && accountUsato && scan.platform == Platform.INSTAGRAM)) {
                lavori.add(Lavoro("https://www.instagram.com/stories/" + scan.username + "/", "stories"))
            }
            lavori.addAll(lavoriDiretti)
        }

        val failures = mutableListOf<String>()
        var fatti = 0
        val total = lavori.size
        suspend fun segnala() { onProgress(paths.toList(), fatti, total, failures.size) }

        for (lavoro in lavori) {
            if (lavoro.url in doneUrls) { fatti++; segnala(); continue }
            try {
                val files = if (lavoro.url == "FOTO_PROFILO") {
                    scaricaFotoProfiloSeCambia(app, scan.profilePicUrl!!, sections.getValue("profile"))
                } else if (lavoro.directUrl != null) {
                    // v1.2.20: URL del CDN gia' in mano (storia/evidenza via
                    // GraphQL): scarico diretto, niente estrazione
                    scaricaDiretto(app, recordId, lavoro.directUrl!!, lavoro.directKind, lavoro.directName, sections.getValue(lavoro.sezione))
                } else {
                    val extracted = engine.extractDirect(lavoro.url)
                    if (extracted.usedAccount) accountUsato = true
                    scaricaEstratti(app, recordId, extracted, sections.getValue(lavoro.sezione))
                }
                if (files.isEmpty()) {
                    if (lavoro.url == "FOTO_PROFILO") {
                        // v1.2.21: avatar invariato: niente di nuovo, NON e'
                        // un fallimento, il riquadro resta com'e'
                        fatti++
                        segnala()
                        continue
                    }
                    throw IllegalStateException("nessun file dal metodo di estrazione")
                }
                // v1.2.21: dedup difensivo (crash "Key already used"): lo
                // stesso path non entra MAI due volte in localPaths
                for (fp in files) if (!paths.contains(fp)) paths.add(fp)
                if (lavoro.url != "FOTO_PROFILO") {
                    runCatching { manifest.appendText(lavoro.url + "\n") }
                    doneUrls.add(lavoro.url)
                }
                log("OK " + lavoro.sezione + ": +" + files.size + " file (" + lavoro.url.take(80) + ")")
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                throw ce
            } catch (e: Exception) {
                val motivo = (e.message ?: e.javaClass.simpleName).replace("\n", " ").take(140)
                // storie best-effort: profilo senza storie attive NON e' un fallimento
                if (lavoro.sezione == "stories" && storieBestEffort &&
                    motivo.lowercase().contains("nessuna storia")
                ) {
                    log("Storie: nessuna storia attiva adesso (normale), proseguo senza contarlo come fallito")
                } else {
                    failures.add(lavoro.url + "|" + motivo)
                    log("FALLITO (" + lavoro.sezione + ") " + lavoro.url.take(80) + ": " + motivo)
                }
            }
            fatti++
            segnala()
            // pace tra un elemento e l'altro: niente raffica contro i server
            delay(300)
        }

        // un giro di RIPROVA dei falliti (Threads idrata a intermittenza:
        // oggi non idrata, domani si')
        if (failures.isNotEmpty()) {
            log("Riprovo i " + failures.size + " falliti")
            val daRiprovare = failures.toList()
            failures.clear()
            for (entry in daRiprovare) {
                val url = entry.substringBefore("|")
                if (url == "FOTO_PROFILO" || url in doneUrls) continue
                try {
                    val lav = lavoriDiretti.firstOrNull { it.url == url }
                    val files = if (lav?.directUrl != null) {
                        scaricaDiretto(app, recordId, lav!!.directUrl!!, lav.directKind, lav.directName, sections.getValue(lav.sezione))
                    } else {
                        val extracted = engine.extractDirect(url)
                        if (extracted.usedAccount) accountUsato = true
                        scaricaEstratti(app, recordId, extracted, sections.getValue(sezioneDi(url)))
                    }
                    if (files.isEmpty()) throw IllegalStateException("nessun file dal metodo di estrazione")
                    // v1.2.21: dedup difensivo anche qui
                    for (fp in files) if (!paths.contains(fp)) paths.add(fp)
                    runCatching { manifest.appendText(url + "\n") }
                    doneUrls.add(url)
                    log("RECUPERATO al retry: " + url.take(80))
                } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    failures.add(entry)
                }
                delay(300)
            }
            segnala()
        }
        // v1.1.74 (richiesta di Ale): metadata del profilo come i post
        // normali: cosa c'e' nelle sezioni e se e' stato usato il SUO account
        runCatching {
            val meta = File(mediaDir, "metadata.txt")
            meta.writeText(
                buildString {
                    appendLine("Profilo: @" + scan.username + " (" + scan.platform.name.lowercase() + ")")
                    appendLine("Post letti: " + postUrls.size)
                    appendLine("Storie: " + if (scan.storyCount >= 0) scan.storyCount.toString() else "provate durante lo scarico")
                    appendLine("Evidenze: " + scan.highlights.size)
                    appendLine("Il tuo account: " + if (accountUsato) "USATO per scaricare" else "non usato (tutto anonimo)")
                    appendLine("Elementi non scaricati: " + failures.size)
                },
                Charsets.UTF_8
            )
        }
        Triple(paths.toList(), failures.toList(), accountUsato)
    }

    private fun sezioneDi(url: String): String = when {
        url.contains("/stories/highlights/") -> "highlights"
        url.contains("/stories/") -> "stories"
        else -> "posts"
    }

    /**
     * v1.2.21 (crash "Key already used" sul post profilo): l'avatar si
     * riscarica SOLO se e' CAMBIATO davvero (confronto md5). Se il file
     * c'e' gia' e l'md5 e' uguale ritorna emptyList (niente di nuovo, NON
     * e' un fallimento): il riquadro non si ritrova MAI due volte lo stesso
     * path in localPaths. Se e' cambiato, il nuovo SOSTITUISCE il vecchio.
     */
    private suspend fun scaricaFotoProfiloSeCambia(
        app: android.content.Context,
        url: String,
        dir: File
    ): List<String> {
        val dest = File(dir, "profilo.jpg")
        val md5Vecchio = if (dest.exists()) md5OfFile(dest) else null
        val tmp = File(dir, "profilo_nuovo.jpg")
        val saved = MediaDownloader.download(url, tmp, kind = MediaKind.PHOTO) { }
        return if (saved.length() > 100) {
            val md5Nuovo = md5OfFile(saved)
            if (md5Vecchio != null && md5Vecchio == md5Nuovo) {
                runCatching { saved.delete() }
                log("Foto profilo invariata (md5 uguale): tengo quella che c'e' gia'")
                emptyList()
            } else {
                if (dest.exists()) runCatching { dest.delete() }
                if (!saved.renameTo(dest)) {
                    saved.copyTo(dest, overwrite = true)
                    runCatching { saved.delete() }
                }
                log("Foto profilo " + (if (md5Vecchio != null) "CAMBIATA: sostituita" else "nuova") + " (" + dest.length() + " byte)")
                listOf(dest.absolutePath)
            }
        } else {
            runCatching { saved.delete() }
            if (dest.exists()) {
                log("Foto profilo nuova non scaricabile: tengo quella vecchia")
                emptyList()
            } else {
                throw IllegalStateException("foto profilo non scaricabile")
            }
        }
    }

    private fun md5OfFile(f: File): String {
        val md = java.security.MessageDigest.getInstance("MD5")
        java.io.FileInputStream(f).use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * v1.2.20: scarico DIRETTO di un URL del CDN (storie/evidenze via
     * GraphQL): il file esce gia' col nome giusto nella sezione giusta,
     * con la miniatura per i video.
     */
    private suspend fun scaricaDiretto(
        app: android.content.Context,
        recordId: Long,
        url: String,
        kind: MediaKind?,
        nome: String?,
        dir: File
    ): List<String> {
        val dest = File(dir, nome ?: System.currentTimeMillis().toString())
        val saved = MediaDownloader.download(url, dest, kind = kind) { }
        if (saved.length() < 100) {
            runCatching { saved.delete() }
            return emptyList()
        }
        if (kind == MediaKind.VIDEO) {
            val thumb = File(
                File(File(app.filesDir, "thumbs"), recordId.toString()),
                saved.nameWithoutExtension + ".jpg"
            )
            runCatching { ThumbnailGenerator.generate(saved, thumb, true) }
        }
        return listOf(saved.absolutePath)
    }

    private suspend fun scaricaEstratti(
        app: android.content.Context,
        recordId: Long,
        extracted: ExtractedContent,
        dir: File
    ): List<String> {
        val out = mutableListOf<String>()
        val base = System.currentTimeMillis()
        extracted.media.forEachIndexed { index, item ->
            val rawUrl = item.url.trim()
            val safeUrl = when {
                rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
                rawUrl.startsWith("//") -> "https:" + rawUrl
                else -> "https://" + rawUrl
            }
            try {
                val ext = MediaDownloader.extensionFor(safeUrl, null, item.kind)
                val dest = File(dir, base.toString() + "_" + (index + 1) + "." + ext)
                val saved = MediaDownloader.download(safeUrl, dest, kind = item.kind) { }
                if (saved.length() < 100) {
                    runCatching { saved.delete() }
                    return@forEachIndexed
                }
                out.add(saved.absolutePath)
                if (item.kind == MediaKind.VIDEO) {
                    val thumb = File(
                        File(File(app.filesDir, "thumbs"), recordId.toString()),
                        saved.nameWithoutExtension + ".jpg"
                    )
                    runCatching { ThumbnailGenerator.generate(saved, thumb, true) }
                }
            } catch (e: Exception) {
                log("Media fallito (" + safeUrl.take(80) + "): " + (e.message ?: e.javaClass.simpleName))
            }
        }
        return out
    }
}
