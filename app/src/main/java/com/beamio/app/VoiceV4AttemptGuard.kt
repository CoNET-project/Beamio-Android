package com.beamio.app

import java.net.HttpURLConnection
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * R9 (align-134): one media POST attempt has a single total limit, connect and read together (iOS
 * VoiceV4MediaEntrySender: one min(1.0, remaining - 0.5) s budget per attempt). The socket timeouts alone cannot give that
 * total, so a shared single-thread timer cuts the connection at [totalMs]. The timer is cancelled when the attempt finishes,
 * and after that it can no longer touch the connection, so a connection that was already returned or reused is never cut.
 */
internal class VoiceV4AttemptGuard(totalMs: Long) {
    private val lock = Any()
    private var connection: HttpURLConnection? = null
    private var expired = false
    private var finished = false
    private val timer: ScheduledFuture<*> = scheduler.schedule({
        synchronized(lock) {
            if (!finished) {
                expired = true
                connection?.disconnect()
            }
        }
    }, totalMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)

    /** Hands the attempt's connection to the guard. A timer that already fired disconnects it at once. */
    fun attach(next: HttpURLConnection) = synchronized(lock) {
        connection = next
        if (expired) next.disconnect()
    }

    fun expired(): Boolean = synchronized(lock) { expired }

    /** Ends the attempt: the timer is cancelled and the guard drops its reference to the connection. */
    fun finish() {
        synchronized(lock) {
            finished = true
            connection = null
        }
        timer.cancel(false)
    }

    companion object {
        private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "voice-v4-attempt-timer").apply { isDaemon = true }
        }
    }
}
