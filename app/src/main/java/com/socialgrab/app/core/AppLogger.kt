package com.socialgrab.app.core

import android.content.Context
import com.socialgrab.app.save.MediaSaver
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log diagnostico progressivo e persistente dell'app: ogni passaggio di ogni
 * download (richieste HTTP, codici di risposta, media trovati, errori) viene
 * scritto qui. Esportabile in un file .txt dalle Impostazioni e svotabile
 * con un pulsante dedicato accanto a "Scarica".
 */
object AppLogger {

    private const val LOG_NAME = "socialgrab_log.txt"
    private val lock = Any()
    private var logFile: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            logFile = File(context.filesDir, LOG_NAME)
        }
    }

    fun log(scope: String, message: String) {
        synchronized(lock) {
            val file = logFile ?: return
            val ts = SimpleDateFormat("dd/MM/yyyy HH:mm:ss.SSS", Locale.ITALY).format(Date())
            runCatching {
                file.appendText("[$ts] [$scope] $message${System.lineSeparator()}")
            }
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            logFile = File(context.filesDir, LOG_NAME)
            runCatching { logFile?.delete() }
        }
        log("APP", "Log svuotato dall'utente")
    }

    /** Copia il log nella cartella Download e restituisce il file creato. */
    fun exportToDownloads(context: Context): Boolean {
        val current = synchronized(lock) { logFile }
        if (current == null || !current.exists() || current.length() == 0L) return false
        return runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALY).format(Date())
            MediaSaver.saveToDownloads(context, current, "socialgrab_log_$stamp.txt") != null
        }.getOrDefault(false)
    }

    fun readTail(maxChars: Int = 2000): String {
        synchronized(lock) {
            val file = logFile ?: return "(log vuoto)"
            if (!file.exists()) return "(log vuoto)"
            return runCatching {
                val text = file.readText()
                if (text.length <= maxChars) text else text.takeLast(maxChars)
            }.getOrDefault("(log non leggibile)")
        }
    }
}
