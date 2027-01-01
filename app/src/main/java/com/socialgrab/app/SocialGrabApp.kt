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
        // v1.2.17: i log di ncnn e del motore nativo finiscono DIRETTAMENTE
        // nel file di log dell'app (lo stesso che Ale esporta): l'errore
        // esatto di ncnn ("vkQueueSubmit failed", "out of compute queue",
        // errori dei layer) non sparisce piu' nel logcat di sistema
        runCatching {
            com.socialgrab.app.upscale.UpscaleNative.setNcnnLogPath(
                java.io.File(filesDir, "socialgrab_log.txt").absolutePath
            )
        }
        // v1.2.13 (richiesta di Ale): al PRIMO avvio di una versione nuova
        // l'app si pulisce DA SOLA, come un'installazione pulita MA senza
        // toccare NEMMENO 1 POST: svuota la cache di Android (la STESSA
        // del bottone "Svuota cache" nelle impostazioni dell'app) e butta
        // i modelli 4K/deblur, che si ricaricano FRESCHI dal pacchetto
        // nuovo al primo "Rendi 4K". Cosi' niente di vecchio si trascina
        // di aggiornamento in aggiornamento.
        //
        // COSA CANCELLA (solo questa whitelist, niente altro):
        //   1. La cache di Android dell'app (cacheDir, codeCacheDir,
        //      externalCacheDir): per contratto Android NON contiene MAI
        //      dati dell'utente, e' fatta apposta per essere svuotata.
        //   2. filesDir/models (modelli 4K e deblur): si ricopiano DA
        //      SOLI dagli assets del pacchetto NUOVO al primo uso
        //      (ensureModel/ensureDeblur ricreano le cartelle e ricopiano).
        //
        // COSA NON TOCCA NEANCHE CON UN DITO (garanzia voluta da Ale):
        //   - l'archivio dei media (filesDir/media): le foto e i video
        //     scaricati NON vengono nemmeno aperti, nemmeno 1 bit
        //   - le miniature (filesDir/thumbs)
        //   - il database della cronologia (Room)
        //   - le impostazioni (SharedPreferences): si rileggono da zero
        //     a OGNI avvio, cancellarle servirebbe solo a perdere tema,
        //     cartelle e account
        //   - le sessioni Instagram/Threads
        //   - Download e Galleria del telefono
        // La funzione non fa NESSUN delete fuori dalla whitelist sopra:
        // non esiste codice che cancelli media, thumbs, db o prefs.
        runVersionMigration()
        createNotificationChannels()
    }

    /**
     * v1.2.13: pulizia al primo avvio di una versione nuova (cache +
     * modelli, il resto intatto). Scatta SOLO quando cambia il
     * versionCode (aggiornamento o prima installazione): negli avvii
     * normali non fa NULLA, zero tocchi.
     */
    private fun runVersionMigration() {
        val prefs = getSharedPreferences("migration", MODE_PRIVATE)
        val last = prefs.getInt("last_version_code", -1)
        val current = com.socialgrab.app.BuildConfig.VERSION_CODE
        if (last == current) return
        Thread({
            val t0 = System.currentTimeMillis()
            com.socialgrab.app.core.AppLogger.log(
                "MIGRAZIONE",
                "primo avvio v" + com.socialgrab.app.BuildConfig.VERSION_NAME +
                    " (build " + current + ", build precedente " + last + "): svuoto la cache dell'app e butto i modelli vecchi (si ricaricano freschi dal pacchetto nuovo)"
            )
            // 1) cache di Android: per definizione mai dati utente
            runCatching {
                listOf(cacheDir, codeCacheDir, externalCacheDir).forEach { dir ->
                    if (dir != null && dir.exists()) {
                        dir.listFiles()?.forEach { it.deleteRecursively() }
                    }
                }
            }.onFailure {
                com.socialgrab.app.core.AppLogger.log("MIGRAZIONE", "cache: " + it.message)
            }
            // 2) modelli 4K e deblur: ensureModel/ensureDeblur li ricopiano
            //    dagli assets del pacchetto NUOVO al primo "Rendi 4K"
            runCatching {
                java.io.File(filesDir, "models").deleteRecursively()
            }.onFailure {
                com.socialgrab.app.core.AppLogger.log("MIGRAZIONE", "modelli: " + it.message)
            }
            // NOTA BENE: qui NON si cancella altro. Media (filesDir/media),
            // miniature, database, impostazioni e sessioni non vengono
            // toccati: questa funzione non li apre nemmeno.
            prefs.edit().putInt("last_version_code", current).apply()
            com.socialgrab.app.core.AppLogger.log(
                "MIGRAZIONE",
                "fatta in " + (System.currentTimeMillis() - t0) + " ms: cache svuotata e modelli buttati (si ricaricano da soli), media/database/impostazioni INTATTI"
            )
        }, "sg-migrate").start()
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
