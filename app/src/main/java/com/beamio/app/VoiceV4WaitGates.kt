package com.beamio.app

import java.util.concurrent.ConcurrentHashMap

/**
 * Pure decision logic for the H46 wait, deadline and late-send paths. No Android types here, so the unit tests in
 * test/ run on a plain JVM. The Android classes call these and keep only the I/O.
 */
internal object PeerMailboxWait {
    /**
     * Waits on a background thread: [peek] first, then one [prefetch], then polls [peek] every [pollMs] until [budgetMs]
     * has passed in total. Returns the first value, or null. An interrupted sleep returns null at once.
     */
    fun <T : Any> await(budgetMs: Long, pollMs: Long, now: () -> Long, sleep: (Long) -> Unit,
                        peek: () -> T?, prefetch: () -> Unit): T? =
        awaitWithin(AddressPgpDeadline(now, budgetMs), pollMs, sleep, peek, prefetch)

    /**
     * The same wait, bounded by a shared [deadline] (a dial's deadline, PLAN-H46 CONFIRM-r3 item 1). It waits only the
     * time that is left, and not at all when none is left: a peek is still made, but no sleep and no further polling.
     */
    fun <T : Any> awaitWithin(deadline: AddressPgpDeadline, pollMs: Long, sleep: (Long) -> Unit,
                              peek: () -> T?, prefetch: () -> Unit): T? {
        peek()?.let { return it }
        prefetch()
        while (true) {
            peek()?.let { return it }
            val left = deadline.remaining()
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
 * One dial's shared deadline, per peer. It starts at dial establishment (forCaller) and is read by the dial's route
 * lookup and by the listen wait, so the two together stay within [DIAL_BUDGET_MS]. [release] runs when the call ends.
 */
internal class VoiceV4DialDeadlineRegistry(private val now: () -> Long) {
    private val byPeer = ConcurrentHashMap<String, AddressPgpDeadline>()

    /** A fresh deadline for [peer], replacing any earlier one. */
    fun start(peer: String, budgetMs: Long = DIAL_BUDGET_MS): AddressPgpDeadline =
        AddressPgpDeadline(now, budgetMs).also { byPeer[key(peer)] = it }

    /** The deadline the dial started for [peer], or a new one from now when none was started. */
    fun getOrStart(peer: String, budgetMs: Long = DIAL_BUDGET_MS): AddressPgpDeadline =
        byPeer[key(peer)] ?: start(peer, budgetMs)

    fun release(peer: String) {
        byPeer.remove(key(peer))
    }

    private fun key(peer: String) = peer.trim().lowercase()

    companion object {
        const val DIAL_BUDGET_MS = 8_000L
        /** The process-wide registry used by the Android classes. */
        val shared = VoiceV4DialDeadlineRegistry(System::currentTimeMillis)
    }
}

/**
 * Hang-up and F7 mailbox delivery as the call thread runs it. The call thread reads the cache only ([peek]) and sends
 * a hit once ([sendOnce]). Anything else is handed to [gate]'s task on the submitted thread: the full lookup
 * ([fullLookup]) and the retried send ([sendRetrying]) happen there, never on the calling thread. A cached key that
 * fail to send are retried there too, without a lookup. One task per [callKey]; a task older than 30 s is dropped.
 */
internal object CallThreadMailbox {
    enum class Outcome { SENT, LATER, DROPPED }

    fun <K : Any> deliver(
        callKey: String,
        issuedAtMs: Long,
        gate: MailboxLaterGate,
        submit: (Runnable) -> Unit,
        peek: () -> K?,
        sendOnce: (K) -> Boolean,
        fullLookup: () -> K?,
        sendRetrying: (K) -> Unit,
    ): Outcome {
        val cached = peek()
        if (cached != null && sendOnce(cached)) return Outcome.SENT
        val scheduled = gate.offer(callKey, issuedAtMs, submit) {
            val keys = cached ?: fullLookup() ?: return@offer
            sendRetrying(keys)
        }
        return if (scheduled) Outcome.LATER else Outcome.DROPPED
    }
}

/**
 * At most one late task per call key. [offer] returns at once and never runs [job] on the calling thread. [job] runs
 * only on the task that [submit] receives, and only while [clock] is within [maxAgeMs] of [issuedAtMs] at that time.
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

/** The uplink exclusion route on a control or audio thread: the cached value at once. A miss starts one prefetch and returns null. */
internal object NonBlockingRoute {
    fun <T : Any> peekOrPrefetch(peek: () -> T?, prefetch: () -> Unit): T? = peek() ?: run {
        prefetch()
        null
    }
}
