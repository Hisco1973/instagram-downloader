package com.socialgrab.app.download

import android.util.Log
import com.socialgrab.app.core.AppLogger
import com.socialgrab.app.extract.ExtractedContent
import com.socialgrab.app.extract.MediaKind
import com.socialgrab.app.net.StealthHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

    private const val TAG = "MediaDownloader"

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
     *
     * FIX v1.1.29 (log di Ale del 20/12/2026: "la storia la scarica ma i post
     * non scaricano piu'"): sulle FOTO dei post Instagram il CDN nuovo formato
     * (URL con ig_cache_key / ccb=7-5 / firma CAROUSEL_ITEM.xpidr, bucket
     * t51.71878) risponde **200 con corpo vuoto** alle richieste che non
     * sembrano caricamenti immagine del browser: nel log 9 foto su 0 byte su
     * 4 post diversi, mentre video e storie (URL vecchio formato) scaricavano
     * con lo stesso identico client. Ora, se la foto Instagram esce vuota o
     * arriva HTML/placeholder, si riprova con gli header ESATTI che manda
     * Chrome quando carica un <img> cross-site: Accept per immagini, Sec-Fetch-Dest:
     * image, Sec-Fetch-Mode: no-cors, Sec-Fetch-Site: cross-site e NESSUN
     * Referer (la policy strict-origin-when-cross-origin del browser non lo
     * manda sulle immagini cross-site). Il primo tentativo resta identico a
     * prima: video, storie, TikTok e Threads non cambiano di una virgola.
     */
    suspend fun download(
        url: String,
        destFile: File,
        kind: MediaKind? = null,
        onProgress: (Int) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        val attempts = buildAttempts(url, kind)
        var goodMime: String? = null
        var lastError: Exception? = null
        var ok = false
        // v1.2.20 (richiesta di Ale, URLATA a ragione): se la RETE cade
        // (wifi che salta, cambio wifi<->dati del telefono, buco di
        // copertura) il download NON muore piu' all'istante: si riprova
        // fino a 5 volte con attese crescenti (2s, 5s, 10s, 20s, 30s),
        // il tempo che la nuova linea si riallinei, e POI continua da dove
        // era rimasto. Vale per TUTTO: foto, video, post, profili, storie.
        // Solo errori di TRASPORTO (connessione caduta, timeout, DNS): un
        // 404 resta un 404 e non si aspetta niente.
        val netDelaysMs = longArrayOf(2000L, 5000L, 10000L, 20000L, 30000L)
        for ((index, attemptUrl) in attempts.withIndex()) {
            if (index > 0) {
                AppLogger.log(
                    "DL",
                    "CDN ha rifiutato la foto con gli header standard: riprovo con header da browser <img> (tentativo ${index + 1}/${attempts.size})"
                )
            }
            var netTry = 0
            var attemptDone = false
            while (!attemptDone) {
                try {
                    goodMime = downloadOnce(attemptUrl, destFile, kind, index > 0, onProgress)
                    attemptDone = true
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isTransportError(e) && netTry < netDelaysMs.size) {
                        val wait = netDelaysMs[netTry]
                        netTry++
                        AppLogger.log(
                            "DL",
                            "RETE CADUTA (${e.javaClass.simpleName}: ${e.message}): aspetto ${wait / 1000} s e ci riprovo (tentativo di rete $netTry/${netDelaysMs.size})"
                        )
                        delay(wait)
                    } else {
                        if (lastError == null) lastError = e
                        Log.w(TAG, "Tentativo ${index + 1}/${attempts.size} fallito: ${e.javaClass.simpleName}: ${e.message}")
                        attemptDone = true
                    }
                }
            }
            if (destFile.length() >= 100) {
                ok = true
                break
            }
            Log.w(TAG, "Risposta 200 con corpo vuoto (${destFile.length()} byte) da ${hostOf(attemptUrl)}")
            if (index == 0) {
                AppLogger.log("DL", "CDN vuoto: 200 senza contenuti da ${hostOf(url)} (${destFile.length()} byte)")
            }
        }
        if (!ok) {
            runCatching { destFile.delete() }
            throw lastError ?: IOException("Il CDN ha risposto 200 ma con corpo vuoto per ${hostOf(url)}")
        }
        val ext = extensionFor(url, goodMime, kind)
        val finalFile = File(destFile.parentFile, destFile.nameWithoutExtension + "." + ext)
        if (finalFile.absolutePath != destFile.absolutePath) {
            destFile.renameTo(finalFile)
        }
        finalFile
    }

    /**
     * FIX v1.1.29: la retry con header browser si attiva SOLO per le foto dei
     * CDN Instagram (cdninstagram / fbcdn): e' li' che il nuovo pipeline
     * risponde 200 con corpo vuoto. Per tutto il resto (video, TikTok,
     * Threads) un solo tentativo, esattamente come prima.
     */
    private fun buildAttempts(url: String, kind: MediaKind?): List<String> {
        val instagramCdn = url.contains("cdninstagram") || url.contains("fbcdn")
        val photo = kind == MediaKind.PHOTO || (kind == null && url.contains("stp="))
        return if (instagramCdn && photo) listOf(url, url, url) else listOf(url)
    }

    /**
     * Un singolo tentativo di download: scrive il body in [destFile]
     * (azzerandolo prima, perche' i tentativi di fallback riutilizzano lo
     * stesso file) e valida i magic bytes. Ritorna il Content-Type.
     */
    private fun downloadOnce(
        url: String,
        destFile: File,
        kind: MediaKind?,
        browserImageHeaders: Boolean,
        onProgress: (Int) -> Unit
    ): String? {
        val builder = Request.Builder()
            .url(url)
            // v1.1.68 (audit): UA del dispositivo VERO, non il Pixel 8
            // fisso del 2024: i download devono mostrare lo STESSO
            // profilo dell'estrazione sulla stessa sessione
            .header("User-Agent", StealthHttpClient.ua())
        if (browserImageHeaders) {
            // Profilo di Chrome che carica un <img> cross-site: e' cosi' che
            // la WebView di estrazione ottiene le foto che a OkHttp arrivano
            // vuote (FIX v1.1.29). Il Referer NON si manda: la policy del
            // browser (strict-origin-when-cross-origin) lo omette sulle
            // immagini cross-site.
            builder.header("Accept", "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
                .header("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
                .header("Sec-Fetch-Dest", "image")
                .header("Sec-Fetch-Mode", "no-cors")
                .header("Sec-Fetch-Site", "cross-site")
        } else {
            builder.header("Accept", "*/*")
                .header("Referer", refererFor(url))
        }
        val request = builder.build()

        var mime: String? = null
        StealthHttpClient.client().newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP " + response.code + " per " + hostOf(url))
            }
            mime = response.header("Content-Type")
            Log.d(TAG, "Content-Type risposta: " + mime + " | url: " + hostOf(url))
            val body = response.body ?: throw IOException("Risposta senza body")
            val total = body.contentLength()
            RandomAccessFile(destFile, "rw").use { raf ->
                raf.setLength(0)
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
            }
        }

        // ----- Validazione magic bytes -----
        val bodyBytes = if (destFile.length() <= 8L * 1024 * 1024) destFile.readBytes() else null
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
        return mime
    }

    /**
     * v1.2.20: errori di TRASPORTO (rete caduta, cambio rete, timeout, DNS):
     * SOLO questi si riprovano con attesa, perche' la linea puo' TORNARE.
     * Un HTTP 4xx/5xx o un placeholder del server non e' un problema di
     * linea: ritentare servirebbe solo a perdere tempo.
     */
    private fun isTransportError(e: Exception): Boolean {
        if (e is BadMediaException) return false
        if (e is java.net.UnknownHostException) return true
        if (e is java.net.SocketTimeoutException) return true
        if (e is java.net.ConnectException) return true
        if (e is java.net.SocketException) return true
        if (e is javax.net.ssl.SSLException) return true
        val m = (e.message ?: "").lowercase()
        return m.contains("failed to connect") || m.contains("connection reset") || m.contains("broken pipe") ||
            m.contains("econnreset") || m.contains("econnrefused") || m.contains("enetunreach") ||
            m.contains("etimedout") || m.contains("software caused connection abort")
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
