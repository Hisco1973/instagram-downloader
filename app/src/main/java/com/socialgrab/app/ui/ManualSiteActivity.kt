package com.socialgrab.app.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentEntity
import com.socialgrab.app.data.ContentType
import com.socialgrab.app.download.AddFilesHelper
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * v1.1.57 (direttiva di Ale, letterale): "mettimi un altro pulsante che mi
 * apre la lista dei siti, io clicco e esce la webview dentro l'app con il
 * link copiato negli appunti, uso io la pagina e quando escono le foto e i
 * video e clicco su download dentro la webview tu mi metti il file dentro
 * al post".
 *
 * Flusso:
 * 1. Pulsante "Siti a mano" nel riquadro del post -> questa Activity.
 * 2. Lista dei siti di download (quelli gia' usati dal fallback, ordinati
 *    per il tipo di contenuto del post) + campo per un sito a scelta.
 * 3. Tap su un sito -> il link del post finisce negli APPUNTI e si apre
 *    la WebView DENTRO l'app: Ale incolla, clicca, naviga come vuole.
 * 4. OGNI media che passa dalla WebView viene catturato:
 *    - click su un link che punta al file (navigazione bloccata e URL preso)
 *    - download veri (DownloadListener)
 *    - richieste di rete verso i CDN (scontent/snapcdn/rapidcdn/ecc.)
 *    - risposte delle API del sito (hook fetch/XHR, come il fallback)
 * 5. Ogni URL catturato viene scaricato SUBITO e agganciato al post
 *    (AddFilesHelper.addCapturedUrls): il riquadro si riempie da solo,
 *    la Home si aggiorna perche' osserva il database.
 */
class ManualSiteActivity : ComponentActivity() {

    companion object {
        const val EXTRA_RECORD_ID = "recordId"
    }

    /** Un sito della lista: label, URL da aprire, valore da incollare. */
    private data class SiteChoice(val label: String, val url: String, val value: String)

    private var recordId: Long = -1
    private val capturedKeys = Collections.synchronizedSet(LinkedHashSet<String>())
    private val destroyed = AtomicBoolean(false)
    private var addedCount by mutableStateOf(0)
    private var webViewRef: WebView? = null
    private var currentSiteHost: String? = null
    private var currentSiteLabel: String = ""

    // ------------------------------------------------------------------ UI

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        recordId = intent.getLongExtra(EXTRA_RECORD_ID, -1)
        AppLogger.log("MANUALE", "Siti a mano: apertura per il post #$recordId")
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Screen()
                }
            }
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        webViewRef?.let { w -> runCatching { w.stopLoading(); w.destroy() } }
        webViewRef = null
        super.onDestroy()
    }

    @Composable
    private fun Screen() {
        var entity by remember { mutableStateOf<ContentEntity?>(null) }
        var site by remember { mutableStateOf<SiteChoice?>(null) }
        LaunchedEffect(Unit) {
            entity = SocialGrabApp.get().repository.getById(recordId)
            if (entity == null) {
                toast("Post non trovato nell'archivio")
                finish()
            }
        }
        val e = entity ?: run {
            Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(24.dp))
                CircularProgressIndicator()
            }
            return
        }
        val current = site
        // FIX v1.1.59 (richiesta di Ale): il tasto indietro (o il gesto
        // laterale Samsung) DENTRO un sito non chiude piu' l'Activity:
        // torna alla lista dei siti. Dalla lista il back chiude, come prima.
        BackHandler(enabled = current != null) {
            site = null
            webViewRef = null
        }
        if (current == null) {
            SiteListScreen(
                url = e.originalUrl,
                type = e.contentType,
                link = cleanLink(e.originalUrl),
                username = storyUsername(e.originalUrl),
                onPick = { choice ->
                    copyToClipboard(choice.value)
                    currentSiteHost = hostOf(choice.url)
                    currentSiteLabel = choice.label
                    site = choice
                }
            )
        } else {
            SiteWebScreen(
                site = current,
                addedCount = addedCount,
                onBack = { site = null; webViewRef = null },
                onDone = { finish() },
                onCopy = { copyToClipboard(current.value) }
            )
        }
    }

    /** Fase 1: la lista dei siti + campo per un sito a scelta. */
    @Composable
    private fun SiteListScreen(
        url: String,
        type: ContentType,
        link: String,
        username: String?,
        onPick: (SiteChoice) -> Unit
    ) {
        var custom by remember { mutableStateOf("") }
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text("Siti di download a mano", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(
                "Scegli un sito: il link del post va negli appunti, tu lo incolli e usi la pagina come al solito. " +
                    "Ogni foto o video che scarichi dalla WebView finisce automaticamente nel post.",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.height(4.dp))
            Text("Link: $link", style = MaterialTheme.typography.bodySmall, color = Color(0xFF9E9EA8))
            Spacer(Modifier.height(12.dp))
            LazyColumn(
                modifier = Modifier.fillMaxWidth().let { it.weight(1f) },
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(sitesFor(url, type, link, username)) { s ->
                    Card(Modifier.fillMaxWidth().clickable { onPick(s) }) {
                        Column(Modifier.padding(14.dp)) {
                            Text(s.label, fontWeight = FontWeight.SemiBold)
                            Text(s.url, style = MaterialTheme.typography.bodySmall, color = Color(0xFF9E9EA8))
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = custom,
                    onValueChange = { custom = it },
                    modifier = Modifier.fillMaxWidth().let { it.weight(1f) },
                    label = { Text("Altro sito (URL)") },
                    singleLine = true
                )
                Button(onClick = {
                    val c = custom.trim()
                    if (c.startsWith("http")) onPick(SiteChoice(c, c, link))
                }) { Text("Vai") }
            }
        }
    }

    /** Fase 2: barra di controllo + WebView del sito scelto. */
    @Composable
    private fun SiteWebScreen(
        site: SiteChoice,
        addedCount: Int,
        onBack: () -> Unit,
        onDone: () -> Unit,
        onCopy: () -> Unit
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(16.dp))
                    Text(" Siti")
                }
                Text(
                    site.label,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.fillMaxWidth().let { it.weight(1f) },
                    maxLines = 1
                )
                if (addedCount > 0) {
                    Text("$addedCount file ✓", color = Color(0xFF22C55E), style = MaterialTheme.typography.labelMedium)
                }
                TextButton(onClick = onCopy) { Text("Copia link") }
                TextButton(onClick = onDone) { Text("Fatto") }
            }
            key(site.url) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().let { it.weight(1f) },
                    factory = { ctx -> makeWebView(ctx, site) }
                )
            }
        }
    }

    // ------------------------------------------------------- WebView + cattura

    @SuppressLint("SetJavaScriptEnabled")
    private fun makeWebView(ctx: Context, site: SiteChoice): WebView {
        webViewRef?.let { old -> runCatching { old.stopLoading(); old.destroy() } }
        val wv = WebView(ctx)
        webViewRef = wv
        wv.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = StealthHttpClient.UA_CHROME_MOBILE
        }
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url.toString()
                if (!u.startsWith("http")) return true
                // Click su un link che punta DIRETTAMENTE al file: non si
                // naviga (la pagina con l'hook resterebbe viva), l'URL si
                // prende e il file lo scarica l'app nel post
                if (isCdnMedia(u) || isSiteDownloadUrl(u, currentSiteHost)) {
                    capture(u, "click")
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                // v1.1.58 (direttiva di Ale): NIENTE più cattura passiva:
                // la pagina carica loghi, loader, banner e pixel pubblicitari
                // e la cattura "rete" li scaricava tutti nel post. Si cattura
                // SOLO quando Ale clicca download: nel DownloadListener qui
                // sotto e in shouldOverrideUrlLoading (click su un link che
                // punta al file).
                return null
            }

            override fun onPageFinished(view: WebView, url: String) {
                AppLogger.log("MANUALE", "Pagina caricata: $url")
            }
        }
        // Il download VERO (Content-Disposition): l'URL finisce nel post
        wv.setDownloadListener { dlUrl, _, _, mime, _ ->
            val u = dlUrl.orEmpty()
            if (u.isNotEmpty()) capture(u, "download", mime)
        }
        wv.loadUrl(site.url)
        return wv
    }

    /**
     * Cattura un URL media: dedup sul percorso, download SUBITO e aggancio
     * al post. Chiamabile da qualunque thread (i callback WebView girano
     * anche su thread in background).
     */
    private fun capture(rawUrl: String, via: String, mime: String? = null) {
        val u = rawUrl.trim()
        if (!u.startsWith("http")) return
        if (mime != null) {
            // download esplicito di Ale: vale quasi tutto, ma se il sito
            // scarica un PDF o chissa' cosa lo si lascia andare
            val m = mime.lowercase()
            val looksMedia = m.startsWith("video") || m.startsWith("image") ||
                isCdnMedia(u) || isSiteDownloadUrl(u, currentSiteHost)
            if (!looksMedia) {
                val nq = u.lowercase().substringBefore('?')
                val extOk = listOf(".mp4", ".m4v", ".mov", ".webm", ".jpg", ".jpeg", ".png", ".webp", ".gif")
                    .any { nq.endsWith(it) }
                if (!extOk) return
            }
        }
        val key = u.substringBefore('?').lowercase()
        if (!capturedKeys.add(key)) return
        AppLogger.log("MANUALE", "Media catturato ($via): " + u.take(140))
        lifecycleScope.launch {
            val n = AddFilesHelper.addCapturedUrls(this@ManualSiteActivity, recordId, listOf(u), currentSiteLabel)
            if (n > 0) {
                addedCount += n
                toast("File aggiunto al post ✓ (totale: $addedCount)")
            } else {
                toast("Il file non è arrivato (vedi il log)")
            }
        }
    }

    // ------------------------------------------------------------- filtri

    private fun hostOf(u: String): String? =
        try { java.net.URI(u).host?.lowercase() } catch (e: Exception) { null }

    /** URL che punta a un media vero (CDN noti o file con estensione media). */
    private fun isCdnMedia(u: String): Boolean {
        val l = u.lowercase()
        if (!l.startsWith("http")) return false
        if (l.contains("/rsrc.php") || l.contains("static.cdninstagram") || l.contains("/t39.") ||
            l.contains("s150x150") || l.contains("s320x320") || l.contains("profile_pic") ||
            l.contains("rapidcdn.app/thumb") || l.contains("_rsc=") ||
            l.contains("google") || l.contains("doubleclick") || l.contains("gstatic") ||
            l.contains("googletagmanager") || l.contains("analytics") || l.contains("facebook.com/tr") ||
            l.contains("fonts.") || l.contains("recaptcha") || l.contains("hcaptcha") || l.contains("cloudflare") ||
            l.contains("sharethis") || l.contains("/pixel") || l.contains("sa.gif") ||
            l.contains("/ads") || l.contains("/ad-") || l.contains("/_next/") ||
            l.contains("/static/") || l.contains("/assets/") || l.contains("/imgs/") ||
            l.contains("/icons/") || l.contains("/loader") || l.contains("/overlay")
        ) return false
        val noQuery = l.substringBefore('?')
        if (noQuery.endsWith(".woff") || noQuery.endsWith(".woff2") || noQuery.endsWith(".ttf") ||
            noQuery.endsWith(".otf") || noQuery.endsWith(".eot") || noQuery.endsWith(".svg") ||
            noQuery.endsWith(".css") || noQuery.endsWith(".js") || noQuery.endsWith(".html")
        ) return false
        // v1.1.58: i CDN si cercano nel PERCORSO (noQuery), non nell'URL
        // intero: i token URL-encodati dentro le query contengono i nomi
        // dei CDN e facevano passare i pixel pubblicitari (sharethis)
        if (listOf("cdninstagram", "scontent", "fbcdn", "snapcdn", "rapidcdn", "byteoversea", "tiktokcdn", "fna.fbcdn")
                .any { noQuery.contains(it) }) return true
        val fileName = noQuery.substringAfterLast('/', "")
        if (listOf("logo", "icon", "favicon", "sprite", "placeholder", "banner", "avatar", "default", "step_", "app")
                .any { fileName.contains(it) }) return false
        return listOf(".mp4", ".m4v", ".mov", ".webm", ".jpg", ".jpeg", ".png", ".webp", ".gif")
            .any { noQuery.endsWith(it) }
    }

    /** URL del DOMINIO del sito che parla di download (es. /download?file=). */
    private fun isSiteDownloadUrl(u: String, siteHost: String?): Boolean {
        if (siteHost == null) return false
        val uh = hostOf(u) ?: return false
        if (uh != siteHost && !uh.endsWith("." + siteHost)) return false
        val lower = u.lowercase()
        val noQuery = lower.substringBefore('?')
        // v1.1.58: gli asset statici del sito non sono mai download (il
        // /_next/static/media/ di snapgram passava per il segmento "media")
        if (noQuery.contains("/_next/") || noQuery.contains("/static/") || noQuery.contains("/assets/")) return false
        if (noQuery.endsWith(".css") || noQuery.endsWith(".js") || noQuery.endsWith(".woff") ||
            noQuery.endsWith(".woff2") || noQuery.endsWith(".svg") || noQuery.endsWith(".png") ||
            noQuery.endsWith(".jpg") || noQuery.endsWith(".webp")
        ) {
            // asset statici del sito: solo se il path parla di download
            val p = noQuery.substringAfter("://").substringAfter('/', "")
            if (!p.contains("download") && !p.contains("/dl/")) return false
        }
        val path = noQuery.substringAfter("://").substringAfter('/', "")
        val segs = path.split('/').filter { it.isNotEmpty() }
        val idx = segs.indexOfFirst {
            it == "download" || it == "dl" || it == "media" || it == "file" ||
                it == "proxy" || it == "get" || it == "result"
        }
        if (idx < 0) return false
        val hasAfter = idx < segs.size - 1
        val q = lower.substringAfter('?', "")
        val hasContentQuery = listOf("file=", "url=", "link=", "video=", "u=", "id=").any { q.contains(it) }
        return hasAfter || hasContentQuery
    }

    // -------------------------------------------------------------- dati

    /** Link pulito dai parametri di tracking (knvt e amici). */
    private fun cleanLink(url: String): String {
        val l = url.trim()
        return if (l.contains("instagram.com") || l.contains("threads.com") || l.contains("threads.net"))
            l.substringBefore('?') else l
    }

    /** Nome utente dalle storie /stories/<utente>/... (per storysaver). */
    private fun storyUsername(url: String): String? {
        Regex("""/stories/([A-Za-z0-9._]+)""").find(url)?.let {
            val u = it.groupValues[1]
            if (u.equals("highlights", ignoreCase = true)) return null
            return u
        }
        return null
    }

    /**
     * v1.1.58 (direttiva di Ale): PRIMA i siti giusti per il tipo di post,
     * POI sotto TUTTI gli altri.
     */
    private fun sitesFor(url: String, type: ContentType, link: String, username: String?): List<SiteChoice> {
        val user = username ?: link
        val primary: List<SiteChoice> = when {
            url.contains("threads.com") || url.contains("threads.net") -> listOf(
                SiteChoice("savethread.app", "https://savethread.app/", link),
                SiteChoice("threadsvid.com", "https://threadsvid.com/", link),
                SiteChoice("threadsdownloader.com", "https://www.threadsdownloader.com/", link),
                SiteChoice("snapthread.io", "https://snapthread.io/en2", link)
            )
            url.contains("tiktok.com") -> listOf(
                SiteChoice("snapgram.io (TikTok)", "https://www.snapgram.io/tiktok-downloader/", link)
            )
            type == ContentType.STORY -> listOf(
                SiteChoice("storysaver.net (storie)", "https://www.storysaver.net/en", user),
                SiteChoice("saveclip.app (storie)", "https://saveclip.app/en8", link),
                SiteChoice("snapgram.io (storie)", "https://www.snapgram.io/instagram-story-downloader/", link),
                SiteChoice("storiesig.com (storie)", "https://storiesig.com/", user)
            )
            type == ContentType.HIGHLIGHT -> listOf(
                SiteChoice("storysaver.net (evidenze)", "https://www.storysaver.net/en/download-instagram-story", user),
                SiteChoice("snapgram.io (evidenze)", "https://www.snapgram.io/instagram-highlights-downloader/", link),
                SiteChoice("saveclip.app (evidenze)", "https://saveclip.app/en8", link)
            )
            type == ContentType.VIDEO -> listOf(
                SiteChoice("saveclip.app (reel)", "https://saveclip.app/en8", link),
                SiteChoice("snapgram.io (reel)", "https://www.snapgram.io/instagram-reels-downloader/", link)
            )
            else -> listOf(
                SiteChoice("saveclip.app (post)", "https://saveclip.app/en8", link),
                SiteChoice("storysaver.net (post)", "https://www.storysaver.net/en/download-instagram-videos", link),
                SiteChoice("snapgram.io (foto post)", "https://www.snapgram.io/instagram-photo-downloader/", link),
                SiteChoice("snapgram.io (video post)", "https://www.snapgram.io/instagram-video-downloader/", link)
            )
        }
        // v1.1.58 (direttiva di Ale): sotto quelli giusti, TUTTI gli altri
        val all = listOf(
            SiteChoice("saveclip.app", "https://saveclip.app/en8", link),
            SiteChoice("storysaver.net (post)", "https://www.storysaver.net/en/download-instagram-videos", link),
            SiteChoice("storysaver.net (storie, per nome utente)", "https://www.storysaver.net/en", user),
            SiteChoice("snapgram.io (foto post)", "https://www.snapgram.io/instagram-photo-downloader/", link),
            SiteChoice("snapgram.io (video post)", "https://www.snapgram.io/instagram-video-downloader/", link),
            SiteChoice("snapgram.io (reel)", "https://www.snapgram.io/instagram-reels-downloader/", link),
            SiteChoice("snapgram.io (storie)", "https://www.snapgram.io/instagram-story-downloader/", link),
            SiteChoice("snapgram.io (evidenze)", "https://www.snapgram.io/instagram-highlights-downloader/", link),
            SiteChoice("snapgram.io (TikTok)", "https://www.snapgram.io/tiktok-downloader/", link),
            SiteChoice("storiesig.com (storie)", "https://storiesig.com/", user),
            SiteChoice("snapinsta.ai (storie)", "https://snapinsta.ai/it/instagram-story-download", link),
            SiteChoice("savethread.app (Threads)", "https://savethread.app/", link),
            SiteChoice("threadsvid.com (Threads)", "https://threadsvid.com/", link),
            SiteChoice("threadsdownloader.com (Threads)", "https://www.threadsdownloader.com/", link),
            SiteChoice("snapthread.io (Threads)", "https://snapthread.io/en2", link)
        )
        return primary + all.filter { o -> primary.none { it.url == o.url } }
    }

    private fun copyToClipboard(text: String) {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("SocialGrab", text))
            toast("Link copiato: incollalo nel sito")
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
