package com.socialgrab.app.work

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.socialgrab.app.MainActivity
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.R
import com.socialgrab.app.SocialGrabApp
import com.socialgrab.app.data.ContentStatus
import com.socialgrab.app.data.ContentRepository
import com.socialgrab.app.download.MediaDownloader
import com.socialgrab.app.extract.ExtractionEngine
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
        val useExternal = inputData.getBoolean(KEY_USE_EXTERNAL, false)
        if (recordId < 0 || url.isBlank()) return@withContext Result.failure()

        val engine = ExtractionEngine(applicationContext)
        AppLogger.log("WORKER", "=== Download #$recordId: $url (esterno=$useExternal) ===")
        try {
            showProgressNotification(recordId.toInt(), "Estrazione del contenuto in corso...")
            repo.updateExtraction(
                recordId, ContentStatus.EXTRACTING, null, emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", "", "", 0, useExternal
            )

            val content = if (useExternal) engine.extractWithFallback(url) else engine.extractDirect(url)
            AppLogger.log(
                "WORKER",
                "Estrazione riuscita: ${content.media.size} media, tipo=${content.contentType}, " +
                    "autore='${content.author}', didascalia='${content.caption.take(80)}'"
            )

            showProgressNotification(recordId.toInt(), "Download dei media in corso...")
            repo.updateExtraction(
                recordId, ContentStatus.DOWNLOADING, null, emptyList(), null,
                content.contentType, content.caption, content.author, content.postedAt, content.likes, useExternal
            )

            val mediaDir = File(
                File(app.filesDir, "media"),
                SimpleDateFormat("yyyy-MM-dd", Locale.ITALY).format(Date()) + "/$recordId"
            )
            val paths = mutableListOf<String>()
            content.media.forEachIndexed { index, item ->
                // FIX v1.1.13: passa anche il kind (VIDEO/PHOTO): gli URL dei CDN
                // non hanno estensione e i video finivano salvati come .jpg
                val ext = MediaDownloader.extensionFor(item.url, null, item.kind)
                val name = "${index + 1}.${ext}"
                val dest = File(mediaDir, name)
                AppLogger.log("WORKER", "Download media ${index + 1}/${content.media.size} (${item.kind}, .${ext}): ${item.url.take(150)}")
                MediaDownloader.download(item.url, dest) { pct ->
                    showProgressNotification(
                        recordId.toInt(),
                        "Download ${index + 1}/${content.media.size}... $pct%"
                    )
                }
                AppLogger.log("WORKER", "Salvato in archivio: ${dest.absolutePath} (${dest.length()} byte)")
                paths.add(dest.absolutePath)
            }

            val metadataText = buildMetadata(url, content, useExternal)
            val metaFile = File(mediaDir, "metadata.txt")
            metaFile.writeText(metadataText, Charsets.UTF_8)

            val thumbnail = paths.firstOrNull {
                !it.endsWith(".mp4") && !it.endsWith(".webm")
            } ?: paths.firstOrNull()

            repo.updateExtraction(
                recordId, ContentStatus.SAVED_LOCALLY, null, paths, thumbnail,
                content.contentType, content.caption, content.author, content.postedAt, content.likes, useExternal
            )
            showDoneNotification("Contenuto salvato in archivio")
            cancelProgressNotification(recordId)
            Result.success()
        } catch (e: NeedsLoginException) {
            AppLogger.log("WORKER", "SERVE LOGIN: ${e.message}")
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, e.message, emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", "", "", 0, useExternal
            )
            showErrorNotification("Contenuto privato: serve il login Instagram")
            cancelProgressNotification(recordId)
            Result.failure()
        } catch (e: PrivateContentException) {
            AppLogger.log("WORKER", "PRIVATO/NON ACCESSIBILE: ${e.message}")
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, e.message, emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", "", "", 0, useExternal
            )
            showErrorNotification(e.message ?: "Contenuto non accessibile")
            cancelProgressNotification(recordId)
            Result.failure()
        } catch (e: RateLimitException) {
            AppLogger.log("WORKER", "RATE LIMIT: ${e.message}")
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, "Riprova tra poco: troppe richieste", emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", "", "", 0, useExternal
            )
            showErrorNotification("Riprova tra poco: il social ha limitato le richieste")
            cancelProgressNotification(recordId)
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        } catch (e: Exception) {
            AppLogger.log("WORKER", "FALLIMENTO: ${e.javaClass.simpleName}: ${e.message}")
            repo.updateExtraction(
                recordId, ContentStatus.ERROR, e.message ?: "Errore sconosciuto", emptyList(), null,
                com.socialgrab.app.data.ContentType.UNKNOWN, "", "", "", 0, useExternal
            )
            showErrorNotification(e.message ?: "Download non riuscito")
            cancelProgressNotification(recordId)
            Result.failure()
        }
    }

    private fun buildMetadata(
        url: String,
        content: com.socialgrab.app.extract.ExtractedContent,
        viaExternal: Boolean
    ): String = buildString {
        appendLine("URL originale: $url")
        appendLine("Piattaforma: ${platformLabel(url)}")
        appendLine("Autore: ${content.author}")
        appendLine("Data del post: ${content.postedAt}")
        appendLine("Like: ${content.likes}")
        appendLine("Tipo: ${content.contentType.name.lowercase()}")
        appendLine("Scaricato via servizio esterno: ${if (viaExternal) "si'" else "no"}")
        appendLine("Didascalia:")
        appendLine(content.caption)
    }

    private fun platformLabel(url: String): String = when (com.socialgrab.app.extract.LinkParser.platformOf(url)) {
        com.socialgrab.app.data.Platform.INSTAGRAM -> "Instagram"
        com.socialgrab.app.data.Platform.THREADS -> "Threads"
        com.socialgrab.app.data.Platform.TIKTOK -> "TikTok"
        else -> "Sconosciuta"
    }

    private fun contentIntent(): PendingIntent =
        PendingIntent.getActivity(
            applicationContext, 0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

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

    private fun showDoneNotification(text: String) {
        val notification = NotificationCompat.Builder(applicationContext, SocialGrabApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("SocialGrab")
            .setContentText(text)
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .setTimeoutAfter(6000)
            .build()
        notifySafe(SocialGrabApp.NOTIF_DOWNLOAD, notification)
    }

    private fun showErrorNotification(text: String) {
        val notification = NotificationCompat.Builder(applicationContext, SocialGrabApp.CHANNEL_DOWNLOADS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("SocialGrab")
            .setContentText(text)
            .setContentIntent(contentIntent())
            .setAutoCancel(true)
            .setTimeoutAfter(8000)
            .build()
        notifySafe(SocialGrabApp.NOTIF_DOWNLOAD, notification)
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
        const val KEY_USE_EXTERNAL = "use_external"
    }
}
