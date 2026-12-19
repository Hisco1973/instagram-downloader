package com.socialgrab.app.util

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

/**
 * Apre un media locale con l'app nativa del telefono (galleria per le foto,
 * con zoom incluso; player di sistema per i video). Nessun viewer custom.
 */
object MediaViewer {

    fun open(context: Context, file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(
                context, context.packageName + ".fileprovider", file
            )
            val mime = when (file.extension.lowercase()) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "webm" -> "video/webm"
                else -> "video/mp4"
            }
            context.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
