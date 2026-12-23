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
    // v1.1.25: offset del log all'avvio dell'app, per esportare solo la
    // sessione corrente (richiesta di Ale: il log completo e' lunghissimo)
    private var sessionStartBytes = 0L

    fun init(context: Context) {
        synchronized(lock) {
            val f = File(context.filesDir, LOG_NAME)
            logFile = f
            sessionStartBytes = if (f.exists()) f.length() else 0L
        }
    }

    /** Da chiamare se si vuole ridefinire l'inizio sessione (es. dopo un clear). */
    fun markSessionStart() {
        synchronized(lock) {
            sessionStartBytes = logFile?.length() ?: 0L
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
            sessionStartBytes = 0L
        }
        log("APP", "Log svuotato dall'utente")
    }

    /**
     * Copia il log nella cartella Download e restituisce true se riesce.
     * v1.1.25: sessionOnly = true esporta SOLO la sessione corrente (dal
     * momento in cui l'app e' stata aperta), cosi' il file resta corto.
     */
    fun exportToDownloads(context: Context, sessionOnly: Boolean = false): Boolean {
        val current = synchronized(lock) { logFile }
        if (current == null || !current.exists() || current.length() == 0L) return false
        return runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALY).format(Date())
            val source: File = if (sessionOnly) {
                val start = synchronized(lock) { sessionStartBytes }
                    .coerceIn(0L, current.length())
                if (start >= current.length()) return@runCatching false
                val tmp = File(context.cacheDir, "socialgrab_log_session_$stamp.txt")
                current.inputStream().use { input ->
                    input.skip(start)
                    tmp.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                if (tmp.length() == 0L) {
                    tmp.delete()
                    return@runCatching false
                }
                tmp
            } else {
                current
            }
            // FIX v1.1.43 (richiesta di Ale): la VERSIONE dell'app nel nome del file
            // esportato: niente piu' dubbi su quale build ha fatto il log
            val name = "socialgrab_v" + com.socialgrab.app.BuildConfig.VERSION_NAME + "_log_$stamp.txt"
            val ok = MediaSaver.saveToDownloads(context, source, name) != null
            if (source !== current) source.delete()
            ok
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
