package com.socialgrab.app.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/**
 * Aggiornamento in-app: controlla la Release piu' recente su GitHub, scarica
 * l'APK (SocialGrab_v1.x.x.apk) e avvia l'installazione sopra la versione
 * esistente, senza disinstallare nulla.
 */
object UpdateChecker {

    private const val REPO_LATEST =
        "https://api.github.com/repos/Hisco1973/instagram-downloader/releases/latest"

    data class Update(val version: String, val current: String, val apkUrl: String, val apkName: String)

    sealed class CheckResult {
        data class Available(val update: Update) : CheckResult()
        data class UpToDate(val current: String) : CheckResult()
        data class Failed(val reason: String) : CheckResult()
    }

    suspend fun check(currentVersion: String): CheckResult = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(REPO_LATEST)
                .header("User-Agent", "SocialGrab-Android")
                .header("Accept", "application/vnd.github+json")
                .header("Cache-Control", "no-cache")
                .build()
            StealthHttpClient.client().newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext CheckResult.Failed(
                        "GitHub ha risposto ${response.code} (API rate limit? Riprova tra poco)"
                    )
                }
                val json = runCatching {
                    JSONObject(response.body?.string().orEmpty())
                }.getOrElse { return@withContext CheckResult.Failed("risposta non valida da GitHub") }
                val tag = json.optString("tag_name").removePrefix("v")
                if (tag.isBlank()) return@withContext CheckResult.Failed("nessuna release trovata")
                if (!isNewer(tag, currentVersion)) return@withContext CheckResult.UpToDate(currentVersion)
                val assets = json.optJSONArray("assets")
                    ?: return@withContext CheckResult.Failed("release senza allegati APK")
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name")
                    if (name.endsWith(".apk")) {
                        return@withContext CheckResult.Available(
                            Update(
                                version = tag,
                                current = currentVersion,
                                apkUrl = asset.optString("browser_download_url"),
                                apkName = name
                            )
                        )
                    }
                }
                CheckResult.Failed("nessun APK trovato nella release v$tag")
            }
        } catch (e: Exception) {
            CheckResult.Failed(e.message ?: "errore di rete")
        }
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
     * Scarica l'APK nella cache e lancia il package installer di sistema.
     * Restituisce false se il download fallisce. Richiede che l'utente abbia
     * abilitato "Installa app sconosciute" per SocialGrab (richiesto una volta sola).
     */
    suspend fun downloadAndInstall(
        context: Context,
        url: String,
        onProgress: (Int) -> Unit = {}
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val file = File(dir, "socialgrab_update.apk")
            if (file.exists()) file.delete()
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "SocialGrab-Android")
                .build()
            StealthHttpClient.client().newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext false
                val body = response.body ?: return@withContext false
                val total = body.contentLength()
                file.outputStream().use { out ->
                    val input = body.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        done += read
                        if (total > 0) onProgress(((done * 100) / total).toInt())
                    }
                }
            }
            withContext(Dispatchers.Main) { launchInstaller(context, file) }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun launchInstaller(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }
}

object UpdateBus {
    /** Nuova versione trovata, in attesa di conferma utente. */
    val available = MutableStateFlow<UpdateChecker.Update?>(null)
}
