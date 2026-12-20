package com.socialgrab.app.core

import android.content.Context
import android.os.Build
import com.socialgrab.app.BuildConfig
import com.socialgrab.app.save.MediaSaver
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * FIX v1.1.22 (diagnosi per Ale): l'app v1.1.21 si chiude con "si e'
 * interrotto" a ogni tocco e il log interno e' irraggiungibile perche'
 * l'app non resta aperta. Questo handler intercetta OGNI crash non
 * gestito, scrive lo stack trace esatto su file e lo copia nella
 * cartella Download PUBBLICA del telefono, cosi' il report si puo'
 * leggere e inviare anche se l'app non si riapre piu'.
 */
object CrashHandler {

    private const val CRASH_NAME = "socialgrab_crash.txt"

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // Massima difesa: se anche la scrittura del report fallisse,
            // il crash deve comunque seguire il percorso normale di sistema
            runCatching { writeReport(context, thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun writeReport(context: Context, thread: Thread, throwable: Throwable) {
        val stamp = SimpleDateFormat("dd/MM/yyyy HH:mm:ss.SSS", Locale.ITALY).format(Date())
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val report = buildString {
            appendLine("=== CRASH SocialGrab ===")
            appendLine("Data: $stamp")
            appendLine("Versione app: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Dispositivo: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Thread: ${thread.name}")
            appendLine()
            appendLine(sw.toString())
        }

        // 1) report interno cumulativo: sopravvive a riavvii e reinstalli
        //    finche' i dati non vengono cancellati
        val internal = File(context.filesDir, CRASH_NAME)
        runCatching { internal.appendText(report + System.lineSeparator()) }

        // 2) traccia anche nel log diagnostico consultabile in-app
        runCatching {
            AppLogger.log(
                "CRASH",
                "${throwable.javaClass.simpleName}: ${throwable.message} (report completo in $CRASH_NAME)"
            )
        }

        // 3) copia pubblica in Download: leggibile con qualunque file
        //    manager anche se l'app non si apre. Nome con timestamp per
        //    non confondere i crash tra loro.
        runCatching {
            val fileStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALY).format(Date())
            MediaSaver.saveToDownloads(context, internal, "socialgrab_crash_$fileStamp.txt")
        }
    }
}
