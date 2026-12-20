package com.beamio.app

/**
 * The page-facing ring state (C3 and C4). The page learns that a call rings from here, not from the shared busy function,
 * which stays false for a notification-only ring.
 *
 * A ring counts from its start until it is answered, declined, cancelled or [windowMs] has passed. Answering keeps the
 * page value true until the call is busy or ends, so the value does not drop while the answer is submitted. Times are
 * passed in (elapsed milliseconds), so the rule is testable without a clock.
 */
internal class BeamioPageRingState(private val windowMs: Long) {
    private val ringUntil = HashMap<String, Long>()
    private val answering = HashMap<String, Long>()

    @Synchronized
    fun ringStarted(keys: Collection<String>, now: Long) {
        expire(now)
        keys.forEach { ringUntil[it] = now + windowMs }
    }

    /** The answer is admitted: the ring stops counting, the answer keeps the page value true. */
    @Synchronized
    fun answerTapped(keys: Collection<String>, now: Long) {
        expire(now)
        keys.forEach {
            ringUntil.remove(it)
            answering[it] = now + windowMs
        }
    }

    /** Declined, cancelled, timed out, or an answer that failed or ended. */
    @Synchronized
    fun ringEnded(keys: Collection<String>) {
        keys.forEach {
            ringUntil.remove(it)
            answering.remove(it)
        }
    }

    /** The shared busy function is true: the call now holds the page value by itself. */
    @Synchronized
    fun busyObserved() {
        answering.clear()
    }

    @Synchronized
    fun ringing(now: Long): Boolean {
        expire(now)
        return ringUntil.isNotEmpty() || answering.isNotEmpty()
    }

    @Synchronized
    fun pageLive(busy: Boolean, now: Long): Boolean = busy || ringing(now)

    /** Every entry is bounded by the ring window, so a failed or never-busy answer cannot hold the page value. */
    private fun expire(now: Long) {
        ringUntil.entries.removeIf { it.value <= now }
        answering.entries.removeIf { it.value <= now }
    }
}
