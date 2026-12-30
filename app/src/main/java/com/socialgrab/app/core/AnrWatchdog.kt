package com.socialgrab.app.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * v1.2.3: cane da guardia ANR. Il thread dell'interfaccia "batte il cuore"
 * ogni 500ms: se smette di batterlo per piu' di 3 secondi significa che e'
 * bloccato (sta per comparire "L'app non risponde"): il watchdog scrive nel
 * log lo STACK TRACE del thread principale, cioe' la riga esatta del codice
 * colpevole. Dopo la segnalazione aspetta che il thread si sblocchi prima di
 * ricontrollare, cosi' il log non si riempie di righe doppie.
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
                try { Thread.sleep(HEARTBEAT_MS) } catch (e: InterruptedException) { vivo = false }
                if (!vivo) break
                val bloccatoDa = SystemClock.uptimeMillis() - ultimoBattito
                if (bloccatoDa > 60000L) {
                    // FIX v1.2.5, falso positivo delle 00:19: "bloccato" 18
                    // MINUTI col thread in pausa. Un delta enorme non e' un
                    // ANR: e' Android che ha CONGELATO il processo in
                    // background (freezer). Al ritorno in primo piano il
                    // battito riparte da solo: non scrivo nulla.
                } else if (bloccatoDa > SOGLIA_MS) {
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
