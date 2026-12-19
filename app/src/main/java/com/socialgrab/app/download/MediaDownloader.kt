package com.socialgrab.app.download

import com.socialgrab.app.extract.MediaKind
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * Download streaming su file con progresso in percentuale:
 * gestisce anche video grandi senza caricare tutto in memoria.
 */
object MediaDownloader {

    suspend fun download(url: String, destFile: File, onProgress: (Int) -> Unit = {}): File =
        withContext(Dispatchers.IO) {
            destFile.parentFile?.mkdirs()
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", com.socialgrab.app.net.StealthHttpClient.UA_CHROME_MOBILE)
                .header("Accept", "*/*")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            // Il CDN video di TikTok risponde 403 senza il Referer giusto:
            // vale per QUALSIASI host tiktok (tiktok.com, webapp-prime, cdn, ...)
            if (url.contains("tiktok", ignoreCase = true)) {
                builder.header("Referer", "https://www.tiktok.com/")
            }
            val request = builder.build()
            com.socialgrab.app.core.AppLogger.log(
                "DOWNLOAD", "GET ${url.take(120)} (referer=${request.header("Referer") != null})"
            )
            StealthHttpClient.client().newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Errore download: codice ${response.code}")
                val body = response.body ?: throw IOException("Risposta vuota dal server")
                val total = body.contentLength()
                destFile.outputStream().use { out ->
                    val input = body.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var lastPct = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val pct = ((downloaded * 100) / total).toInt()
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    out.flush()
                }
            }
            destFile
        }

    fun extensionFor(url: String, mimeType: String?, kind: MediaKind? = null): String {
        // FIX v1.1.13: gli URL dei CDN (TikTok in testa) non hanno estensione,
        // e i video finivano salvati come 1.jpg. Per un VIDEO il tipo lo dice
        // il kind: mp4 a meno che l'URL non dica esplicitamente webm.
        if (kind == MediaKind.VIDEO) {
            return Regex("""\.(mp4|webm)(?:\?|$)""").find(url)?.groupValues?.get(1)?.lowercase()
                ?: "mp4"
        }
        val fromMime = when (mimeType) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            else -> null
        }
        if (fromMime != null) return fromMime
        val fromUrl = Regex("""\.(jpe?g|png|webp|mp4|webm|heic)(?:\?|$)""").find(url)?.groupValues?.get(1)?.lowercase()
        return fromUrl ?: "jpg"
    }
}
