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
internal class VoiceV4DialDeadlineRegistry<M : Any>(private val now: () -> Long) {
    private val byPeer = ConcurrentHashMap<String, AddressPgpDeadline>()
    private val mailboxByPeer = ConcurrentHashMap<String, M>()

    /**
     * A fresh deadline for [peer], replacing any earlier one. A mailbox left by an earlier dial to [peer] is dropped,
     * so this dial's lookup is the only one it can use.
     */
    fun start(peer: String, budgetMs: Long = DIAL_BUDGET_MS): AddressPgpDeadline {
        mailboxByPeer.remove(key(peer))
        return AddressPgpDeadline(now, budgetMs).also { byPeer[key(peer)] = it }
    }

    /**
     * The mailbox the dial looked up for [peer] (PLAN-H46 M4). It is kept with the call, not with the cache, so a cache
     * entry that expires while the call rings does not lose it. Released with the deadline.
     */
    fun rememberMailbox(peer: String, mailbox: M) {
        mailboxByPeer[key(peer)] = mailbox
    }

    /** The mailbox remembered for [peer] by this dial, or null. */
    fun mailboxOf(peer: String): M? = mailboxByPeer[key(peer)]

    /** The deadline the dial started for [peer], or a new one from now when none was started. */
    fun getOrStart(peer: String, budgetMs: Long = DIAL_BUDGET_MS): AddressPgpDeadline =
        byPeer[key(peer)] ?: start(peer, budgetMs)

    fun release(peer: String) {
        byPeer.remove(key(peer))
        mailboxByPeer.remove(key(peer))
    }

    private fun key(peer: String) = peer.trim().lowercase()

    companion object {
        const val DIAL_BUDGET_MS = 8_000L
        /** The process-wide registry used by the Android classes. */
        val shared = VoiceV4DialDeadlineRegistry<BeamioAddressPgp.Keys>(System::currentTimeMillis)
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
            // The lookup can take up to 12 s: the 30 s age is checked again before anything is sent.
            if (!gate.isFresh(issuedAtMs)) return@offer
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

    /** True while [issuedAtMs] is within [maxAgeMs] by the clock now. */
    fun isFresh(issuedAtMs: Long): Boolean = clock() - issuedAtMs <= maxAgeMs

    /** True when a task was submitted. False when [callKey] was already offered. */
    fun offer(callKey: String, issuedAtMs: Long, submit: (Runnable) -> Unit, job: () -> Unit): Boolean {
        synchronized(keys) {
            if (!keys.add(callKey)) return false
        }
        submit(Runnable {
            if (!isFresh(issuedAtMs)) return@Runnable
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

/**
 * The hang-up entry wait (PLAN-H46 M5). [attempt] is re-run on every poll, so a table that becomes known within the
 * budget is used. The first non-null value is returned; null after [budgetMs] of [now]. An interrupted sleep returns null.
 * Runs only on the terminal worker, never under a lock.
 */
internal object DeferredEntryWait {
    fun <T : Any> within(budgetMs: Long, pollMs: Long, now: () -> Long, sleep: (Long) -> Unit, attempt: () -> T?): T? {
        val until = now() + budgetMs
        attempt()?.let { return it }
        while (true) {
            val left = until - now()
            if (left <= 0L) return null
            try {
                sleep(minOf(pollMs, left))
            } catch (_: InterruptedException) {
                return null
            }
            attempt()?.let { return it }
        }
    }
}

/**
 * A non-pass verdict for an incoming call the host session holds, or that the cold slot handed over (RULING-H46 R1). The
 * same rule whichever way the call got there.
 * - [KEEP_CONNECTION]: the user tapped Answer. The system connection stays; the SDK re-check decides (not_approved ends it).
 * - [EXPLICIT_END]: the user tapped Answer and the verdict is a definite mismatch. One explicit end, no frame.
 * - [QUIET_END]: not tapped. The call is cleared quietly: ring, foreground service, host session, busy state (no frame).
 * Keyed by the call the caller passes in; another call's verdict never reaches this decision.
 */
internal object IncomingVerdictAction {
    enum class Action { KEEP_CONNECTION, EXPLICIT_END, QUIET_END }

    fun forHandedCall(verdict: String, tapped: Boolean): Action = when {
        !tapped -> Action.QUIET_END
        verdict == "deny_mismatch" -> Action.EXPLICIT_END
        else -> Action.KEEP_CONNECTION
    }
}

/** The calls whose cold slot was released to the host session, bounded. Keys are callId|sessionId, exact match only. */
internal class HandedCalls(private val maxEntries: Int = 64) {
    private val keys = LinkedHashSet<String>()

    @Synchronized fun add(callId: String, sessionId: String) {
        val k = key(callId, sessionId)
        keys.remove(k)
        keys.add(k)
        while (keys.size > maxEntries) keys.remove(keys.first())
    }

    @Synchronized fun contains(callId: String, sessionId: String): Boolean = keys.contains(key(callId, sessionId))

    private fun key(callId: String, sessionId: String) = "$callId|$sessionId"
}

/** The deadline of a held tap (RULING-H46-android-r3 §二): a kept tap with no pass in time ends explicitly, once. */
internal object HeldDeadlineAction {
    enum class Action { NONE, REFUSED_END }

    /**
     * [kept]: an unconfirmed verdict was kept for the tap. [passSeen]: a pass is the last verdict recorded for the call.
     * [hostHolds]: the host session holds this call. The SDK does not announce a re-check that passed at create, so the
     * recorded verdict stays unconfirmed; such a call is the host's to end, never this deadline's.
     */
    fun decide(kept: Boolean, passSeen: Boolean, hostHolds: Boolean = false): Action =
        if (kept && !passSeen && !hostHolds) Action.REFUSED_END else Action.NONE
}

/**
 * What a non-pass key verdict does to a held incoming offer (PLAN-H46 M1). Pass verdicts never touch it.
 * - [SILENT_END]: not tapped. Quiet local end, no frame to the caller.
 * - [REFUSED_END]: tapped, and the verdict is a definite mismatch. Local end now, no frame, the failure text once.
 * - [KEEP_INTENT]: tapped, and the verdict is unconfirmed. The tap is kept; the accept gate checks again, and the
 *   offer's own deadline ends it locally if the check still fails.
 */
internal object HeldVerdictAction {
    enum class Action { NONE, SILENT_END, REFUSED_END, KEEP_INTENT }

    /**
     * [kept]: an unconfirmed verdict was already kept for this tap. The SDK notifies the first unconfirmed verdict only; a
     * re-check that still fails ends the tap through create's not_approved (explicit end). A second non-pass verdict on a
     * kept tap is a supplementary entry and ends it explicitly too. The offer's deadline does the same when no pass
     * arrives in time (see MainActivity).
     */
    fun decide(verdict: String, answered: Boolean, kept: Boolean = false): Action = when {
        verdict.startsWith("pass_") -> Action.NONE
        !answered -> Action.SILENT_END
        verdict == "deny_mismatch" -> Action.REFUSED_END
        kept -> Action.REFUSED_END
        else -> Action.KEEP_INTENT
    }
}
