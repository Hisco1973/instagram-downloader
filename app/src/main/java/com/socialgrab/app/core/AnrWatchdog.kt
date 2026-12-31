package com.socialgrab.app.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * v1.2.3: cane di guardia ANR. Il thread dell'interfaccia "batte il cuore"
 * ogni 500ms: se smette di batterlo per piu' di 3 secondi significa che e'
 * bloccato (sta per comparire "L'app non risponde"): il watchdog scrive nel
 * log lo STACK TRACE del thread principale, cioe' la riga esatta del codice
 * colpevole. Dopo la segnalazione aspetta che il thread si sblocchi prima di
 * ricontrollare, cosi' il log non si riempie di righe doppie.
 *
 * FIX v1.2.6 (i falsi "ANR da 37592ms" nel log del 31/12, col telefono che
 * tornava dal background): la guardia dei 60 secondi non bastava, un
 * congelamento di 37s scivolava dentro. Ora il watchdog misura quanto ha
 * dormito DAVVERO il suo Thread.sleep: se ha dormito molto piu' di 500ms
 * il processo era nel freezer di Android (o il telefono dormiva), quindi
 * il battito "fermo" non e' un blocco dell'interfaccia e non va loggato.
 */
object AnrWatchdog {

    private const val HEARTBEAT_MS = 500L
    private const val SOGLIA_MS = 3000L

    @Volatile
    private var ultimoBattito = 0L

    fun install(context: Context) {
        ultimoBattito = SystemClock.uptimeMillis()
        val mainHandler = Handler(Looper.getMainLooper())
        val mainThread = Looper.getMainLooper().thread
        val battito = object : Runnable {
            override fun run() {
                ultimoBattito = SystemClock.uptimeMillis()
                mainHandler.postDelayed(this, HEARTBEAT_MS)
            }
        }
        mainHandler.post(battito)
        Thread {
            var segnalato = false
            var vivo = true
            while (vivo) {
                val inizioSleep = SystemClock.uptimeMillis()
                try { Thread.sleep(HEARTBEAT_MS) } catch (e: InterruptedException) { vivo = false }
                if (!vivo) break
                // FIX v1.2.6: se il MIO sleep ha dormito molto piu' del
                // previsto, il processo era congelato (freezer) o il
                // telefono era in pausa: il battito vecchio non e' un ANR.
                val dormito = SystemClock.uptimeMillis() - inizioSleep
                if (dormito > SOGLIA_MS) {
                    segnalato = false
                    continue
                }
                val bloccatoDa = SystemClock.uptimeMillis() - ultimoBattito
                if (bloccatoDa > SOGLIA_MS) {
                    if (!segnalato) {
                        segnalato = true
                        val stack = runCatching {
                            mainThread.stackTrace.joinToString("\n") { "      at $it" }
                        }.getOrElse { "??" }
                        AppLogger.log(
                            "ANR",
                            "Thread dell'interfaccia BLOCCATO da ${bloccatoDa}ms! Stack del thread principale (il colpevole sta in cima):\n$stack"
                        )
                    }
                } else {
                    segnalato = false
                }
            }
        }.apply {
            name = "sg-anr-watchdog"
            isDaemon = true
        }.start()
    }
}
