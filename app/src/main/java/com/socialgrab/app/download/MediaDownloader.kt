package com.socialgrab.app.download

import android.util.Log
import com.socialgrab.app.extract.MediaKind
import com.socialgrab.app.extract.ExtractedContent
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Eccezione lanciata quando il server risponde 200 ma il contenuto non e' il media atteso
 * (es. logo/placeholder TikTok al posto del video).
 */
class BadMediaException(message: String) : IOException(message)

object MediaDownloader {

    /**
     * FIX v1.1.15 (TikTok 403): il download DEVE usare il client condiviso
     * di StealthHttpClient, che porta il CookieJar con matching di dominio.
     * I cookie lasciati dal fetch della pagina www.tiktok.com servono al CDN
     * v16-webapp-prime.tiktok.com: senza, risponde 403. Un OkHttpClient()
     * nuovo li buttava via (bug v1.1.14).
     */

    /**
     * Scarica [url] dentro [destFile] (senza estensione: verra' decisa dal Content-Type).
     * [kind] serve a scegliere l'estensione quando il server non dichiara un MIME utile.
     * Valida i magic bytes: un "video" che in realta' e' una immagine (logo/placeholder)
     * provoca [BadMediaException] invece di salvare un file inutile.
     */
    suspend fun download(
        url: String,
        destFile: File,
        kind: MediaKind? = null,
        onProgress: (Int) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", StealthHttpClient.UA_CHROME_MOBILE)
            .header("Accept", "*/*")
            .header("Referer", refererFor(url))
        val request = builder.build()

        var mime: String? = null
        var bodyBytes: ByteArray? = null
        StealthHttpClient.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP " + response.code + " per " + hostOf(url))
            }
            mime = response.header("Content-Type")
            Log.d("MediaDownloader", "Content-Type risposta: " + mime + " | url: " + hostOf(url))
            val body = response.body ?: throw IOException("Risposta senza body")
            val total = body.contentLength()
            val sink = RandomAccessFile(destFile, "rw").use { raf ->
                val source = body.byteStream()
                val buf = ByteArray(64 * 1024)
                var read: Int
                var done = 0L
                while (true) {
                    read = source.read(buf)
                    if (read == -1) break
                    raf.write(buf, 0, read)
                    done += read
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        onProgress(pct.coerceIn(0, 100))
                    }
                }
                raf
            }
            // Rilegge il file per la validazione magic bytes
            bodyBytes = if (destFile.length() <= 8L * 1024 * 1024) destFile.readBytes() else null
        }

        // ----- Validazione magic bytes -----
        val bytes = bodyBytes ?: destFile.readBytes()
        if (kind == MediaKind.VIDEO && !looksLikeVideo(bytes)) {
            destFile.delete()
            throw BadMediaException(
                "Il server ha risposto 200 ma non ha mandato un video (magicLabel=" + magicLabel(bytes) +
                    ", " + bytes.size + " byte). Probabile placeholder/logo: token scaduti o IP marcato."
            )
        }
        if (kind == MediaKind.PHOTO && looksLikeHtml(bytes)) {
            destFile.delete()
            throw BadMediaException(
                "Il server ha risposto 200 ma ha mandato HTML invece della foto (magicLabel=" + magicLabel(bytes) + ")."
            )
        }

        val ext = extensionFor(url, mime, kind)
        val finalFile = File(destFile.parentFile, destFile.nameWithoutExtension + "." + ext)
        if (finalFile.absolutePath != destFile.absolutePath) {
            destFile.renameTo(finalFile)
        }
        finalFile
    }

    private fun refererFor(url: String): String {
        return when {
            url.contains("tiktok") -> "https://www.tiktok.com/"
            url.contains("cdninstagram") || url.contains("fbcdn") -> "https://www.instagram.com/"
            url.contains("threads") -> "https://www.threads.com/"
            else -> "https://www.google.com/"
        }
    }

    private fun hostOf(url: String): String {
        return try {
            java.net.URI(url).host ?: url
        } catch (e: Exception) {
            url.substringBefore('/')
        }
    }

    /**
     * MP4: ftyp box tra i primi 32 byte. WebM/EBML: magic 0x1A45DFA3.
     * Un video vero e' anche grande: sotto i 50KB e' quasi sicuramente un placeholder.
     */
    private fun looksLikeVideo(b: ByteArray): Boolean {
        if (b.size < 50 * 1024) return false
        val head = b.take(32)
        val ftyp = head.indexOf(0x66) >= 0 && run {
            // cerca la sequenza 'f','t','y','p'
            for (i in 0 until head.size - 4) {
                if (head[i] == 0x66.toByte() && head[i + 1] == 0x74.toByte() &&
                    head[i + 2] == 0x79.toByte() && head[i + 3] == 0x70.toByte()
                ) return true
            }
            false
        }
        val ebml = b.size >= 4 && b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() &&
            b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()
        return ftyp || ebml
    }

    private fun looksLikeHtml(b: ByteArray): Boolean {
        if (b.size < 8) return false
        val head = String(b, 0, minOf(256, b.size), Charsets.UTF_8).trim().lowercase()
        return head.startsWith("<!doctype html") || head.startsWith("<html")
    }

    private fun magicLabel(b: ByteArray): String {
        if (b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) return "JPEG (il logo?)"
        if (b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte()) return "PNG"
        if (looksLikeHtml(b)) return "HTML"
        if (b.size < 1024) return "binario piccolo (" + b.size + "B)"
        return "sconosciuto (" + b.size + "B)"
    }

    /**
     * Decide l'estensione: 1) Content-Type, 2) estensione nell'URL, 3) [kind].
     */
    fun extensionFor(url: String, mime: String?, kind: MediaKind?): String {
        val m = (mime ?: "").lowercase()
        when {
            m.contains("mp4") -> return "mp4"
            m.contains("webm") -> return "webm"
            m.contains("quicktime") -> return "mov"
            m.contains("jpeg") || m.contains("jpg") -> return "jpg"
            m.contains("png") -> return "png"
            m.contains("webp") -> return "webp"
        }
        val fromUrl = url.substringBefore('?').substringAfterLast('/', "")
        if (fromUrl.contains('.')) {
            val ext = fromUrl.substringAfterLast('.').lowercase()
            if (ext in listOf("mp4", "webm", "mov", "jpg", "jpeg", "png", "webp")) return ext
        }
        return when (kind) {
            MediaKind.VIDEO -> "mp4"
            MediaKind.PHOTO -> "jpg"
            null -> "bin"
        }
    }
}
