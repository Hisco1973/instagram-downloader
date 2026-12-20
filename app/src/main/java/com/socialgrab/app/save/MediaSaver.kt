package com.socialgrab.app.save

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * Salvataggio in Galleria e in Download tramite MediaStore, senza permessi
 * di storage su Android 10+; su Android 8-9 scrive nella cartella pubblica
 * (richiede il permesso WRITE_EXTERNAL_STORAGE concesso a runtime).
 */
object MediaSaver {

    fun hasWritePermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 29 ||
            androidx.core.content.ContextCompat.checkSelfPermission(
                context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /**
     * v1.1.18: subfolder opzionale = nome della categoria di Ale
     * (es. "Sfondi 4K" -> Pictures/SocialGrab/Sfondi 4K). null = cartella
     * normale di prima.
     */
    fun saveToGallery(context: Context, file: File, isVideo: Boolean, displayName: String, subfolder: String? = null): Uri {
        val mime = if (isVideo) "video/mp4" else mimeFor(file)
        val safeFolder = subfolder?.replace(Regex("[^A-Za-z0-9 ._-]"), "")?.trim()?.takeIf { it.isNotEmpty() }
        if (Build.VERSION.SDK_INT >= 29) {
            val collection = if (isVideo)
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    (if (isVideo) Environment.DIRECTORY_MOVIES + "/SocialGrab"
                    else Environment.DIRECTORY_PICTURES + "/SocialGrab") +
                        (safeFolder?.let { "/" + it } ?: "")
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(collection, values) ?: throw IOException("Impossibile creare il file in galleria")
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: throw IOException("Impossibile scrivere il file in galleria")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } else {
            @Suppress("DEPRECATION")
            val dir = if (isVideo)
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "SocialGrab" + (safeFolder?.let { "/" + it } ?: ""))
            else
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "SocialGrab" + (safeFolder?.let { "/" + it } ?: ""))
            dir.mkdirs()
            val dest = File(dir, displayName)
            file.copyTo(dest, overwrite = true)
            return Uri.fromFile(dest)
        }
    }

    fun saveToDownloads(context: Context, file: File, displayName: String): Uri {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeFor(file))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SocialGrab")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Impossibile creare il file in Download")
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: throw IOException("Impossibile scrivere il file in Download")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            val dest = File(dir, displayName)
            file.copyTo(dest, overwrite = true)
            return Uri.fromFile(dest)
        }
    }

    /** Esporta i metadata come file di testo accanto ai media salvati. */
    fun saveMetadata(context: Context, text: String, displayName: String): Uri? {
        val tmp = File(context.cacheDir, displayName)
        tmp.writeText(text, Charsets.UTF_8)
        return try {
            saveToDownloads(context, tmp, displayName)
        } finally {
            tmp.delete()
        }
    }

    private fun mimeFor(file: File): String = when (file.extension.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "webm" -> "video/webm"
        "mp4", "3gp" -> "video/mp4"
        "txt" -> "text/plain"
        "json" -> "application/json"
        else -> "application/octet-stream"
    }

    fun existingInGallery(context: Context, displayName: String, isVideo: Boolean): Uri? {
        val collection = if (Build.VERSION.SDK_INT >= 29) {
            if (isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            @Suppress("DEPRECATION")
            val dir = if (isVideo)
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "SocialGrab")
            else
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "SocialGrab")
            return File(dir, displayName).takeIf { it.exists() }?.let { Uri.fromFile(it) }
        }
        return context.contentResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(displayName),
            null
        )?.use { cursor -> if (cursor.moveToFirst()) Uri.withAppendedPath(collection, cursor.getLong(0).toString()) else null }
    }

    fun existingInDownloads(context: Context, displayName: String): Uri? {
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return File(dir, displayName).takeIf { it.exists() }?.let { Uri.fromFile(it) }
        }
        return context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(displayName),
            null
        )?.use { cursor -> if (cursor.moveToFirst()) Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0).toString()) else null }
    }

    fun deleteByUri(context: Context, uri: Uri) {
        runCatching { context.contentResolver.delete(uri, null, null) }
    }

    /**
     * FIX v1.1.27 (richiesta di Ale: "Elimina post + file" deve cancellare
     * anche le copie sul telefono): cancella TUTTE le copie con quel nome in
     * Galleria (Immagini e Video, incluse le sottocartelle delle categorie).
     * Ritorna quante ne ha cancellate.
     */
    fun deleteAllGalleryCopies(context: Context, displayName: String, isVideo: Boolean): Int {
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val dirs = listOf(
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "SocialGrab"),
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "SocialGrab")
            )
            var n = 0
            for (d in dirs) {
                val f = File(d, displayName)
                if (f.isFile && f.delete()) n++
                // sottocartelle delle categorie
                d.listFiles()?.forEach { sub ->
                    val sf = File(sub, displayName)
                    if (sf.isFile && sf.delete()) n++
                }
            }
            return n
        }
        val collection = if (isVideo)
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        var n = 0
        context.contentResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(displayName),
            null
        )?.use { cursor ->
            val ids = mutableListOf<Long>()
            while (cursor.moveToNext()) ids.add(cursor.getLong(0))
            for (id in ids) {
                val uri = Uri.withAppendedPath(collection, id.toString())
                if (runCatching { context.contentResolver.delete(uri, null, null) }.isSuccess) n++
            }
        }
        return n
    }

    /**
     * FIX v1.1.27: cancella TUTTE le copie con quel nome in Download (le
     * vecchie copie dei media e i file metadata.txt). Ritorna il numero.
     */
    fun deleteAllDownloadsCopies(context: Context, displayName: String): Int {
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            var n = 0
            val f = File(dir, displayName)
            if (f.isFile && f.delete()) n++
            val sub = File(dir, "SocialGrab")
            val sf = File(sub, displayName)
            if (sf.isFile && sf.delete()) n++
            return n
        }
        var n = 0
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(displayName),
            null
        )?.use { cursor ->
            val ids = mutableListOf<Long>()
            while (cursor.moveToNext()) ids.add(cursor.getLong(0))
            for (id in ids) {
                val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                if (runCatching { context.contentResolver.delete(uri, null, null) }.isSuccess) n++
            }
        }
        return n
    }
}
