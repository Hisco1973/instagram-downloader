package com.socialgrab.app.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Aggiornamento in-app: controlla la Release piu' recente su GitHub e
 * scarica l'APK (SocialGrab_v1.x.x.apk) avviando l'installazione sopra la
 * versione esistente, senza disinstallare nulla.
 *
 * Non usa l'API di GitHub (rate limit severo: 60 richieste/ora per IP,
 * facilmente superato su reti mobili): legge il redirect della pagina
 * "releases/latest" su github.com, che non e' limitato, e costruisce da li
 * il link diretto all'APK.
 */
object UpdateChecker {

    private const val REPO_URL =
        "https://github.com/Hisco1973/instagram-downloader"
    private const val LATEST_PAGE = "$REPO_URL/releases/latest"
    private const val ASSET_API = "https://api.github.com/repos/Hisco1973/instagram-downloader/releases/latest"

    data class Update(val version: String, val current: String, val apkUrl: String, val apkName: String, val remoteCode: Int? = null)

    sealed class CheckResult {
        data class Available(val update: Update) : CheckResult()
        data class UpToDate(val current: String) : CheckResult()
        data class Failed(val reason: String) : CheckResult()
    }

    suspend fun check(currentVersion: String): CheckResult = withContext(Dispatchers.IO) {
        try {
            val tag = latestTagFromRedirect()
                ?: return@withContext latestTagFromApi(currentVersion)
                    ?: CheckResult.Failed("impossibile leggere la versione piu' recente da GitHub")
            if (!isNewer(tag, currentVersion)) return@withContext CheckResult.UpToDate(currentVersion)

            val apkName = "SocialGrab_v$tag.apk"
            val directUrl = "$REPO_URL/releases/download/v$tag/$apkName"
            val apkUrl = if (assetExists(directUrl)) directUrl else {
                latestTagFromApi(currentVersion)?.let { return@withContext it }
                directUrl
            }
            CheckResult.Available(Update(tag, currentVersion, apkUrl, apkName, remoteCodeFor(tag)))
        } catch (e: Exception) {
            CheckResult.Failed(e.message ?: "errore di rete")
        }
    }

    /**
     * La pagina /releases/latest reindirizza a /releases/tag/vX.Y.Z:
     * segue il redirect e legge il tag dall'URL finale.
     */
    private fun latestTagFromRedirect(): String? {
        val request = Request.Builder()
            .url(LATEST_PAGE)
            .header("User-Agent", "SocialGrab-Android")
            .build()
        return runCatching {
            StealthHttpClient.client().newCall(request).execute().use { response ->
                val finalUrl = response.request.url.toString()
                Regex("""/releases/tag/v([0-9.]+)""").find(finalUrl)?.groupValues?.get(1)
            }
        }.getOrNull()
    }

    private fun assetExists(url: String): Boolean = runCatching {
        val request = Request.Builder().url(url).head()
            .header("User-Agent", "SocialGrab-Android")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response -> response.isSuccessful }
    }.getOrDefault(false)

    /**
     * v1.1.70 (richiesta di Ale: nel dialog Aggiorna vuole vedere anche il
     * versionCode): la CI allega alla release il file version_code.txt col
     * versionCode VERO dell'APK. Se manca (release vecchie) resta null e la
     * UI mostra solo il nome della versione.
     */
    private fun remoteCodeFor(tag: String): Int? = runCatching {
        val request = Request.Builder()
            .url("$REPO_URL/releases/download/v$tag/version_code.txt")
            .header("User-Agent", "SocialGrab-Android")
            .build()
        StealthHttpClient.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body?.string()?.trim()?.toIntOrNull()
        }
    }.getOrNull()

    /** Fallback via API (puo' andare in rate limit 403). */
    private fun latestTagFromApi(currentVersion: String): CheckResult? {
        val request = Request.Builder()
            .url(ASSET_API)
            .header("User-Agent", "SocialGrab-Android")
            .header("Accept", "application/vnd.github+json")
            .build()
        return runCatching {
            StealthHttpClient.client().newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val json = JSONObject(response.body?.string().orEmpty())
                val tag = json.optString("tag_name").removePrefix("v")
                if (tag.isBlank() || !isNewer(tag, currentVersion)) {
                    return@use CheckResult.UpToDate(currentVersion)
                }
                val assets = json.optJSONArray("assets") ?: return@use null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name")
                    if (name.endsWith(".apk")) {
                        return@use CheckResult.Available(
                            Update(tag, currentVersion, asset.optString("browser_download_url"), name, remoteCodeFor(tag))
                        )
                    }
                }
                null
            }
        }.getOrNull()
    }

    fun isNewer(candidate: String, current: String): Boolean {
        val c = candidate.split('.').map { it.toIntOrNull() ?: 0 }
        val cur = current.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(c.size, cur.size)) {
            val a = c.getOrNull(i) ?: 0
            val b = cur.getOrNull(i) ?: 0
            if (a != b) return a > b
        }
        return false
    }

    /**
     * v1.2.22 (bug di Ale: "il download dell'aggiornamento fallisce quando
     * cambio rete"): la vecchia era UNA richiesta OkHttp nuda col catch che
     * tornava null: il cambio wifi<->dati ammazzava il socket a meta' dei
     * 165 MB e il download moriva. Ora: retry SOLO sugli errori di
     * trasporto (il cambio rete), con RIPRESA Range "bytes=<gia'>-" cosi'
     * la barra NON riparte da zero, marker dell'URL per non impastare APK
     * di versioni diverse e gestione del 416 (APK gia' intero in cache).
     */
    @Suppress("UNREACHABLE_CODE")
    suspend fun downloadApkToCache(
        context: Context,
        url: String,
        // v1.2.26 (richiesta di Ale): oltre alla percentuale anche i BYTE
        // scaricati e totali, per la barra "10% di 300 MB"
        onProgress: (pct: Int, doneBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> }
    ): File? = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val file = File(dir, "socialgrab_update.apk")
            val marker = File(dir, "socialgrab_update.url")
            // Se l'URL e' cambiato (versione diversa) l'APK in cache e'
            // di un'altra versione: via tutto, si riparte da zero.
            if (!file.exists() || !marker.exists() || marker.readText() != url) {
                if (file.exists()) file.delete()
                marker.writeText(url)
            }
            val netDelaysMs = longArrayOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L)
            var netAttempt = 0
            var total = -1L
            var downloaded = if (file.exists()) file.length() else 0L
            while (true) {
                try {
                    val rb = Request.Builder().url(url)
                        .header("User-Agent", "SocialGrab-Android")
                    if (downloaded > 0L) rb.header("Range", "bytes=$downloaded-")
                    StealthHttpClient.client().newCall(rb.build()).execute().use { response ->
                        if (response.code == 416) {
                            // Range oltre la fine: l'APK in cache e' gia'
                            // INTERO. Lo riuso cosi' il download non riparte.
                            return@withContext file
                        }
                        if (!response.isSuccessful) return@withContext null
                        val body = response.body ?: return@withContext null
                        if (response.code == 200 && downloaded > 0L) {
                            // Il server ha ignorato il Range: file intero,
                            // la cache monca si butta e si riparte da zero.
                            file.delete()
                            downloaded = 0L
                            total = body.contentLength()
                        } else if (response.code == 206) {
                            // Ripresa ok: totale dal Content-Range
                            // ("bytes start-end/total").
                            val cr = response.header("Content-Range")
                            total = cr?.substringAfterLast('/')?.toLongOrNull()
                                ?: body.contentLength()
                        } else {
                            total = body.contentLength()
                        }
                        if (total > 0L && downloaded > total) {
                            // Cache piu' lunga del totale (residuo di un APK
                            // diverso): tronco al totale esatto.
                            RandomAccessFile(file, "rw").use { it.setLength(total) }
                            downloaded = total
                        }
                        if (total > 0L && downloaded >= total) return@withContext file
                        var truncated = false
                        FileOutputStream(file, downloaded > 0L).use { out ->
                            val input = body.byteStream()
                            val buffer = ByteArray(64 * 1024)
                            var done = downloaded
                            if (downloaded > 0L && netAttempt > 0) {
                                val pct = if (total > 0L) (downloaded * 100 / total) else 0L
                                AppLogger.log("UPDATE", "RETE RIPRESA: continuo da $downloaded byte ($pct%)")
                            }
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                done += read
                                if (total > 0L) onProgress(((done * 100) / total).toInt(), done, total)
                            }
                            if (total > 0L && done < total) truncated = true
                            downloaded = done
                        }
                        if (truncated) throw IOException("corpo troncato senza errore")
                        return@withContext file
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Si riprova SOLO se la rete e' caduta (cambio
                    // wifi<->dati, socket ammazzato a meta'): gli errori
                    // HTTP o di disco ritornano null subito.
                    if (!isTransportError(e)) return@withContext null
                    if (netAttempt >= netDelaysMs.size) return@withContext null
                    AppLogger.log("UPDATE", "RETE CADUTA (${e.javaClass.simpleName}): RIPRENDO da dove ero")
                    delay(netDelaysMs[netAttempt])
                    netAttempt++
                    if (file.exists()) downloaded = file.length()
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * v1.2.22: errori di TRASPORTO (rete caduta, socket chiuso, cambio
     * wifi<->dati): solo questi valgono un retry. Tutto il resto (404,
     * disco pieno, JSON rotto...) ritorna null senza riprovare.
     */
    private fun isTransportError(e: Throwable): Boolean {
        if (e is IOException) return true
        val s = (e.message ?: "") + " " + e.javaClass.simpleName
        return s.contains("network changed", true) ||
            s.contains("connection closed", true) ||
            s.contains("connection reset", true) ||
            s.contains("broken pipe", true) ||
            s.contains("timed out", true) ||
            s.contains("failed to connect", true)
    }

    fun launchInstaller(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
        // FIX v1.1.26 (richiesta di Ale): quando parte l'installazione
        // dell'aggiornamento l'app deve CHIUDERSI COMPLETAMENTE, non restare
        // aperta ne' in background.
        // FIX v1.1.38 (dal log di Ale: "NON SI CHIUDE, resta in esecuzione nel
        // task manager"): il kill del processo DA SOLO non basta, perche'
        // WorkManager RIAVVIA il processo per i job pendenti (i retry dei
        // download) e il servizio foreground e' sticky. Prima del kill:
        // cancelAllWork + notifiche via. Poi kill + exit come cintura e
        // bretelle.
        // FIX v1.1.61 (dal test di Ale: "l'app continua a non chiudersi
        // quando aggiorna, resta sempre in background"): DUE cause vere.
        // (1) cancelAllWork e' ASINCRONA: il kill partiva PRIMA che
        // WorkManager registrasse le cancellazioni, e JobScheduler
        // RIAVVIA il processo appena ammazzato per i job pendenti.
        // getResult().get() aspetta che la cancellazione sia COMPLETA
        // (max 5s) prima di killare.
        // (2) finishAffinity chiude le activity ma il task RESTA nella
        // lista dei recenti del task manager: finishAndRemoveTask lo
        // toglie anche da li', e in piu' si chiudono TUTTI i task.
        AppLogger.log("UPDATE", "Aggiornamento: chiudo tutto (lavori, notifiche, task) e killo il processo")
        runCatching {
            androidx.work.WorkManager.getInstance(context)
                .cancelAllWork().getResult().get(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        runCatching {
            // v1.1.61: il servizio foreground dei download e' STICKY: se
            // resta registrato al momento del kill, Android riavvia il
            // processo per farlo ripartire
            context.stopService(
                android.content.Intent().setClassName(
                    context, "androidx.work.impl.foreground.SystemForegroundService"
                )
            )
        }
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.cancelAll()
        }
        runCatching {
            (context as? android.app.Activity)?.finishAndRemoveTask()
        }
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.appTasks.forEach { t -> runCatching { t.finishAndRemoveTask() } }
        }
        android.os.Process.killProcess(android.os.Process.myPid())
        kotlin.system.exitProcess(0)
    }
}

object UpdateBus {
    /** Nuova versione trovata, in attesa di conferma utente. */
    val available = MutableStateFlow<UpdateChecker.Update?>(null)

    // FIX v1.2.4 (bug di Ale): il check non parte piu' nello scope della
    // pagina Impostazioni, che viene smontata appena cambi tab (la coroutine
    // moriva a meta' e il dialog non usciva piu'): lo scope vive qui e il
    // dialog dell'aggiornamento esce anche se sei gia' andato su Home
    private val checkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun checkNow(currentVersion: String, onResult: suspend (UpdateChecker.CheckResult) -> Unit = {}) {
        checkScope.launch {
            val result = UpdateChecker.check(currentVersion)
            if (result is UpdateChecker.CheckResult.Available) {
                available.value = result.update
            }
            withContext(Dispatchers.Main) { onResult(result) }
        }
    }

    /**
     * v1.2.3: download dell'aggiornamento in corso nel UpdateService.
     * v1.2.26 (richiesta di Ale): anche i byte scaricati e totali, per la
     * barra in alto "10% di 300 MB"
     */
    data class DownloadState(val progress: Int, val doneBytes: Long = 0L, val totalBytes: Long = 0L)

    val download = MutableStateFlow<DownloadState?>(null)
}
