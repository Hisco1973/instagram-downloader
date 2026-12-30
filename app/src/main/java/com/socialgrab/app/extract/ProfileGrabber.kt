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
    /** v1.1.74: token LSD pubblico della pagina Threads (per il GraphQL) */
    val lsdToken: String? = null,
    /** v1.1.74: la lettura del profilo ha girato con i cookie di Ale? */
    val accountUsed: Boolean = false
)

/**
 * v1.1.73 (richiesta di Ale): il grabber del PROFILO INTERO. Un profilo =
 * UN riquadro solo nell'app, coi file divisi in sezioni (posts/, stories/,
 * highlights/, profile/). v1.1.74: la SCANSIONE legge solo la prima pagina
 * (conteggi + cursore, veloce), il DOWNLOAD pagina tutto il profilo col
 * cursore. Il manifest done.txt nella cartella del record ricorda cosa e'
 * gia' arrivato: un nuovo giro sullo stesso riquadro aggiunge solo i post
 * nuovi e riprova i falliti.
 */
object ProfileGrabber {

    private const val UA_GOOGLEBOT =
        "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

    private fun log(msg: String) = AppLogger.log("PROFILO", msg)

    /** Scorre il link del profilo e legge la prima pagina + i conteggi. */
    suspend fun scan(context: android.content.Context, url: String): ProfileScan {
        val username = LinkParser.profileUsername(url)
            ?: throw ExtractionException("Non riesco a capire di che profilo si tratta dal link")
        val platform = if (url.contains("threads.")) Platform.THREADS else Platform.INSTAGRAM
        log("Scansione profilo @$username (${platform.name.lowercase()}): prima pagina + conteggi, il resto lo leggo nello scarico")
        return if (platform == Platform.THREADS) scanThreads(username) else scanInstagram(context, username)
    }

    // ================ Instagram ================

    /**
     * v1.1.74: scansione VELOCE (richiesta di Ale: "se un profilo ha 1000
     * post non e' che ti fermi a 30... ma il dialog deve uscire subito"):
     * si legge SOLO la prima pagina (24 post col cursore), il totale
     * DICHIARATO dal profilo finisce nel dialog e la paginazione completa
     * la fa il download con pk + cursore, senza tetto di pagine.
     */
    private fun scanInstagram(context: android.content.Context, username: String): ProfileScan {
        val session = InstagramSession.get(context)
        val notes = mutableListOf<String>()
        val user = fetchWebProfileInfo(session, username)
            ?: throw ExtractionException(
                "Instagram non serve i dati di @$username (profilo privato, nome sbagliato o blocco temporaneo)"
            )
        val pk = user.optString("pk").takeIf { it.isNotBlank() && it != "null" }
            ?: throw ExtractionException("Profilo @$username letto ma senza id interno: riprova tra poco")
        val picRaw = user.opt("profile_pic_url_hd")
        val profilePicUrl = when (picRaw) {
            is String -> picRaw.takeIf { it.startsWith("http") }
            is JSONObject -> picRaw.optString("url").takeIf { it.startsWith("http") }
            else -> user.optString("profile_pic_url").takeIf { it.startsWith("http") }
        }
        val timeline = user.optJSONObject("edge_owner_to_timeline_media")
        val totalPosts = timeline?.optInt("count", -1) ?: -1
        val postUrls = mutableListOf<String>()
        var cursor: String? = null
        var hasNext = false
        timeline?.optJSONArray("edges")?.let { collectShortcodes(it, postUrls) }
        timeline?.optJSONObject("page_info")?.let { pi ->
            hasNext = pi.optBoolean("has_next_page", false)
            cursor = pi.optString("end_cursor").takeIf { it.isNotBlank() && it != "null" }
        }
        if (totalPosts > postUrls.size) {
            notes.add(
                "Il profilo dichiara $totalPosts post: li leggo TUTTI durante il download (la scansione resta veloce)"
            )
        }
        val storyCount = if (session.isLoggedIn()) countStories(session, pk) else -1
        if (storyCount < 0) {
            notes.add("Le storie si vedono solo col login: per averle accedi una volta da Impostazioni")
        }
        val highlights = fetchHighlights(session, pk)
        return ProfileScan(
            Platform.INSTAGRAM, username, profilePicUrl, postUrls.distinct(),
            totalPosts, storyCount, highlights, notes,
            userId = pk,
            cursor = cursor,
            hasNextPage = hasNext,
            accountUsed = session.isLoggedIn()
        )
    }

    /** Dati del profilo via web_profile_info (come fa il browser). */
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
                log("web_profile_info @$username: HTTP ${response.code}, ${body.length} byte")
                if (!response.isSuccessful) return@runCatching null
                if (body.isBlank() || body.trimStart().startsWith("<")) return@runCatching null
                JSONObject(body).optJSONObject("data")?.optJSONObject("user")
            }
        }.getOrNull()
    }

    private fun collectShortcodes(edges: JSONArray, out: MutableList<String>) {
        for (i in 0 until edges.length()) {
            val node = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
            val code = node.optString("shortcode").takeIf { it.isNotBlank() && it != "null" } ?: continue
            out.add("https://www.instagram.com/p/$code/")
        }
    }

    /**
     * Pagina successiva dei post del profilo (graphql, come fa il browser).
     * v1.1.74: niente piu' tetto di 30 pagine: la chiama il download finche'
     * il profilo ha post nuovi (guardia anti-loop: cursore ripetuto o zero
     * post nuovi = stop).
     */
    private fun fetchPostsPage(
        session: InstagramSession,
        pk: String,
        cursor: String
    ): Triple<JSONArray, String?, Boolean>? {
        val csrf = session.rawCookies()?.split(";")
            ?.firstOrNull { it.trim().startsWith("csrftoken=") }
            ?.substringAfter("=")
        val variables = buildString {
            append("{")
            append("\"id\":\"").append(pk).append("\",")
            append("\"first\":24,")
            append("\"after\":\"").append(cursor).append("\"")
            append("}")
        }
        val body = FormBody.Builder()
            .add("av", "0")
            .add("fb_api_caller_class", "RelayModern")
            .add("fb_api_req_friendly_name", "PolarisProfilePostsSectionConnectionQuery")
            .add("server_timestamps", "true")
            .add("variables", variables)
            .add("doc_id", "8845808585989612")
            .build()
        return runCatching {
            val builder = Request.Builder()
                .url("https://www.instagram.com/api/graphql")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Origin", "https://www.instagram.com")
                .header("Referer", "https://www.instagram.com/")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("X-FB-Friendly-Name", "PolarisProfilePostsSectionConnectionQuery")
                .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
                .header("X-ASBD-ID", "359341")
                .header("Accept", "*/*")
            if (!csrf.isNullOrBlank()) builder.header("X-CSRFToken", csrf)
            session.client.newCall(builder.post(body).build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                log("Paginazione post: HTTP ${response.code}, ${text.length} byte")
                if (!response.isSuccessful || !text.trimStart().startsWith("{")) return@runCatching null
                val media = JSONObject(text).optJSONObject("data")
                    ?.optJSONObject("user")
                    ?.optJSONObject("edge_owner_to_timeline_media")
                    ?: return@runCatching null
                val edges = media.optJSONArray("edges") ?: JSONArray()
                val pi = media.optJSONObject("page_info")
                Triple(
                    edges,
                    pi?.optString("end_cursor")?.takeIf { it.isNotBlank() && it != "null" },
                    pi?.optBoolean("has_next_page", false) ?: false
                )
            }
        }.getOrNull()
    }

    /** Quante storie attive ha il profilo (serve il login; -1 = non si sa). */
    private fun countStories(session: InstagramSession, pk: String): Int {
        return runCatching {
            val request = Request.Builder()
                .url("https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=$pk")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Dest", "empty")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "*/*")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "https://www.instagram.com/")
                .build()
            session.client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                log("reels_media (conteggio storie): HTTP ${response.code}, ${body.length} byte")
                if (!response.isSuccessful || !body.trimStart().startsWith("{")) return@runCatching -1
                val reels = JSONObject(body).optJSONObject("reels") ?: return@runCatching -1
                val reel = reels.optJSONObject(pk)
                    ?: reels.keys().asSequence().firstOrNull()?.let { reels.optJSONObject(it) }
                reel?.optJSONArray("items")?.length() ?: -1
            }
        }.getOrNull() ?: -1
    }

    /** Le cartelle di evidenze del profilo (highlights tray). */
    private fun fetchHighlights(session: InstagramSession, pk: String): List<ProfileHighlightInfo> {
        return runCatching {
            val request = Request.Builder()
                .url("https://www.instagram.com/api/v1/highlights/$pk/highlights_tray/")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-Mode", "cors")
                .header("Sec-Fetch-Dest", "empty")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Accept", "*/*")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .header("X-IG-App-ID", StealthHttpClient.IG_APP_ID)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "https://www.instagram.com/")
                .build()
            session.client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                log("highlights_tray: HTTP ${response.code}, ${body.length} byte")
                if (!response.isSuccessful || !body.trimStart().startsWith("{")) return@runCatching emptyList()
                val tray = JSONObject(body).optJSONArray("tray") ?: return@runCatching emptyList()
                val out = mutableListOf<ProfileHighlightInfo>()
                for (i in 0 until tray.length()) {
                    val t = tray.optJSONObject(i) ?: continue
                    val id = t.optString("id").takeIf { it.isNotBlank() && it != "null" } ?: continue
                    val title = t.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: "Evidenza"
                    val n = t.optJSONArray("items")?.length() ?: 0
                    out.add(ProfileHighlightInfo(id, title, n))
                }
                out
            }
        }.getOrNull() ?: emptyList()
    }

    // ================ Threads ================

    /**
     * v1.1.74: la paginazione ?page=N di Threads era FINTA (dal log di Ale:
     * 30 pagine IDENTICHE da ~978KB, il server ignora il parametro). Ora si
     * usa il GraphQL di Threads (ricetta del progetto go-threads): POST
     * https://www.threads.com/graphql/query col doc_id del profilo, ANONIMO
     * (zero cookie di Ale). La scansione legge il primo batch + il cursore;
     * il download pagina col cursore finche' Threads lo serve.
     */
    /**
     * v1.2.0 (report .74 di Ale: "mi dice 22 post ma ne sono di piu'"): FIX
     * userID. Threads nasconde i JSON nella pagina HTML-escaped
     * (&quot;userID&quot;), le regex a virgolette nude non matchavano NIENTE
     * e la scansione finiva ai soli ~22 post precaricati nella pagina del
     * Googlebot, senza cursore e senza paginazione. Ora il userID (e il
     * post_count dichiarato) si cercano nel testo grezzo E in quello
     * unescaped, e se non basta anche nella pagina Googlebot (che porta il
     * profilo intero precaricato): con lo userID in mano la GraphQL paga
     * TUTTI i post del profilo.
     */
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

    private fun scanThreads(username: String): ProfileScan {
        val client = StealthHttpClient.newBuilder().build()
        val notes = mutableListOf<String>()
        // 1) pagina del profilo (browser): userID + token LSD + foto profilo
        val html = fetchThreadsPage(client, "https://www.threads.com/@$username")
        val profilePicUrl = Regex("""property=["']og:image["'][^>]*content=["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)
        val lsd = Regex("""LSD",\[\],\{"token":"([^"]+)"""")
            .find(html)?.groupValues?.get(1)
        // FIX v1.2.0: il userID si cerca anche nel testo UNESCAPED (i JSON di
        // Threads arrivano con &quot; al posto delle virgolette)
        val unesc = unescapeHtml(html)
        var userId = findThreadsUserId(html) ?: findThreadsUserId(unesc)
        var totalDeclared = Regex(""""post_count":(\d+)"""").find(unesc)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        var daDove = "pagina browser"
        // 2) se il userID non c'e' nella pagina del browser, si prova la pagina
        // Googlebot: porta il profilo intero precaricato (~979KB di JSON)
        var htmlBot: String? = null
        if (userId == null) {
            htmlBot = fetchThreadsPage(client, "https://www.threads.com/@$username", googlebot = true)
            val unescBot = unescapeHtml(htmlBot)
            userId = findThreadsUserId(htmlBot) ?: findThreadsUserId(unescBot)
            if (totalDeclared <= 0) {
                totalDeclared = Regex(""""post_count":(\d+)"""").find(unescBot)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            }
            daDove = "pagina googlebot"
        }
        log(
            "Threads @$username: userID=" + (userId ?: "NON TROVATO") + " ($daDove)" +
                ", LSD=" + (if (lsd.isNullOrBlank()) "non trovato" else "ok") +
                ", og:image=" + (if (profilePicUrl.isNullOrBlank()) "no" else "si'") +
                (if (totalDeclared > 0) ", post dichiarati=$totalDeclared" else "")
        )
        // 3) GraphQL del profilo (batch dei post + cursore): serve lo userID
        if (userId != null) {
            val batch = threadsGraphqlPage(client, userId, lsd, null, username)
            if (batch != null && batch.first.isNotEmpty()) {
                if (batch.second != null) {
                    notes.add("Il resto dei post lo leggo col cursore durante il download")
                } else {
                    notes.add("Threads non ha servito il cursore: scarico i post letti finora")
                }
                val totale = if (totalDeclared > 0) totalDeclared else batch.first.size
                if (totalDeclared > batch.first.size) {
                    notes.add("Il profilo dichiara $totalDeclared post")
                }
                return ProfileScan(
                    Platform.THREADS, username, profilePicUrl, batch.first.distinct(),
                    totale, 0, emptyList(), notes,
                    userId = userId,
                    cursor = batch.second,
                    hasNextPage = batch.second != null,
                    lsdToken = lsd,
                    accountUsed = false
                )
            }
            notes.add("GraphQL del profilo non riuscito: leggo i post incorporati nella pagina")
        } else {
            notes.add("userID non trovato nemmeno col Googlebot: leggo i post incorporati nella pagina")
        }
        // 4) fallback: i blocchi JSON incorporati nelle pagine che abbiamo
        val postUrls = mutableListOf<String>()
        for (pagina in listOfNotNull(html, htmlBot)) {
            Regex("""<script type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(pagina)
                .forEach { m ->
                    runCatching { JSONObject(JsonUtil.unescape(m.groupValues[1])) }.getOrNull()
                        ?.let { collectThreadCodes(it, username, postUrls) }
                }
        }
        val distinct = postUrls.distinct()
        if (totalDeclared > distinct.size) {
            notes.add("ATTENZIONE: vedo solo ${distinct.size} post nella pagina ma il profilo ne dichiara ${totalDeclared}: senza userID non riesco a paginarli, mandami il log")
        }
        notes.add("Threads non ha storie ne' evidenze: qui si scaricano i post e la foto del profilo")
        return ProfileScan(
            Platform.THREADS, username, profilePicUrl, distinct,
            distinct.size, 0, emptyList(), notes,
            accountUsed = false
        )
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
     * UNA pagina di post del profilo Threads via GraphQL (ANONIMA: nessun
     * cookie di Ale, solo i token pubblici della pagina). Ritorna
     * (codici post, cursore prossimo) o null. Il cursore si cerca tra
     * page_info / paging / end_cursor: quello che il server serve, il log
     * dice tutto per correggere al prossimo giro.
     */
    private fun threadsGraphqlPage(
        client: OkHttpClient,
        userId: String,
        lsd: String?,
        cursor: String?,
        username: String
    ): Pair<List<String>, String?>? {
        val variables = buildString {
            append("{\"userID\":\"").append(userId).append("\"")
            if (!cursor.isNullOrBlank()) {
                append(",\"cursor\":\"").append(cursor).append("\"")
            }
            append("}")
        }
        val body = FormBody.Builder()
            .add("lsd", lsd.orEmpty())
            .add("variables", variables)
            .add("doc_id", "6232751443445612")
            .build()
        return runCatching {
            val builder = Request.Builder()
                .url("https://www.threads.com/graphql/query")
                .header("User-Agent", StealthHttpClient.ua())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Origin", "https://www.threads.com")
                .header("Referer", "https://www.threads.com/")
                .header("X-IG-App-ID", "238260118697367")
                .header("X-ASBD-ID", "359341")
                .header("X-FB-Friendly-Name", "BarcelonaProfileThreadsTabQuery")
                .header("Accept", "*/*")
            if (!lsd.isNullOrBlank()) builder.header("X-FB-LSD", lsd)
            client.newCall(builder.post(body).build()).execute().use { response ->
                val text = response.body?.string().orEmpty()
                log(
                    "Threads GraphQL (cursor=" + (cursor?.take(12) ?: "prima") + "): HTTP ${response.code}, " +
                        "${text.length} byte, inizio=" + text.take(200).replace("\n", " ")
                )
                if (!response.isSuccessful || !text.trimStart().startsWith("{")) return@runCatching null
                val mediaData = JSONObject(text).optJSONObject("data")?.optJSONObject("mediaData")
                    ?: return@runCatching null
                val codes = mutableListOf<String>()
                val threads = mediaData.optJSONArray("threads") ?: JSONArray()
                for (i in 0 until threads.length()) {
                    val thread = threads.optJSONObject(i) ?: continue
                    val items = thread.optJSONArray("thread_items") ?: continue
                    for (j in 0 until items.length()) {
                        val post = items.optJSONObject(j)?.optJSONObject("post") ?: continue
                        val code = post.optString("code").takeIf { it.isNotBlank() && it != "null" } ?: continue
                        val owner = post.optJSONObject("user")?.optString("username")
                            ?.takeIf { it.isNotBlank() && it != "null" }
                        if (owner == null || owner == username) {
                            codes.add("https://www.threads.com/@$username/post/$code")
                        }
                    }
                }
                // il cursore: quello che il server serve (page_info, paging,
                // end_cursor, next_cursor): tutto nel log per la prossima corsa
                var nextCursor: String? = null
                val pi = mediaData.optJSONObject("page_info")
                if (pi != null) {
                    nextCursor = pi.optString("end_cursor").takeIf { it.isNotBlank() && it != "null" }
                    log("Threads GraphQL page_info: chiavi=" + pi.keys().asSequence().joinToString(","))
                }
                val paging = mediaData.optJSONObject("paging")
                if (paging != null) {
                    log("Threads GraphQL paging: chiavi=" + paging.keys().asSequence().joinToString(","))
                    if (nextCursor == null) {
                        nextCursor = (paging.optString("end_cursor").takeIf { it.isNotBlank() && it != "null" }
                            ?: paging.optString("cursors").let { c ->
                                Regex(""""after":"([^"]+)"""").find(c)?.groupValues?.get(1)
                            })
                    }
                }
                if (nextCursor == null) {
                    nextCursor = Regex(""""end_cursor":"([^"]+)"""").find(text)?.groupValues?.get(1)
                }
                log("Threads GraphQL: ${codes.size} post, cursor=" + (nextCursor?.take(16) ?: "nessuno"))
                Pair(codes, nextCursor)
            }
        }.getOrNull()
    }

    /** Raccoglie i codici dei post di QUESTO utente dentro i blob JSON di Threads. */
    private fun collectThreadCodes(node: Any, username: String, out: MutableList<String>) {
        when (node) {
            is JSONObject -> {
                val code = node.optString("code").takeIf { it.isNotBlank() && it != "null" }
                val owner = node.optJSONObject("user")?.optString("username")
                    ?.takeIf { it.isNotBlank() && it != "null" }
                if (code != null && owner == username) {
                    out.add("https://www.threads.com/@$username/post/$code")
                }
                node.keys().asSequence().forEach { k ->
                    val child = node.opt(k) ?: return@forEach
                    if (child is JSONObject || child is JSONArray) collectThreadCodes(child, username, out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val child = node.opt(i) ?: continue
                    if (child is JSONObject || child is JSONArray) collectThreadCodes(child, username, out)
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
            .filter { it.startsWith("http") }.toMutableSet()
        val paths = mutableListOf<String>()
        // i file di un giro precedente dello stesso riquadro restano
        sections.values.forEach { dir ->
            dir.listFiles()?.filter { it.isFile }?.forEach { paths.add(it.absolutePath) }
        }

        // ---- v1.1.74: PAGINAZIONE COMPLETA dei post PRIMA di scaricare ----
        val postUrls = mutableListOf<String>()
        postUrls.addAll(scan.postUrls)
        var accountUsato = scan.accountUsed
        if (scan.hasNextPage && !scan.userId.isNullOrBlank()) {
            log("Pagino TUTTI i post del profilo (niente tetto di pagine)...")
            if (scan.platform == Platform.INSTAGRAM) {
                val session = InstagramSession.get(app)
                var cursor = scan.cursor
                val visti = mutableSetOf<String>()
                visti.addAll(postUrls)
                var pagina = 1
                while (cursor != null) {
                    val more = fetchPostsPage(session, scan.userId!!, cursor)
                    if (more == null) {
                        log("Paginazione IG interrotta alla pagina $pagina: scarico i ${postUrls.size} post letti")
                        break
                    }
                    val nuovi = mutableListOf<String>()
                    collectShortcodes(more.first, nuovi)
                    val inediti = nuovi.filter { it !in visti }
                    if (inediti.isEmpty()) {
                        log("Paginazione IG: pagina $pagina senza post nuovi, stop (${postUrls.size} post totali)")
                        break
                    }
                    postUrls.addAll(inediti)
                    visti.addAll(inediti)
                    cursor = more.second
                    pagina++
                    log("Paginazione IG: pagina $pagina, +${inediti.size} post (totale ${postUrls.size})")
                    if (cursor == null) break
                    // pace tra le pagine: niente raffica contro il server
                    delay(400)
                }
            } else {
                val client = StealthHttpClient.newBuilder().build()
                var cursor = scan.cursor
                val visti = mutableSetOf<String>()
                visti.addAll(postUrls)
                var pagina = 1
                while (cursor != null) {
                    val batch = threadsGraphqlPage(client, scan.userId!!, scan.lsdToken, cursor, scan.username)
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
            }
            log("Paginazione finita: ${postUrls.size} post da scaricare")
        }

        data class Lavoro(val url: String, val sezione: String)
        val lavori = mutableListOf<Lavoro>()
        postUrls.forEach { lavori.add(Lavoro(it, "posts")) }
        if (scan.storyCount > 0) {
            lavori.add(Lavoro("https://www.instagram.com/stories/" + scan.username + "/", "stories"))
        }
        scan.highlights.forEach { h ->
            lavori.add(Lavoro("https://www.instagram.com/stories/highlights/" + h.id + "/", "highlights"))
        }
        if (!scan.profilePicUrl.isNullOrBlank()) {
            lavori.add(Lavoro("FOTO_PROFILO", "profile"))
        }

        val failures = mutableListOf<String>()
        var fatti = 0
        val total = lavori.size
        suspend fun segnala() { onProgress(paths.toList(), fatti, total, failures.size) }

        for (lavoro in lavori) {
            if (lavoro.url in doneUrls) { fatti++; segnala(); continue }
            try {
                val files = if (lavoro.url == "FOTO_PROFILO") {
                    scaricaFotoProfilo(app, scan.profilePicUrl!!, sections.getValue("profile"))
                } else {
                    val extracted = engine.extractDirect(lavoro.url)
                    if (extracted.usedAccount) accountUsato = true
                    scaricaEstratti(app, recordId, extracted, sections.getValue(lavoro.sezione))
                }
                if (files.isEmpty()) throw IllegalStateException("nessun file dal metodo di estrazione")
                paths.addAll(files)
                if (lavoro.url != "FOTO_PROFILO") {
                    runCatching { manifest.appendText(lavoro.url + "\n") }
                    doneUrls.add(lavoro.url)
                }
                log("OK " + lavoro.sezione + ": +" + files.size + " file (" + lavoro.url.take(80) + ")")
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                throw ce
            } catch (e: Exception) {
                val motivo = (e.message ?: e.javaClass.simpleName).replace("\n", " ").take(140)
                failures.add(lavoro.url + "|" + motivo)
                log("FALLITO (" + lavoro.sezione + ") " + lavoro.url.take(80) + ": " + motivo)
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
                    val extracted = engine.extractDirect(url)
                    if (extracted.usedAccount) accountUsato = true
                    val files = scaricaEstratti(app, recordId, extracted, sections.getValue(sezioneDi(url)))
                    if (files.isEmpty()) throw IllegalStateException("nessun file dal metodo di estrazione")
                    paths.addAll(files)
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
                    appendLine("Storie: " + if (scan.storyCount >= 0) scan.storyCount.toString() else "non lette (serve il login)")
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

    private suspend fun scaricaFotoProfilo(
        app: android.content.Context,
        url: String,
        dir: File
    ): List<String> {
        val dest = File(dir, "profilo.jpg")
        val saved = MediaDownloader.download(url, dest, kind = MediaKind.PHOTO) { }
        return if (saved.length() > 100) {
            listOf(saved.absolutePath)
        } else {
            runCatching { saved.delete() }
            emptyList()
        }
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
