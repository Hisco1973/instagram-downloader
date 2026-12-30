package com.socialgrab.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.socialgrab.app.data.ContentRepository

class SocialGrabApp : Application() {

    lateinit var repository: ContentRepository
        private set

    override fun onCreate() {
        super.onCreate()
        appInstance = this
        repository = ContentRepository(this)
        com.socialgrab.app.core.AppLogger.init(this)
        // v1.1.67: lo UA di sistema ripulito (usato da estrazione, API e siti a
        // mano) va calcolato UNA volta all'avvio, fuori dal main thread
        val appCtx = this
        Thread({ com.socialgrab.app.net.StealthHttpClient.initSystemUa(appCtx) }, "sg-ua-init").start()
        com.socialgrab.app.core.AppLogger.log("APP", "Avvio SocialGrab v" + com.socialgrab.app.BuildConfig.VERSION_NAME + " (build " + com.socialgrab.app.BuildConfig.VERSION_CODE + ")")
        // FIX v1.1.22: acchiappa ogni crash non gestito e scrive lo stack
        // trace esatto in Download/socialgrab_crash_<data>.txt, leggibile
        // con il file manager anche se l'app non resta aperta. Serve per
        // diagnosticare i crash a ogni tocco comparsi con v1.1.21.
        com.socialgrab.app.core.CrashHandler.install(this)
        // FIX v1.2.3 (richiesta di Ale, "impegnati e fai le cose per bene"):
        // cane da guardia ANR: se il thread dell'interfaccia resta bloccato
        // piu' di 3 secondi scrive nel log lo STACK del thread principale:
        // il colpevole esce con nome e cognome, niente piu' freeze misteriosi
        com.socialgrab.app.core.AnrWatchdog.install(this)
        // FIX v1.2.5 (crash nativo del 4K, "chiusa a causa di un bug" del
        // 31/12): i crash dentro la libreria C++ (SIGSEGV ecc.) NON passano
        // dal CrashHandler Java. Ora la libreria li scrive in
        // filesDir/native_crash.txt prima di morire: qui all'avvio butto il
        // rapporto nel log, se c'e', e registro il path per il prossimo.
        runCatching {
            val report = java.io.File(filesDir, "native_crash.txt")
            if (report.exists()) {
                com.socialgrab.app.core.AppLogger.log(
                    "RENDI4K",
                    "CRASH NATIVO catturato (crash precedente):\n" + report.readText()
                )
                report.delete()
            }
            com.socialgrab.app.upscale.UpscaleNative.setCrashReportPath(report.absolutePath)
        }
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val downloads = NotificationChannel(
                CHANNEL_DOWNLOADS,
                "Download dei contenuti",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Progresso e esito dei download" }
            // FIX v1.1.21 (richiesta di Ale): canale dedicato al download
            // COMPLETATO, con SUONO (IMPORTANCE_HIGH). Il canale "downloads"
            // era LOW (silenzioso) e la notifica di fine non suonava mai.
            val downloadsDone = NotificationChannel(
                CHANNEL_DOWNLOADS_DONE,
                "Download completati",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Suona quando un download finisce: scaricati N file dell'account"
            }
            val saves = NotificationChannel(
                CHANNEL_SAVES,
                "Salvataggi in galleria",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Conferma del salvataggio in galleria o Download" }
            manager.createNotificationChannel(downloads)
            manager.createNotificationChannel(downloadsDone)
            manager.createNotificationChannel(saves)
        }
    }

    companion object {
        const val CHANNEL_DOWNLOADS = "downloads"
        const val CHANNEL_DOWNLOADS_DONE = "downloads_done"
        const val CHANNEL_SAVES = "saves"
        const val NOTIF_DOWNLOAD = 1001
        const val NOTIF_SAVE = 1002

        @Volatile
        lateinit var appInstance: SocialGrabApp
            private set

        fun get(): SocialGrabApp = appInstance
    }
}
