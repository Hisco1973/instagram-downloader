package com.socialgrab.app.net

import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.Collections

/**
 * Rate limiter per dominio: impone un intervallo minimo pseudo-casuale tra
 * richieste successive allo stesso dominio e un tetto massimo al minuto,
 * così il traffico non mostra pattern da script.
 */
class DomainRateLimiter(
    private val minDelayMs: Long = 1000,
    private val maxDelayMs: Long = 4000,
    private val maxPerMinute: Int = 12
) {
    private val random = SecureRandom()
    private val lastRequestAt = HashMap<String, Long>()
    private val timestamps = HashMap<String, ArrayDeque<Long>>()
    private val pausedUntil = HashMap<String, Long>()

    /** Mette in pausa un dominio: le richieste verso di lui falliscono subito. */
    @Synchronized
    fun pause(domain: String, durationMs: Long) {
        pausedUntil[domain] = System.currentTimeMillis() + durationMs
    }

    @Synchronized
    fun isPaused(domain: String): Boolean =
        (pausedUntil[domain] ?: 0L) > System.currentTimeMillis()

    @Synchronized
    fun remainingPauseMs(domain: String): Long =
        ((pausedUntil[domain] ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0)

    @Synchronized
    fun awaitTurn(domain: String) {
        val now = System.currentTimeMillis()
        val last = lastRequestAt[domain] ?: 0L
        val delay = minDelayMs + (random.nextDouble() * (maxDelayMs - minDelayMs)).toLong()
        val wait = (last + delay) - now
        if (wait > 0) {
            try {
                Thread.sleep(wait)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val deque = timestamps.getOrPut(domain) { ArrayDeque() }
        val cutoff = System.currentTimeMillis() - 60_000
        while (!deque.isEmpty() && deque.peekFirst() < cutoff) deque.removeFirst()
        if (deque.size >= maxPerMinute) {
            val sleepMs = (deque.peekFirst() + 60_000) - System.currentTimeMillis()
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        deque.addLast(System.currentTimeMillis())
        lastRequestAt[domain] = System.currentTimeMillis()
    }

    companion object {
        @Volatile
        private var instance: DomainRateLimiter? = null

        @Synchronized
        fun get(): DomainRateLimiter =
            instance ?: DomainRateLimiter().also { instance = it }
    }
}
