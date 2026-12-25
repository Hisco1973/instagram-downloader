package com.socialgrab.app.download

import android.content.Context
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.extract.ExtractionEngine
import com.socialgrab.app.extract.MediaItem
import com.socialgrab.app.extract.MediaKind
import com.socialgrab.app.extract.SiteFallback
import com.socialgrab.app.util.ThumbnailGenerator
import java.io.File
import java.io.IOException

/**
 * v1.1.52 (richiesta di Ale: "aggiungi link clicca qui" nel riquadro): aggiunge
 * file a un POST GIA' ESISTENTE partendo da link incollati a mano. I link
 * possono essere:
 * - FILE DIRETTI (i CDN scontent con .mp4/.jpg/.webp, o qualunque URL di
 *   file): scaricati a muso duro, con fino a 3 giri completi di retry (ogni
 *   giro ha gia' dentro i retry con header da browser del downloader per le
 *   foto CDN che arrivano a corpo vuoto)
 * - LINK DI POST/STORIE/REEL INTERI (instagram.com/p/, /reel/, /stories/,
 *   threads.com/@user/post, tiktok): passano dal motore di estrazione
 *   COMPLETO (nativo + WebView + siti di download) e finiscono nel riquadro
 *   TUTTI i file che escono
 *
 * Resoconto PER LINK: Ale vuole sapere QUALE link non e' riuscito e perche'
 * ("se anche 1 di quei link non dovesse funzionare, io lo voglio sapere").
 * Il supporto .webp e' totale: il downloader riconosce gia' l'estensione dal
 * Content-Type o dall'URL, le miniature usano Coil che su Android decodifica
 * il webp nativamente, la galleria lo salva come image/webp.
 */
object AddFilesHelper {

    /** Esito di un singolo link incollato. */
    data class LinkResult(
        val url: String,
        val ok: Boolean,
        val filesAdded: Int,
        val error: String? = null
    )

    private fun log(msg: String) = AppLogger.log("ADDFILES", msg)

    /** Un link e' di POST/STORIA se punta a una PAGINA di contenuto, non a un file. */
    private fun isPostLink(url: String): Boolean {
        val clean = url.substringBefore('?').lowercase()
        val fileExt = listOf(".mp4", ".webm", ".mov", ".jpg", ".jpeg", ".png", ".webp", ".gif")
        if (fileExt.any { clean.contains(it) }) return false
        return (clean.contains("instagram.com") &&
            (clean.contains("/p/") || clean.contains("/reel/") ||
                clean.contains("/stories/") || clean.contains("/tv/") ||
                clean.contains("/share/") || clean.contains("/s/"))) ||
            clean.contains("threads.com") || clean.contains("threads.net") ||
            clean.contains("tiktok.com")
    }

    private fun kindForUrl(url: String): MediaKind? {
        val clean = url.substringBefore('?').lowercase()
        return when {
            clean.contains(".mp4") || clean.contains(".webm") || clean.contains(".mov") -> MediaKind.VIDEO
            clean.contains(".jpg") || clean.contains(".jpeg") || clean.contains(".png") ||
                clean.contains(".webp") || clean.contains(".gif") -> MediaKind.PHOTO
            else -> null
        }
    }

    /** Nome file libero nella cartella del post (add_1, add_2, ...). */
    private fun freeDest(mediaDir: File, ext: String): File {
        var n = 1
        while (true) {
            val taken = mediaDir.listFiles()?.any { it.nameWithoutExtension == "add_$n" } ?: false
            if (!taken) return File(mediaDir, "add_$n.$ext")
            n++
        }
    }

    private fun isVideoFile(f: File): Boolean =
        f.extension.equals("mp4", true) || f.extension.equals("webm", true)

    /**
     * v1.1.53 (bug del link Telegram): se il "file" scaricato e' in realta'
     * una PAGINA WEB (il link t.me restituiva l'HTML del canale, che finiva
     * nel post come add_1.bin vuoto), lo scarto subito invece di riempire il
     * post di spazzatura.
     */
    private fun looksLikeHtml(f: File): Boolean {
        if (!f.exists() || f.length() == 0L) return false
        return runCatching {
            f.inputStream().use { ins ->
                val head = ByteArray(512)
                val n = ins.read(head)
                if (n <= 0) return@use false
                val s = String(head, 0, n, Charsets.ISO_8859_1).trim().lowercase()
                s.startsWith("<!doctype html") || s.startsWith("<html") ||
                    (s.contains("<head") && s.contains("<title"))
            }
        }.getOrDefault(false)
    }

    /** Miniatura leggera per i video aggiunti (come fa il worker). */
    private fun makeThumb(saved: File, thumbsDir: File) {
        if (isVideoFile(saved)) {
            runCatching {
                ThumbnailGenerator.generate(saved, File(thumbsDir, saved.nameWithoutExtension + ".jpg"), true)
            }
        }
    }

    /**
     * Scarica [urls] e li aggancia al record [recordId]. [onProgress] riceve
     * il testo di avanzamento per il dialog. Ritorna il resoconto per link.
     */
    suspend fun addFiles(
        context: Context,
        recordId: Long,
        urls: List<String>,
        onProgress: (String) -> Unit = {}
    ): List<LinkResult> {
        val app = context.applicationContext as SocialGrabApp
        val repo = app.repository
        val entity = repo.getById(recordId)
            ?: return urls.map { LinkResult(it, false, 0, "post non trovato nell'archivio") }
        val mediaDir = File(File(app.filesDir, "media"), recordId.toString())
        mediaDir.mkdirs()
        val thumbsDir = File(File(app.filesDir, "thumbs"), recordId.toString())
        thumbsDir.mkdirs()
        log("Aggiunta manuale di ${urls.size} link al post #$recordId (${entity.author.ifBlank { entity.originalUrl.take(60) }})")
        val results = mutableListOf<LinkResult>()
        val added = mutableListOf<String>()
        for ((i, raw) in urls.withIndex()) {
            val url = raw.trim()
            if (url.isBlank()) continue
            onProgress("Link ${i + 1}/${urls.size}: ${url.take(50)}...")
            val filesBefore = added.size
            var err: String? = null
            try {
                if (isPostLink(url)) {
                    log("Link ${i + 1}: POST completo, estrazione col motore: $url")
                    val engine = ExtractionEngine(app)
                    val content = engine.extractDirect(url)
                    added.addAll(saveExtracted(content.media, mediaDir, thumbsDir))
                } else {
                    log("Link ${i + 1}: file diretto: ${url.take(120)}")
                    // v1.1.52 (richiesta di Ale: "un link diretto lo devi
                    // scaricare per forza 800000%"): fino a 3 giri COMPLETI,
                    // ogni giro ha gia' dentro i retry con header da browser
                    // del downloader (le foto CDN Instagram a corpo vuoto)
                    var lastErr: Exception? = null
                    var done = false
                    for (round in 1..3) {
                        try {
                            val kind = kindForUrl(url)
                            val ext = MediaDownloader.extensionFor(url, null, kind)
                            val dest = freeDest(mediaDir, ext)
                            val saved = MediaDownloader.download(url, dest, kind = kind) { }
                            if (saved.length() >= 100 && looksLikeHtml(saved)) {
                                runCatching { saved.delete() }
                                log("  scartato: il link restituisce una PAGINA WEB, non un file")
                                lastErr = IOException("questo link non e' un file, e' una pagina web")
                                break
                            }
                            if (saved.length() >= 100) {
                                added.add(saved.absolutePath)
                                makeThumb(saved, thumbsDir)
                                log("  + file ${saved.name} (${saved.length()} byte, giro $round)")
                                done = true
                                break
                            }
                            runCatching { saved.delete() }
                            lastErr = IOException("il CDN ha risposto 200 ma con corpo vuoto")
                        } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            lastErr = e
                        }
                    }
                    if (!done) throw (lastErr ?: IOException("download non riuscito"))
                }
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                throw ce
            } catch (e: Exception) {
                err = e.message?.take(200) ?: e.javaClass.simpleName
                log("  FALLITO: $err")
            }
            results.add(
                if (err == null) LinkResult(url, true, added.size - filesBefore)
                else LinkResult(url, false, 0, err)
            )
        }
        // Aggancio al record: MERGE dei path (i file gia' presenti restano),
        // e un post in ERRORE che riceve file si "riempie": diventa salvato
        if (added.isNotEmpty()) {
            mergeIntoRecord(app, recordId, added, thumbsDir)
        }
        val okCount = results.count { it.ok }
        log("Resoconto: $okCount link OK (${added.size} file aggiunti), ${results.size - okCount} falliti")
        return results
    }

    /** Scarica i media di un'estrazione nella cartella del post (con thumb). */
    private suspend fun saveExtracted(
        media: List<MediaItem>,
        mediaDir: File,
        thumbsDir: File
    ): MutableList<String> {
        val added = mutableListOf<String>()
        for (item in media) {
            val ext = MediaDownloader.extensionFor(item.url, null, item.kind)
            val dest = freeDest(mediaDir, ext)
            val saved = MediaDownloader.download(item.url, dest, kind = item.kind) { }
            if (saved.length() >= 100) {
                added.add(saved.absolutePath)
                makeThumb(saved, thumbsDir)
                log("  + file ${saved.name} (${saved.length()} byte)")
            } else {
                runCatching { saved.delete() }
                log("  file quasi vuoto scartato: ${item.url.take(80)}")
            }
        }
        return added
    }

    /** MERGE dei file aggiunti nel record: i vecchi restano, l'errore si pulisce. */
    private suspend fun mergeIntoRecord(
        app: SocialGrabApp,
        recordId: Long,
        added: List<String>,
        thumbsDir: File
    ) {
        val repo = app.repository
        val current = repo.getById(recordId) ?: return
        val newPaths = (current.localPaths + added).distinct()
        val hasFiles = newPaths.any { !it.endsWith("metadata.txt") }
        val newStatus = if (hasFiles && current.status != ContentStatus.SAVED_LOCALLY) {
            log("Il post passa a SALVATO: ${added.size} file aggiunti")
            ContentStatus.SAVED_LOCALLY
        } else current.status
        // Thumb del post: se manca o punta a un video, generala dal primo file aggiunto
        var thumb = current.thumbnailPath
        if (thumb == null || thumb.endsWith(".mp4") || thumb.endsWith(".webm") || !File(thumb).exists()) {
            val cover = File(thumbsDir, "cover.jpg")
            if (!cover.exists()) {
                val firstAdded = File(added.first())
                runCatching { ThumbnailGenerator.generate(firstAdded, cover, isVideoFile(firstAdded)) }
            }
            if (cover.exists()) thumb = cover.absolutePath
        }
        repo.updateExtraction(
            recordId, newStatus,
            if (newStatus == ContentStatus.SAVED_LOCALLY) null else current.errorMessage,
            newPaths, thumb, current.contentType, current.caption, current.author,
            current.postedAt, current.likes, current.viaExternal
        )
        log("Record #$recordId aggiornato: ${newPaths.size} file totali in archivio")
    }

    /**
     * v1.1.53 (direttiva di Ale: pulsante "Prova coi siti" nel riquadro):
     * lancia DIRETTAMENTE i siti di download (storysaver.net, snapgram.io,
     * saveclip.app) sul link originale di QUESTO post e aggiunge al riquadro
     * TUTTI i file che trovano. Vale per i post nuovi e per quelli gia'
     * in archivio.
     */
    suspend fun addFromSites(
        context: Context,
        recordId: Long,
        onProgress: (String) -> Unit = {}
    ): LinkResult {
        val app = context.applicationContext as SocialGrabApp
        val repo = app.repository
        val entity = repo.getById(recordId)
            ?: return LinkResult("", false, 0, "post non trovato nell'archivio")
        val url = entity.originalUrl.ifBlank {
            return LinkResult("", false, 0, "il post non ha un link originale")
        }
        log("Provo i SITI di download sul post #$recordId: $url")
        onProgress("Siti di download su: ${url.take(60)}...")
        val content = try {
            // v1.1.54: dal pulsante budget PIU' LUNGO per sito (10s): Ale sta
            // guardando il resoconto, meglio dargli il tempo di fare il lavoro
            SiteFallback(app).extract(url, siteBudgetSeconds = 20L)
        } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = e.message?.take(200) ?: e.javaClass.simpleName
            log("Siti falliti: $msg")
            return LinkResult(url, false, 0, msg)
        }
        if (content.media.isEmpty()) {
            log("Siti: nessun media per questo post")
            return LinkResult(url, false, 0, "i siti non hanno trovato media per questo post")
        }
        onProgress("Trovati ${content.media.size} media, li scarico...")
        val mediaDir = File(File(app.filesDir, "media"), recordId.toString())
        mediaDir.mkdirs()
        val thumbsDir = File(File(app.filesDir, "thumbs"), recordId.toString())
        thumbsDir.mkdirs()
        val added = saveExtracted(content.media, mediaDir, thumbsDir)
        if (added.isEmpty()) {
            return LinkResult(url, false, 0, "i siti hanno trovato ${content.media.size} media ma nessun download e' riuscito")
        }
        mergeIntoRecord(app, recordId, added, thumbsDir)
        return LinkResult(url, true, added.size)
    }

    /**
     * v1.1.57 (direttiva di Ale): scarica gli URL dei media catturati dalla
     * WebView MANUALE dei siti di download (ManualSiteActivity) e li aggancia
     * al record. Ogni URL viene scaricato, validato (niente pagine HTML, no
     * file vuoti) e unito al post con la stessa logica dei link incollati.
     * Ritorna quanti file sono finiti davvero nel post.
     */
    suspend fun addCapturedUrls(
        context: Context,
        recordId: Long,
        urls: List<String>,
        siteLabel: String = ""
    ): Int {
        val app = context.applicationContext as SocialGrabApp
        if (app.repository.getById(recordId) == null) return 0
        val mediaDir = File(File(app.filesDir, "media"), recordId.toString())
        mediaDir.mkdirs()
        val thumbsDir = File(File(app.filesDir, "thumbs"), recordId.toString())
        thumbsDir.mkdirs()
        val added = mutableListOf<String>()
        for (raw in urls) {
            val safeUrl = raw.trim().let { r ->
                when {
                    r.startsWith("http://") || r.startsWith("https://") -> r
                    r.startsWith("//") -> "https:$r"
                    else -> "https://$r"
                }
            }
            try {
                val kind = kindForUrl(safeUrl)
                val ext = MediaDownloader.extensionFor(safeUrl, null, kind)
                val dest = freeDest(mediaDir, ext)
                val saved = MediaDownloader.download(safeUrl, dest, kind = kind) { }
                if (saved.length() >= 100 && looksLikeHtml(saved)) {
                    runCatching { saved.delete() }
                    log("  scartato: pagina web, non un file (" + safeUrl.take(80) + ")")
                    continue
                }
                if (saved.length() >= 100) {
                    added.add(saved.absolutePath)
                    makeThumb(saved, thumbsDir)
                    log("  + file " + saved.name + " (" + saved.length() + " byte) dalla WebView manuale")
                } else {
                    runCatching { saved.delete() }
                    log("  file quasi vuoto scartato (" + safeUrl.take(80) + ")")
                }
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                throw ce
            } catch (e: Exception) {
                log("  download fallito (" + safeUrl.take(80) + "): " + (e.message?.take(120) ?: e.javaClass.simpleName))
            }
        }
        if (added.isNotEmpty()) {
            mergeIntoRecord(app, recordId, added, thumbsDir)
            if (siteLabel.isNotBlank()) {
                runCatching { app.repository.updateMethod(recordId, "manuale: " + siteLabel, emptyList()) }
            }
        }
        return added.size
    }
}
