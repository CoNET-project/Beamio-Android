package com.beamio.app

/**
 * Pure decision logic for the H46 wait and late-send paths. No Android types here, so the unit tests in
 * test/ can run on a plain JVM. The Android classes call these and keep only the I/O.
 */
internal object PeerMailboxWait {
    /**
     * Waits for a value on a background thread: [peek] first, then one [prefetch], then polls [peek] every
     * [pollMs] until [budgetMs] has passed in total. Returns the first value, or null. Never calls [sleep] after
     * the budget. An interrupted sleep returns null at once.
     */
    fun <T : Any> await(budgetMs: Long, pollMs: Long, now: () -> Long, sleep: (Long) -> Unit,
                        peek: () -> T?, prefetch: () -> Unit): T? {
        peek()?.let { return it }
        prefetch()
        val until = now() + budgetMs
        while (true) {
            peek()?.let { return it }
            val left = until - now()
            if (left <= 0L) return null
            try {
                sleep(minOf(pollMs, left))
            } catch (_: InterruptedException) {
                return null
            }
        }
    }
}

/**
 * At most one late send per call key. [offer] returns at once and never runs [job] on the calling thread: [job] runs
 * only on the task that [submit] receives, and only if [clock] is still within [maxAgeMs] of [issuedAtMs] at that time.
 */
internal class MailboxLaterGate(
    private val maxAgeMs: Long = 30_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val keys = HashSet<String>()

    /** True when a task was submitted. False when [callKey] was already offered. */
    fun offer(callKey: String, issuedAtMs: Long, submit: (Runnable) -> Unit, job: () -> Unit): Boolean {
        synchronized(keys) {
            if (!keys.add(callKey)) return false
        }
        submit(Runnable {
            if (clock() - issuedAtMs > maxAgeMs) return@Runnable
            job()
        })
        return true
    }
}
