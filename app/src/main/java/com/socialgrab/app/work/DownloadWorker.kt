package com.socialgrab.app.work

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.socialgrab.app.MainActivity
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.R
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.ContentRepository
import com.socialgrab.app.download.BadMediaException
import com.socialgrab.app.download.MediaDownloader
import com.socialgrab.app.extract.ExtractionEngine
import com.socialgrab.app.extract.ExtractedContent
import com.socialgrab.app.extract.MediaKind
import com.socialgrab.app.extract.NeedsLoginException
import com.socialgrab.app.extract.PrivateContentException
import com.socialgrab.app.extract.RateLimitException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Worker in background: estrae i media dal link (metodo A, oppure cobalt
 * SOLO se l'utente ha confermato la dialog), li scarica in archivio locale
 * e aggiorna cronologia e notifiche.
 *
 * FIX v1.1.14 (il "logo scaricato al posto del video"): il CDN di TikTok a
 * volte risponde HTTP 200 con l'immagine del LOGO invece del video (token
 * scaduto o IP marcato). Ora ogni file scaricato viene VALIDATO (firma
 * MP4/WebM per i video, niente HTML per le foto) e se il server ha servito
 * un placeholder l'estrazione viene rifatta una volta con token freschi
 * prima di arrendersi con un errore chiaro.
 */
class DownloadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as SocialGrabApp
        val repo = ContentRepository(applicationContext)
        val recordId = inputData.getLong(KEY_RECORD_ID, -1L)
        val url = inputData.getString(KEY_URL).orEmpty()
        if (recordId < 0 || url.isBlank()) return@withContext Result.failure()
        // FIX v1.1.41: un download alla volta (vedi downloadGate): gli altri
        // aspettano il loro turno in coda
        downloadGate.acquire()
        AppLogger.log("WORKER", "Turno preso: questo download gira da solo")
        try {

        val engine = ExtractionEngine(applicationContext)
        AppLogger.log("WORKER", "=== Download #$recordId: $url ===")
        // FIX v1.1.26 (dal log di Ale: job fermati dal sistema ogni 3-20s quando
        // l'app andava in background): il worker ora gira come FOREGROUND SERVICE
        // di tipo dataSync. Android non puo' piu' ammazzare il job solo perche'
        // Ale passa a Instagram/Threads mentre scarica: la notifica ongoing
        // tiene vivo il processo e il download arriva fino in fondo.
        try {
            val info = createForegroundInfo(
                recordId.toInt(),
                "Estrazione del contenuto in corso..."
            )
            setForeground(info)
            AppLogger.log("WORKER", "Foreground service attivo: il download non si ferma in background")
        } catch (e: Exception) {
            // Non e' fatale: su alcuni dispositivi senza batteria ottimizzata
            // si va avanti come worker normale
            AppLogger.log("WORKER", "Foreground non attivabile (${e.message}): continuo in background")
        }
        // v1.1.73 (richiesta di Ale): il PROFILO intero vive in UN riquadro
        // solo: questo record non passa dall'estrazione del singolo post, ha
        // un suo giro dedicato (scansione + scarico a sezioni + resoconto)
        val recordEsistente = runCatching { repo.getById(recordId) }.getOrNull()
        if (recordEsistente?.contentType == com.socialgrab.app.data.ContentType.PROFILE) {
            return@withContext runProfileJob(recordId, url)
        }
        try {
            showProgressNotification(recordId.toInt(), "Estrazione del contenuto in corso...")
            repo.updateExtraction(
                recordId, ContentStatus.EXTRACTING, null, emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", accountFrom(url, null), "", 0, false
            )

            // FIX v1.1.32: cobalt e' stato rimosso (mai funzionato: API a chiave,
            // istanze irraggiungibili). extractDirect ora fa TUTTO da solo:
            // prima l'estrazione nativa, poi in automatico i siti di download
            // (storysaver/snapgram/saveclip) come ultima spiaggia.
            var content = com.socialgrab.app.extract.VariantBest.apply(engine.extractDirect(url))
            AppLogger.log(
                "WORKER",
                "Estrazione riuscita: ${content.media.size} media, tipo=${content.contentType}, " +
                    "autore='${content.author}', didascalia='${content.caption.take(80)}'"
            )
            // FIX v1.1.32 (richiesta di Ale): nel dettaglio del post si vede
            // CON QUALE metodo e' stato scaricato e quali metodi hanno fallito
            runCatching { repo.updateMethod(recordId, content.method, content.failedMethods) }

            showProgressNotification(recordId.toInt(), "Download dei media in corso...")
            repo.updateExtraction(
                recordId, ContentStatus.DOWNLOADING, null, emptyList(), null,
                content.contentType, content.caption, content.author, content.postedAt, content.likes, false
            )

            val mediaDir = File(
                File(app.filesDir, "media"),
                SimpleDateFormat("yyyy-MM-dd", Locale.ITALY).format(Date()) + "/$recordId"
            )
            // FIX v1.1.14: se il CDN serve un placeholder (il logo!) invece del
            // media, ri-estraggo UNA volta con token freschi e riprovo
            val paths = try {
                try {
                    downloadAllMedia(content, mediaDir, recordId)
                } catch (e: BadMediaException) {
                    AppLogger.log(
                        "WORKER",
                        "PLACEHOLDER al posto del media (${e.message}): ri-estraggo con token freschi e riprovo"
                    )
                    content = com.socialgrab.app.extract.VariantBest.apply(engine.extractDirect(url))
                    runCatching { repo.updateMethod(recordId, content.method, content.failedMethods) }
                    AppLogger.log(
                        "WORKER",
                        "Seconda estrazione: ${content.media.size} media, tipo=${content.contentType}"
                    )
                    try {
                        downloadAllMedia(content, mediaDir, recordId)
                    } catch (e2: BadMediaException) {
                        // FIX v1.1.42: nemmeno la seconda estrazione produce media
                        // validi (es. solo frammenti DASH audio): anche QUESTO
                        // fallimento finisce ai siti esterni, che lavorano lato
                        // server come i bot di Telegram.
                        throw IllegalStateException("Nessun file scaricato: il media non era valido (${e2.message})")
                    }
                }
            } catch (e: IllegalStateException) {
                // FIX v1.1.41 (richiesta di Ale: "i post che il bot di Telegram
                // scarica subito li devi far scaricare anche a me, anche con
                // siti esterni e senza account"): l'estrazione era riuscita ma
                // NESSUN media e' stato scaricabile (es. i video Threads
                // catturati erano solo frammenti DASH audio). I siti di
                // download lavorano lato server con i loro account, come i
                // bot di Telegram: ultima chance prima di arrendersi.
                if (!e.message.orEmpty().startsWith("Nessun file scaricato")) throw e
                AppLogger.log("WORKER", "Nessun file dai media estratti: provo i SITI esterni (come i bot di Telegram)")
                val viaSiti = try {
                    com.socialgrab.app.extract.SiteFallback(applicationContext).extract(url)
                } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                    throw ce
                } catch (se: Exception) {
                    null
                }
                if (viaSiti == null || viaSiti.media.isEmpty()) throw e
                AppLogger.log("WORKER", "Siti esterni: ${viaSiti.media.size} media, tipo=${viaSiti.contentType}")
                content = viaSiti
                runCatching { repo.updateMethod(recordId, content.method, content.failedMethods) }
                downloadAllMedia(content, mediaDir, recordId)
            }

            // v1.1.74 (richiesta di Ale): il record dice se questo download ha
            // usato il SUO account (cookie di login) o e' stato anonimo
            runCatching { repo.updateAccountUsed(recordId, content.usedAccount) }

            val metadataText = buildMetadata(url, content)
            val metaFile = File(mediaDir, "metadata.txt")
            metaFile.writeText(metadataText, Charsets.UTF_8)

            var thumbnail = paths.firstOrNull {
                !it.endsWith(".mp4") && !it.endsWith(".webm")
            } ?: paths.firstOrNull()
            // FIX v1.1.14: anteprima del post (cover del video) scaricata a
            // parte: in cronologia il video TikTok mostra la cover invece
            // di una scatola vuota (Coil non decodifica i .mp4)
            content.thumbnailUrl?.takeIf { it.startsWith("http") }?.let { coverUrl ->
                runCatching {
                    val tf = File(mediaDir, "thumbnail.jpg")
                    MediaDownloader.download(coverUrl, tf, kind = MediaKind.PHOTO) { }
                    if (tf.length() > 1000) {
                        thumbnail = tf.absolutePath
                        AppLogger.log("WORKER", "Anteprima del post salvata (${tf.length()} byte)")
                    }
                }.onFailure {
                    AppLogger.log("WORKER", "Anteprima non scaricata: ${it.message}")
                }
            }

            // FIX v1.1.16: miniatura leggera della cover per la card in
            // cronologia (anche per i post foto, che prima mostravano
            // l'originale da 1+ MB in un box da 56dp)
            // FIX v1.1.21 (richiesta di Ale: thumb anche per i video IG/Threads):
            // isVideo era FISSO a false, quindi per un post solo-video la
            // cover.jpg non veniva mai creata (BitmapFactory non decodifica
            // gli .mp4) e in cronologia usciva l'icona. Ora per i video si
            // estrae il primo frame con MediaMetadataRetriever, come TikTok.
            thumbnail?.let { coverPath ->
                runCatching {
                    val coverSrc = File(coverPath)
                    if (coverSrc.exists() && coverSrc.length() > 0) {
                        val coverThumb = File(
                            File(File(app.filesDir, "thumbs"), recordId.toString()),
                            "cover.jpg"
                        )
                        val coverIsVideo = coverSrc.extension.equals("mp4", true) ||
                            coverSrc.extension.equals("webm", true)
                        if (com.socialgrab.app.util.ThumbnailGenerator.generate(coverSrc, coverThumb, coverIsVideo)) {
                            AppLogger.log("WORKER", "Miniatura cover generata (${coverThumb.length()} byte)")
                        }
                    }
                }
            }

            // FIX v1.1.25 (dal log di Ale: video senza thumb in home): per i
            // post video IG/Threads senza cover scaricabile, thumbnail restava
            // il file .mp4 e la card in home mostrava una scatola vuota (Coil
            // non decodifica gli mp4). Se la thumb e' un video o manca, uso la
            // cover.jpg leggera appena generata. (val locale: thumbnail e'
            // catturata da una closure, niente smart cast diretto)
            val currentThumb: String? = thumbnail
            if (currentThumb == null || currentThumb.endsWith(".mp4") || currentThumb.endsWith(".webm")) {
                val coverThumb = File(
                    File(File(app.filesDir, "thumbs"), recordId.toString()),
                    "cover.jpg"
                )
                if (coverThumb.exists() && coverThumb.length() > 0) {
                    thumbnail = coverThumb.absolutePath
                    AppLogger.log("WORKER", "Thumb del record: uso cover.jpg leggera per la card")
                }
            }

            repo.updateExtraction(
                recordId, ContentStatus.SAVED_LOCALLY, null, paths, thumbnail,
                content.contentType, content.caption, content.author, content.postedAt, content.likes, false
            )
            // FIX v1.1.21 (richiesta di Ale): notifica di fine download con
            // SUONO (canale HIGH) che dice QUANTI file e di CHE ACCOUNT:
            // "Scaricati 2 file di pucchiacca2010". Id per-record cosi'
            // piu' download finiti = piu' notifiche, non l'ultima che sovrascrive.
            // v1.1.73 (richiesta di Ale: "prima scarichi tutto, DOPO controlli
            // il nome"): i file sono gia' in tasca; se l'estrattore non ha
            // trovato il nome dell'account, ADESSO parte il recupero dedicato
            // (embed/crawler per Instagram, link/crawler per Threads)
            var author = content.author.trim()
            if (author.isBlank()) {
                val recovered = runCatching {
                    com.socialgrab.app.extract.AuthorRecovery.recoverAuthor(applicationContext, url)
                }.getOrNull()
                if (!recovered.isNullOrBlank()) {
                    author = recovered.trim()
                    runCatching { repo.updateAuthor(recordId, author) }
                    AppLogger.log("WORKER", "Nome account recuperato a scarico finito: " + author)
                }
            }
            val fileCount = paths.size
            val doneText = when {
                author.isBlank() && fileCount == 1 -> "Scaricato 1 file"
                author.isBlank() -> "Scaricati $fileCount file"
                fileCount == 1 -> "Scaricato 1 file di $author"
                else -> "Scaricati $fileCount file di $author"
            }
            showDoneNotification(recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(), doneText)
            cancelProgressNotification(recordId)
            Result.success()
        } catch (e: NeedsLoginException) {
            AppLogger.log("WORKER", "SERVE LOGIN: ${e.message}")
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, e.message, emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", failAuthor(url, e), "", 0, false
            )
            showErrorNotification(recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(), failureLabel(url, e), "contenuto privato: serve il login Instagram")
            cancelProgressNotification(recordId)
            Result.failure()
        } catch (e: PrivateContentException) {
            AppLogger.log("WORKER", "PRIVATO/NON ACCESSIBILE: ${e.message}")
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, e.message, emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", failAuthor(url, e), "", 0, false
            )
            showErrorNotification(recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(), failureLabel(url, e), (e.message ?: "contenuto non accessibile").take(140))
            cancelProgressNotification(recordId)
            Result.failure()
        } catch (e: RateLimitException) {
            AppLogger.log("WORKER", "RATE LIMIT: ${e.message}")
            // FIX v1.1.23 (richiesta di Ale: "cosa devi riprovare?"): il
            // messaggio dice COSA succede e COSA fare, la pausa anonima ora
            // dura 90 secondi (prima 10 minuti al secondo download)
            val msg = "Instagram ha messo in attesa le richieste anonime (~1 minuto). Accedi da Impostazioni per scaricare senza limiti."
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, msg, emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", failAuthor(url, e), "", 0, false
            )
            showErrorNotification(recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(), failureLabel(url, e), "Instagram ha messo in attesa le richieste anonime (~1 minuto)")
            cancelProgressNotification(recordId)
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            // FIX v1.1.26: con il foreground service il sistema non ferma piu'
            // il job in background. Se la cancellation arriva comunque:
            // - se il worker e' stato FERMATO davvero (isStopped) va rilanciata
              //   a WorkManager, che decidera' lui;
            // - altrimenti e' una cancellation spuria (es. scope interno):
            //   la tratto come errore normale, NON la rilancio, perche'
            //   rilanciarla faceva ripartire il job da zero all'infinito.
            if (isStopped) {
                AppLogger.log("WORKER", "Job fermato dal sistema (stop reale), lo lascio a WorkManager")
                throw e
            }
            AppLogger.log("WORKER", "Cancellation inattesa (job non fermato): la tratto come errore")
            runCatching {
                repo.updateExtraction(
                    recordId, ContentStatus.ERROR, "Download interrotto: premi Riprova",
                    emptyList(), null,
                    com.socialgrab.app.data.ContentType.UNKNOWN, "", failAuthor(url, e), "", 0, false
                )
            }
            // FIX v1.1.38: anche l'interruzione avvisa COSA si e' fermato
            showErrorNotification(
                recordId,
                SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(),
                failureLabel(url, e),
                "download interrotto: premi Riprova"
            )
            cancelProgressNotification(recordId)
            Result.failure()
        } catch (e: Exception) {
            AppLogger.log("WORKER", "FALLIMENTO: ${e.javaClass.simpleName}: ${e.message}")
            // FIX v1.1.44 (richiesta di Ale): se il contenuto e' di un account
            // PRIVATO lo dico CHIARO nel record e nella notifica, con tutti i
            // metodi provati
            val privateUser = privateAccountHint(url, e.message)
            val failMsg = if (privateUser != null) {
                "ACCOUNT PRIVATO (@$privateUser): il contenuto e' di un account privato, serve seguirlo con un profilo loggato su Instagram/Threads. Metodi provati senza successo: ${e.message ?: "errore"}"
            } else {
                e.message ?: "Errore sconosciuto"
            }
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, failMsg, emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", failAuthor(url, e), "", 0, false
            )
            showErrorNotification(
                recordId,
                SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(), failureLabel(url, e),
                if (privateUser != null) "account privato: serve seguirlo con un profilo loggato"
                else (e.message ?: "errore").take(140)
            )
            cancelProgressNotification(recordId)
            Result.failure()
        }
        } finally {
            // FIX v1.1.41: libero il turno: parte il prossimo download in coda
            downloadGate.release()
        }
    }

    /** Scarica tutti i media del contenuto nella cartella dell'archivio. */
    private suspend fun downloadAllMedia(
        content: ExtractedContent,
        mediaDir: File,
        recordId: Long
    ): List<String> {
        val app = applicationContext as SocialGrabApp
        val thumbsDir = File(File(app.filesDir, "thumbs"), recordId.toString())
        val paths = mutableListOf<String>()
        var failedCount = 0
        content.media.forEachIndexed { index, item ->
            // FIX v1.1.26 (dal log di Ale: "Expected URL scheme 'http' or
            // 'https' but no scheme was found"): alcuni media arrivano dal
            // parsing HTML SENZA schema (es. "//scontent..."). Ora si
            // normalizza l'URL invece di far crashare tutto il post.
            val rawUrl = item.url.trim()
            val safeUrl = when {
                rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
                rawUrl.startsWith("//") -> "https:$rawUrl"
                else -> "https://$rawUrl"
            }
            if (safeUrl != rawUrl) {
                AppLogger.log("WORKER", "URL senza schema normalizzato: ${safeUrl.take(120)}")
            }
            // FIX v1.1.26 (dal log di Ale): un singolo media rotto NON ammazza
            // piu' tutto il post: si logga, si salta e si va avanti con gli
            // altri file del carousel
            try {
            // Il kind dice l'estensione: gli URL dei CDN non ce l'hanno
            val ext = MediaDownloader.extensionFor(safeUrl, null, item.kind)
            val dest = File(mediaDir, "${index + 1}.${ext}")
            AppLogger.log(
                "WORKER",
                "Download media ${index + 1}/${content.media.size} (${item.kind}, .${ext}): ${safeUrl.take(150)}"
            )
            // FIX v1.1.32 (dal log di Ale del 21/12/2026, carosello Emilia
            // Brooks DgvZJM1Fv7M: 6 foto "Nessun file scaricabile"): gli URL
            // del carosello finiscono in .png ma il CDN serve image/jpeg, e
            // MediaDownloader RINOMINA il file (1.png -> 1.jpg) restituendo
            // quello NUOVO. Il vecchio codice controllava il file VECCHIO
            // (mai creato): "File quasi vuoto (0 byte)" per tutte le 6 foto e
            // post scartato. Ora si usa SEMPRE il File restituito.
            val saved = MediaDownloader.download(safeUrl, dest, kind = item.kind) { pct ->
                showProgressNotification(
                    recordId.toInt(),
                    "Download ${index + 1}/${content.media.size}... $pct%"
                )
            }
            if (saved.name != dest.name) {
                AppLogger.log("WORKER", "Estensione corretta dal downloader: ${dest.name} -> ${saved.name}")
            }
            // FIX v1.1.16: un file quasi vuoto (0 byte, come il 13.png scaricato
            // dal post gothcons) e' un fallimento del CDN, non un media:
            // lo scarto invece di metterlo in archivio
            if (saved.length() < 100) {
                AppLogger.log("WORKER", "File quasi vuoto (${saved.length()} byte): scartato")
                runCatching { saved.delete() }
                return@forEachIndexed
            }
            AppLogger.log("WORKER", "Salvato in archivio: ${saved.absolutePath} (${saved.length()} byte)")
            paths.add(saved.absolutePath)
            // FIX v1.1.16: miniatura LEGGERA (pochi KB) per la griglia in-app:
            // la cronologia non carica piu' gli originali come anteprime
            val isVideo = item.kind == MediaKind.VIDEO
            val thumb = File(thumbsDir, "${saved.nameWithoutExtension}.jpg")
            if (com.socialgrab.app.util.ThumbnailGenerator.generate(saved, thumb, isVideo)) {
                AppLogger.log("WORKER", "Miniatura generata: ${thumb.name} (${thumb.length()} byte)")
            } else if (!isVideo) {
                // FIX v1.1.44 (log 08:35): i font woff2 di snapgram sono finiti
                // in archivio come .jpg "vuoti": se una FOTO non genera la
                // miniatura NON e' un'immagine valida (font, html, dati):
                // la scarto e la conto come fallita
                AppLogger.log("WORKER", "Foto non valida (miniatura impossibile): scarto ${saved.name}")
                runCatching { saved.delete() }
                runCatching { thumb.delete() }
                paths.remove(saved.absolutePath)
                failedCount++
                return@forEachIndexed
            } else {
                AppLogger.log("WORKER", "Miniatura non generata per ${dest.name}")
            }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e
            } catch (e: Exception) {
                failedCount++
                AppLogger.log(
                    "WORKER",
                    "Media ${index + 1} fallito ma continuo con gli altri: ${e.javaClass.simpleName}: ${e.message}"
                )
            }
        }
        // FIX v1.1.26: se NON e' stato salvato NESSUN file (tutti gli URL
        // rotti o tutti i download falliti) l'errore deve essere chiaro,
        // non un vago successo con lista vuota
        if (paths.isEmpty()) {
            val msg = if (failedCount > 0)
                "Nessun file scaricato: $failedCount su ${content.media.size} media hanno dato errore (URL scaduti o bloccati)"
            else
                "Nessun file scaricabile trovato nel post (URL non validi)"
            AppLogger.log("WORKER", "FALLIMENTO: $msg")
            throw IllegalStateException(msg)
        }
        if (failedCount > 0) {
            AppLogger.log("WORKER", "Completato con $failedCount media saltati su ${content.media.size}")
        }
        return paths
    }

    private fun buildMetadata(
        url: String,
        content: ExtractedContent
    ): String = buildString {
        appendLine("URL originale: $url")
        appendLine("Piattaforma: ${platformLabel(url)}")
        appendLine("Autore: ${content.author}")
        appendLine("Data del post: ${content.postedAt}")
        appendLine("Like: ${content.likes}")
        appendLine("Tipo: ${content.contentType.name.lowercase()}")
        // FIX v1.1.32: tracciamento del metodo di scaricamento nel metadata
        appendLine("Metodo di scaricamento: ${content.method.ifBlank { "nativo" }}")
        if (content.failedMethods.isNotEmpty()) {
            appendLine("Metodi falliti prima di questo: ${content.failedMethods.joinToString(", ")}")
        }
        // v1.1.74 (richiesta di Ale): nel file dei metadati c'e' scritto se il
        // download ha usato il SUO account o e' stato anonimo
        appendLine("Il tuo account: " + if (content.usedAccount) "USATO per scaricare" else "non usato (tutto anonimo)")
        appendLine("Didascalia:")
        appendLine(content.caption)
    }

    private fun platformLabel(url: String): String = when (com.socialgrab.app.extract.LinkParser.platformOf(url)) {
        com.socialgrab.app.data.Platform.INSTAGRAM -> "Instagram"
        com.socialgrab.app.data.Platform.THREADS -> "Threads"
        com.socialgrab.app.data.Platform.TIKTOK -> "TikTok"
        else -> "Sconosciuta"
    }

    /**
     * v1.1.73 (richiesta di Ale): profilo INTERO in UN riquadro solo. Il
     * grabber scandisce il profilo (post, storie, evidenze, foto profilo),
     * scarica tutto dentro la cartella del record divisa in sezioni e il
     * riquadro si riempie in tempo reale. I falliti finiscono nel resoconto
     * ("N non scaricati", tap = dettagli + Riprova i falliti).
     */
    private suspend fun runProfileJob(recordId: Long, url: String): Result {
        val repo = ContentRepository(applicationContext)
        // v1.2.19 (richiesta di Ale): per il report "N file nuovi / niente di
        // nuovo" quando si ri-scarica un profilo (Controlla aggiornamenti):
        // si fotografano i file GIA' salvati nel record prima di partire
        val pathsPrima = runCatching {
            (repo.getById(recordId)?.localPaths ?: emptyList()).filter { File(it).exists() }.toSet()
        }.getOrDefault(emptySet())
        showProgressNotification(recordId.toInt(), "Lettura del profilo in corso...")
        val scan = try {
            com.socialgrab.app.extract.ProfileGrabber.scan(applicationContext, url)
        } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = "Profilo non leggibile: " + (e.message ?: e.javaClass.simpleName)
            AppLogger.log("WORKER", msg)
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, msg, emptyList(), null,
                com.socialgrab.app.data.ContentType.PROFILE, "", "", "", 0, false
            )
            showErrorNotification(recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(), "Profilo non scaricato", msg.take(140))
            cancelProgressNotification(recordId)
            return Result.failure()
        }
        AppLogger.log(
            "WORKER",
            "Profilo @" + scan.username + ": " + scan.postUrls.size + " post, storie=" +
                scan.storyCount + ", evidenze=" + scan.highlights.size
        )
        repo.updateExtraction(
            recordId, ContentStatus.EXTRACTING, null, emptyList(), null,
            com.socialgrab.app.data.ContentType.PROFILE, "", scan.username, "", 0, false
        )
        val esito = try {
            com.socialgrab.app.extract.ProfileGrabber.downloadProfile(applicationContext, recordId, scan) { pathsFinora, done, total, failed ->
                showProgressNotification(
                    recordId.toInt(),
                    "Profilo @" + scan.username + ": " + done + "/" + total +
                        (if (failed > 0) " (falliti: " + failed + ")" else "")
                )
                runCatching {
                    if (pathsFinora.isNotEmpty()) {
                        repo.updateExtraction(
                            recordId, ContentStatus.DOWNLOADING, null, pathsFinora, null,
                            com.socialgrab.app.data.ContentType.PROFILE, "", scan.username, "", 0, false
                        )
                    }
                }
            }
        } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
            throw ce
        } catch (e: Exception) {
            val msg = "Profilo interrotto: " + (e.message ?: e.javaClass.simpleName)
            AppLogger.log("WORKER", msg)
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, msg, emptyList(), null,
                com.socialgrab.app.data.ContentType.PROFILE, "", scan.username, "", 0, false
            )
            showErrorNotification(recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(), "Profilo non scaricato", msg.take(140))
            cancelProgressNotification(recordId)
            return Result.failure()
        }
        val paths = esito.first.distinct()
        val failures = esito.second
        // v1.2.19: quanti file sono ARRIVATI rispetto a quelli che c'erano gia'
        val nuovi = paths.count { it !in pathsPrima }
        val deltaInfo = if (pathsPrima.isEmpty()) "" else if (nuovi > 0) " (+" + nuovi + " nuovi)" else " (niente di nuovo)"
        // v1.1.74 (richiesta di Ale): anche per il profilo intero: il record
        // dice se lo scarico ha usato il SUO account (sessione IG per la
        // lettura, o estrazioni dei singoli post coi suoi cookie)
        runCatching { repo.updateAccountUsed(recordId, esito.third) }
        cancelProgressNotification(recordId)
        if (paths.isEmpty()) {
            val msg = "Profilo non scaricato: nessun file (privato, bloccato o tutti gli elementi falliti)"
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, msg, emptyList(), null,
                com.socialgrab.app.data.ContentType.PROFILE, "", scan.username, "", 0, false
            )
            repo.updateFailedItems(recordId, failures)
            showErrorNotification(recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(), "Profilo non scaricato", msg.take(140))
            return Result.failure()
        }
        // cover leggera per la card, dal primo file arrivato
        var thumb: String? = null
        runCatching {
            val firstPhoto = paths.firstOrNull { !it.endsWith(".mp4") && !it.endsWith(".webm") } ?: paths.first()
            val cover = File(File(File(applicationContext.filesDir, "thumbs"), recordId.toString()), "cover.jpg")
            val isVid = firstPhoto.endsWith(".mp4") || firstPhoto.endsWith(".webm")
            if (com.socialgrab.app.util.ThumbnailGenerator.generate(File(firstPhoto), cover, isVid)) {
                thumb = cover.absolutePath
            }
        }
        if (failures.isEmpty()) {
            repo.updateExtraction(
                recordId, ContentStatus.SAVED_LOCALLY, null, paths, thumb,
                com.socialgrab.app.data.ContentType.PROFILE, "", scan.username, "", 0, false
            )
            repo.updateFailedItems(recordId, emptyList())
            showDoneNotification(
                recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(),
                "Profilo @" + scan.username + " completo: " + paths.size + " file" + deltaInfo
            )
        } else {
            repo.updateExtraction(
                recordId, ContentStatus.SAVED_LOCALLY,
                failures.size.toString() + " elementi del profilo non scaricati (tocca per i dettagli)",
                paths, thumb,
                com.socialgrab.app.data.ContentType.PROFILE, "", scan.username, "", 0, false
            )
            repo.updateFailedItems(recordId, failures)
            showDoneNotification(
                recordId, SocialGrabApp.NOTIF_DOWNLOAD + recordId.toInt(),
                "Profilo @" + scan.username + ": " + paths.size + " file (" + failures.size + " non scaricati)" + deltaInfo
            )
        }
        return Result.success()
    }

    private fun contentIntent(): PendingIntent =
        PendingIntent.getActivity(
            applicationContext, 0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * v1.1.62 (richiesta di Ale): tap sulla notifica = apre l'app in Home
     * col focus sul post di quella notifica. PendingIntent per-record
     * (requestCode diverso) cosi' ogni notifica porta il SUO post.
     */
    private fun contentIntent(recordId: Long): PendingIntent =
        PendingIntent.getActivity(
            applicationContext, recordId.toInt(),
            Intent(applicationContext, MainActivity::class.java)
                .putExtra("focus_record_id", recordId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * FIX v1.1.26: notifica ForegroundInfo per il foreground service dataSync.
     * Su API 34+ il tipo va dichiarato sia qui che nel manifest.
     */
    private fun createForegroundInfo(id: Int, text: String): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, SocialGrabApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("SocialGrab")
            .setContentText(text)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setContentIntent(contentIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        return if (Build.VERSION.SDK_INT >= 34) {
            ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id, notification)
        }
    }

    private fun showProgressNotification(id: Int, text: String) {
        val notification = NotificationCompat.Builder(applicationContext, SocialGrabApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("SocialGrab")
            .setContentText(text)
            .setOngoing(true)
            .setProgress(0, 0, true)
            .setContentIntent(contentIntent())
            .build()
        notifySafe(id, notification)
    }

    /**
     * FIX v1.1.21: notifica di COMPLETAMENTO sul canale con SUONO
     * (downloads_done, IMPORTANCE_HIGH) e id per-record: ogni download
     * finito ha la sua notifica "Scaricati N file di {account}".
     */
    private fun showDoneNotification(recordId: Long, id: Int, text: String) {
        val notification = NotificationCompat.Builder(applicationContext, SocialGrabApp.CHANNEL_DOWNLOADS_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("SocialGrab")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent(recordId))
            // v1.1.73 (richiesta di Ale): il tap sulla notifica la TOGLIE
            // dall'area notifiche (auto-cancel) e apre l'app sul post
            .setAutoCancel(true)
            .build()
        notifySafe(id, notification)
    }

    /**
     * FIX v1.1.38 (richiesta di Ale): la notifica di fallimento deve dire
     * COSA e' fallito, non un generico "Download non riuscito": "storia di
     * maddielena__", "post di pucchiacca2026". Ora cosa + perche', sul canale
     * con SUONO come le notifiche di successo.
     */
    private fun showErrorNotification(recordId: Long, id: Int, cosa: String, perche: String) {
        val text = if (perche.isBlank()) cosa else cosa + ": " + perche
        val notification = NotificationCompat.Builder(applicationContext, SocialGrabApp.CHANNEL_DOWNLOADS_DONE)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Download fallito")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent(recordId))
            // v1.1.73 (richiesta di Ale): il tap sulla notifica di errore la
            // toglie dall'area notifiche e apre l'app sul post giusto
            .setAutoCancel(true)
            .build()
        notifySafe(id, notification)
    }

    /**
     * v1.1.42 (richiesta di Ale): il nome dell'account dal link o
     * dall'errore. Serve per scriverlo nel RECORD del post fallito (prima
     * restava senza nome) e nella notifica.
     */
    private fun accountFrom(url: String, e: Throwable?): String {
        val fromError = e?.message?.let { msg ->
            Regex("""@([A-Za-z0-9._]{2,30})""").find(msg)?.groupValues?.get(1)
        }
        val storyUser = Regex("""/stories/([A-Za-z0-9._]+)""").find(url)?.groupValues?.get(1)
            ?.takeIf { !it.equals("highlights", true) }
        // FIX v1.1.42: i link Threads e TikTok contengono l'utente: /@nome/
        val urlUser = Regex("""/(@[A-Za-z0-9._]{2,30})/""").find(url)?.groupValues?.get(1)?.removePrefix("@")
        return (fromError ?: storyUser ?: urlUser).orEmpty()
    }

    /**
     * FIX v1.1.49 (richiesta di Ale, urlata): il nome dell'account deve
     * stare nel riquadro dei post falliti SEMPRE, in Home e in Cronologia.
     * Quando non e' ne' nell'URL ne' nel messaggio d'errore (link /p/
     * /reel/ /tv/ e share non risolte), lo cerca nella pagina del post con
     * lo UA crawler (una GET sola, in cache per URL).
     */
    private val authorHintCache = mutableMapOf<String, String>()

    private fun failAuthor(url: String, e: Throwable?): String {
        return accountFrom(url, e).ifBlank { authorHintCache.getOrPut(url) { authorHintFromWeb(url) } }
    }

    private fun authorHintFromWeb(url: String): String {
        return runCatching {
            val request = okhttp3.Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)")
                .header("Accept", "text/html,*/*;q=0.8")
                .build()
            com.socialgrab.app.net.StealthHttpClient.client().newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                val author = (
                    Regex("""\(@([A-Za-z0-9._]{2,30})\)""").find(body)?.groupValues?.get(1)
                        ?: Regex("""@([A-Za-z0-9._]{2,30}) on Instagram""").find(body)?.groupValues?.get(1)
                        ?: Regex(""""username":"([A-Za-z0-9._]{2,30})"""").find(body)?.groupValues?.get(1)
                        ?: Regex("""threads\.(?:com|net)/@([A-Za-z0-9._]{2,30})""").find(body)?.groupValues?.get(1)
                    )
                AppLogger.log("WORKER", "Author hint dal web per $url: '${author ?: "niente"}' (${body.length} byte)")
                author.orEmpty()
            }
        }.getOrDefault("")
    }

    /**
     * FIX v1.1.38 (richiesta di Ale): etichetta umana del contenuto fallito.
     * FIX v1.1.42: l'account ora arriva anche dai link Threads e TikTok.
     */
    private fun failureLabel(url: String, e: Throwable?): String {
        val account = failAuthor(url, e)
        val isHighlight = url.contains("/stories/highlights") || url.contains("/highlight/")
        return when {
            isHighlight -> if (account.isBlank()) "evidenza Instagram" else "evidenza di $account"
            url.contains("/stories/") -> if (account.isBlank()) "storia Instagram" else "storia di $account"
            url.contains("/reel/") -> if (account.isBlank()) "reel Instagram" else "reel di $account"
            url.contains("/p/") || url.contains("/tv/") -> if (account.isBlank()) "post Instagram" else "post di $account"
            url.contains("threads.") -> if (account.isBlank()) "post Threads" else "post Threads di $account"
            url.contains("tiktok.") -> if (account.isBlank()) "video TikTok" else "video TikTok di $account"
            else -> "contenuto"
        }
    }

    /**
     * FIX v1.1.44 (richiesta di Ale): quando un download fallisce, senza
     * account o con l'account sbagliato, controlla se il contenuto e' di un
     * ACCOUNT PRIVATO: apre la pagina del profilo e cerca i segnali ("This
     * account is private", "Questo account e' privato", user_is_private).
     * Ritorna il nome utente se e' privato, null altrimenti.
     */
    private suspend fun privateAccountHint(url: String, errorMsg: String?): String? = withContext(Dispatchers.IO) {
        val hay = url + " " + (errorMsg ?: "")
        if (!hay.contains("instagram.") && !hay.contains("threads.")) return@withContext null
        val user = Regex("/stories/([A-Za-z0-9._]+)").find(hay)?.groupValues?.get(1)
            ?: Regex("/@([A-Za-z0-9._]{2,30})").find(hay)?.groupValues?.get(1)
            ?: Regex("instagram\\.com/([A-Za-z0-9._]{2,30})").find(hay)?.groupValues?.get(1)
            ?: return@withContext null
        if (listOf("highlights", "share", "p", "reel", "tv", "stories", "explore").any { user.equals(it, true) }) {
            return@withContext null
        }
        val isThreads = hay.contains("threads.")
        // v1.1.70 (audit Threads): profilo su threads.com (il .net redirecta)
        val profileUrl = if (isThreads) "https://www.threads.com/@$user" else "https://www.instagram.com/$user/"
        val html = runCatching {
            val request = okhttp3.Request.Builder()
                .url(profileUrl)
                // v1.1.68 (audit): UA del dispositivo VERO, non il Pixel 8
                // fisso: questa pagina si chiede con i cookie di sessione
                .header("User-Agent", com.socialgrab.app.net.StealthHttpClient.ua())
                .header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .build()
            com.socialgrab.app.net.StealthHttpClient.client().newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.string().orEmpty() else ""
            }
        }.getOrNull() ?: return@withContext null
        AppLogger.log("WORKER", "Check account privato: @$user (pagina profilo ${html.length} byte)")
        val lower = html.lowercase()
        val private = lower.contains("this account is private") ||
            lower.contains("questo account è privato") || lower.contains("account e' privato") ||
            lower.contains("user_is_private") || lower.contains("is_private\":true")
        if (private) user else null
    }

    /** Rimuove la notifica di progresso del record: mai notifiche lasciate appiccicate. */
    private fun cancelProgressNotification(recordId: Long) {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        runCatching { manager.cancel(recordId.toInt()) }
    }

    private fun notifySafe(id: Int, notification: android.app.Notification) {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        runCatching { manager.notify(id, notification) }
    }

    companion object {
        const val KEY_URL = "url"
        const val KEY_RECORD_ID = "record_id"

        /**
         * FIX v1.1.41 (dal log di Ale con 3 download lanciati insieme): i
         * download girano UNO ALLA VOLTA. Le WebView dei siti sono condivise
         * nel processo: con piu' download in parallelo si navigavano a
         * vicenda le pagine (form riempiti dal download sbagliato,
         * "Diagnostica pagina fallita: null", siti che non trovavano niente).
         */
        private val downloadGate = java.util.concurrent.Semaphore(1, true)
    }
}
