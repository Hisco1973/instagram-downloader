package com.socialgrab.app.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import java.io.File

/**
 * Generatore di miniature LEGGERE (pochi KB) per la galleria in-app:
 * la cronologia mostra queste thumb invece dei file originali, così aprire
 * l'app resta veloce anche con decine di post da 20 foto.
 * L'originale viene caricato solo quando lo apri a schermo intero.
 *
 * v1.1.16: richiesta di Ale - prima la griglia caricava i file originali
 * (anche da 1,8 MB l'uno) come anteprime.
 */
object ThumbnailGenerator {

    const val MAX_SIDE = 320
    const val JPEG_QUALITY = 72

    /**
     * Genera una miniatura JPEG di [source] in [dest].
     * Per i video estrae il primo frame con MediaMetadataRetriever.
     * Ritorna false se non ci riesce (l'UI allora usa l'originale).
     */
    fun generate(source: File, dest: File, isVideo: Boolean): Boolean {
        return try {
            val decoded = if (isVideo) frameFromVideo(source) else decodeScaled(source)
            val bitmap = decoded ?: return false
            val maxSide = maxOf(bitmap.width, bitmap.height).coerceAtLeast(1)
            val scale = MAX_SIDE.toFloat() / maxSide
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * scale).toInt().coerceAtLeast(1),
                    (bitmap.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else bitmap
            dest.parentFile?.mkdirs()
            dest.outputStream().use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            dest.length() > 0
        } catch (e: Exception) {
            // Miniatura fallita: non e' un errore bloccante, l'UI uscira'
            // l'originale come anteprima
            runCatching { dest.delete() }
            false
        }
    }

    private fun frameFromVideo(video: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.absolutePath)
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun decodeScaled(photo: File): Bitmap? {
        // Prima lettura: solo le dimensioni, poi decodifica ridotta
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(photo.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_SIDE &&
            bounds.outHeight / (sample * 2) >= MAX_SIDE
        ) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(photo.absolutePath, opts)
    }
}
