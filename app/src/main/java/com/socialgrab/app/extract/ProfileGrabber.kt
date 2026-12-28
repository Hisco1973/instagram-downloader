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
 */
data class ProfileScan(
    val platform: Platform,
    val username: String,
    val profilePicUrl: String?,
    val postUrls: List<String>,
    val totalPosts: Int,
    val storyCount: Int,
    val highlights: List<ProfileHighlightInfo>,
    val notes: List<String>
)

/**
 * v1.1.73 (richiesta di Ale): il grabber del PROFILO INTERO. Un profilo =
 * UN riquadro solo nell'app, coi file divisi in sezioni (posts/, stories/,
 * highlights/, profile/). Prima la SCANSIONE (quanti post, storie, evidenze,
 * foto profilo: i numeri finiscono nel dialog), poi lo scarico. Il manifest
 * done.txt nella cartella del record ricorda cosa e' gia' arrivato: un nuovo
 * giro sullo stesso riquadro aggiunge solo i post nuovi e riprova i falliti.
 */
object ProfileGrabber {

    private const val MAX_PAGES = 30
    private const val UA_GOOGLEBOT =
        "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

    private fun log(msg: String) = AppLogger.log("PROFILO", msg)

    /** Scorre il link del profilo e legge tutto quello che si vede. */
    suspend fun scan(context: android.content.Context, url: String): ProfileScan {
        val username = LinkParser.profileUsername(url)
            ?: throw ExtractionException("Non riesco a capire di che profilo si tratta dal link")
        val platform = if (url.contains("threads.")) Platform.THREADS else Platform.INSTAGRAM
        log("Scansione profilo @$username (${platform.name.lowercase()})")
        return if (platform == Platform.THREADS) scanThreads(username) else scanInstagram(context, username)
    }

    // ================ Instagram ================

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
        var page = 0
        while (hasNext && cursor != null && page < MAX_PAGES) {
            page++
            val more = fetchPostsPage(session, pk, cursor!!)
            if (more == null) {
                notes.add("Paginazione interrotta: raggiunti " + postUrls.size + " post, scarico quelli")
                break
            }
            val before = postUrls.size
            collectShortcodes(more.first, postUrls)
            if (postUrls.size == before) break
            cursor = more.second
            hasNext = more.third
        }
        if (totalPosts > postUrls.size) {
            notes.add("Il profilo dichiara $totalPosts post, la paginazione ne ha raggiunti ${postUrls.size}: scarico quelli")
        }
        val storyCount = if (session.isLoggedIn()) countStories(session, pk) else -1
        if (storyCount < 0) {
            notes.add("Le storie si vedono solo col login: per averle accedi una volta da Impostazioni")
        }
        val highlights = fetchHighlights(session, pk)
        return ProfileScan(
            Platform.INSTAGRAM, username, profilePicUrl, postUrls.distinct(),
            totalPosts, storyCount, highlights, notes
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

    /** Pagina successiva dei post del profilo (graphql, come fa il browser). */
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
            .add("fb_api_req_friendly_name", "PolarisProfilePostsGridSectionConnectionQuery")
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
                .header("X-FB-Friendly-Name", "PolarisProfilePostsGridSectionConnectionQuery")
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

    private fun scanThreads(username: String): ProfileScan {
        val client = StealthHttpClient.newBuilder().build()
        val postUrls = mutableListOf<String>()
        var profilePicUrl: String? = null
        var page = 1
        while (page <= MAX_PAGES) {
            val pageUrl = if (page == 1) {
                "https://www.threads.com/@$username"
            } else {
                "https://www.threads.com/@$username?page=$page"
            }
            val html = runCatching {
                val request = Request.Builder()
                    .url(pageUrl)
                    .header("User-Agent", UA_GOOGLEBOT)
                    .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                    .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                    .build()
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    log("Threads @$username pagina $page: HTTP ${response.code}, ${body.length} byte")
                    if (!response.isSuccessful) "" else body
                }
            }.getOrDefault("")
            if (html.isBlank()) break
            if (profilePicUrl == null) {
                profilePicUrl = Regex("""property=["']og:image["'][^>]*content=["']([^"']+)["']""")
                    .find(html)?.groupValues?.get(1)
            }
            val before = postUrls.size
            Regex("""<script type="application/json"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
                .findAll(html)
                .forEach { m ->
                    runCatching { JSONObject(JsonUtil.unescape(m.groupValues[1])) }.getOrNull()
                        ?.let { collectThreadCodes(it, username, postUrls) }
                }
            if (postUrls.size == before) break
            page++
        }
        val distinct = postUrls.distinct()
        return ProfileScan(
            Platform.THREADS, username, profilePicUrl, distinct,
            distinct.size, 0, emptyList(),
            listOf("Threads non ha storie ne' evidenze: qui si scaricano i post e la foto del profilo")
        )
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
     * in sezioni. Ritorna (percorsi, falliti "url|motivo"). Il callback
     * onProgress parte a ogni elemento per riempire il riquadro in tempo
     * reale (percorsi finora, fatti, totali, falliti).
     */
    suspend fun downloadProfile(
        context: android.content.Context,
        recordId: Long,
        scan: ProfileScan,
        onProgress: suspend (List<String>, Int, Int, Int) -> Unit
    ): Pair<List<String>, List<String>> = withContext(Dispatchers.IO) {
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

        data class Lavoro(val url: String, val sezione: String)
        val lavori = mutableListOf<Lavoro>()
        scan.postUrls.forEach { lavori.add(Lavoro(it, "posts")) }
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
        Pair(paths.toList(), failures.toList())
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
