package com.socialgrab.app.download

import com.socialgrab.app.extract.MediaKind
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException

/**
 * Il server ha risposto con qualcosa che NON e' il media richiesto:
 * es. il CDN di TikTok con token scaduto o IP marcato risponde HTTP 200
 * con l'IMMAGINE DEL LOGO invece del video. Prima quei byte venivano
 * salvati in silenzio come se fossero il video (bug del "logo scaricato").
 */
class BadMediaException(message: String) : IOException(message)

/**
 * Download streaming su file con progresso in percentuale:
 * gestisce anche video grandi senza caricare tutto in memoria.
 */
object MediaDownloader {

    suspend fun download(
        url: String,
        destFile: File,
        onProgress: (Int) -> Unit = {},
        kind: MediaKind? = null
    ): File = withContext(Dispatchers.IO) {
            destFile.parentFile?.mkdirs()
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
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
                val contentType = response.header("Content-Type").orEmpty()
                com.socialgrab.app.core.AppLogger.log(
                    "DOWNLOAD", "Risposta: HTTP ${response.code}, Content-Type=$contentType"
                )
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
            // FIX v1.1.14: VALIDAZIONE di cio' che e' arrivato davvero. Il CDN
            // di TikTok a volte risponde 200 con l'immagine del LOGO invece
            // del video (token scaduto / IP marcato): quei byte non devono
            // piu' finire in archivio spacciati per il video.
            if (kind == MediaKind.VIDEO && !looksLikeVideo(destFile)) {
                val size = destFile.length()
                val what = magicLabel(destFile)
                destFile.delete()
                throw BadMediaException(
                    "il server ha risposto con $what di $size byte invece del video " +
                        "(placeholder: token scaduto o richieste troppe)"
                )
            }
            if (kind == MediaKind.PHOTO && looksLikeHtml(destFile)) {
                destFile.delete()
                throw BadMediaException("il server ha risposto con una pagina HTML invece della foto")
            }
            destFile
        }

    /** Un file e' un video solo se ha la firma MP4 (box ftyp) o WebM (EBML). */
    private fun looksLikeVideo(file: File): Boolean {
        if (file.length() < 50_000) return false
        val b = firstBytes(file, 12)
        if (b.size > 8 && b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
        ) return true
        if (b.size > 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() &&
            b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()
        ) return true
        return false
    }

    /** Una foto non inizia mai con '<': quello e' HTML (pagina di errore/captcha). */
    private fun looksLikeHtml(file: File): Boolean {
        if (file.length() > 2_000_000) return false
        val b = firstBytes(file, 64)
        return b.isNotEmpty() && b[0] == '<'.code.toByte()
    }

    /** Descrive cosa contiene davvero il file scaricato (per l'errore chiaro). */
    private fun magicLabel(file: File): String {
        val b = firstBytes(file, 12)
        return when {
            b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() ->
                "un'immagine JPEG (il logo?)"
            b.size > 3 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() ->
                "un'immagine PNG"
            b.size > 3 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() ->
                "un file RIFF/WEBP"
            file.length() < 50_000 -> "un file minuscolo (${file.length()} byte)"
            else -> "un file che non e' un video"
        }
    }

    private fun firstBytes(file: File, n: Int): ByteArray {
        if (!file.exists()) return ByteArray(0)
        val buf = ByteArray(n)
        file.inputStream().use { ins -> ins.read(buf) }
        return buf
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
