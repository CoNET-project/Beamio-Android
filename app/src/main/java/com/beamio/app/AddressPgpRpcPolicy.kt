package com.beamio.app

/** One RPC attempt's outcome: a JSON-RPC hex result, or a failure. [timedOut] means the attempt reached its cap. */
internal sealed class RpcReply {
    class Result(val hex: String) : RpcReply()
    class Failed(val retryAfterMs: Long?, val timedOut: Boolean = false) : RpcReply()
}

/**
 * One wall-clock budget shared by every lookup of one operation (accept ≤ 12 s, dial ≤ 8 s). Created at the start of the
 * operation and passed down, so the lookups inside it take the remaining time, not a fresh budget each.
 */
internal class AddressPgpDeadline(private val now: () -> Long, budgetMs: Long) {
    private val endAt = now() + budgetMs
    fun remaining(): Long = (endAt - now()).coerceAtLeast(0L)
}

/**
 * Retry and fallback for one read-only eth_call under a shared deadline (r2 §2.3 of PLAN-H46-r2, CONFIRM-H46-r3).
 *
 * Primary: attempt caps by segment (see [Kind]); two timed-out primary attempts hand over to the secondary. A
 * non-timeout failure follows the fast-fail schedule (retries at +1.2 s and +2.3 s from the first failure), whatever
 * time the failure took. Each primary attempt leaves the secondary's cap free. Secondary: up to three tries, with
 * Retry-After (capped at [RETRY_AFTER_CAP_MS]) or 1 s and 2 s backoff plus jitter after a failure. Nothing starts with
 * less than [MIN_START_MS] left. Returns null when no RPC gave a hex result in time, never a "no record" answer.
 */
internal class AddressPgpRpcPolicy(
    private val rpcs: List<String>,
    /** [post] must enforce [timeoutMs] on the wall clock itself and return a timed-out [RpcReply.Failed]. */
    private val post: (rpc: String, body: String, timeoutMs: Long) -> RpcReply,
    private val now: () -> Long,
    /** False when the wait was interrupted. */
    private val pause: (Long) -> Boolean,
    private val jitterMs: () -> Long,
) {
    /** Budget and per-segment caps, in ms. Primary caps are per attempt, from the first; the third primary try reuses the second cap. */
    enum class Kind(val budgetMs: Long, val primaryCapMs: LongArray, val secondaryCapMs: Long) {
        /** Inbound offers, the accept and the callee's own route: 12 s. */
        WAIT(12_000L, longArrayOf(4_500L, 3_500L), 4_000L),
        /** Outgoing dial lookups: 8 s. */
        DIAL(8_000L, longArrayOf(3_500L, 1_500L), 3_000L),
    }

    companion object {
        /** Nothing starts with less time than this left. */
        const val MIN_START_MS = 1_000L
        /** A segment shorter than this is not worth a request. */
        const val MIN_ATTEMPT_MS = 300L
        /** Fast-fail schedule, from the first failure of the primary. */
        val PRIMARY_RETRY_AT_MS = longArrayOf(1_200L, 2_300L)
        const val PRIMARY_TIMEOUTS_TO_SWITCH = 2
        const val SECONDARY_TRIES = 3
        const val RETRY_AFTER_CAP_MS = 3_000L
    }

    /** A new deadline for [kind], on this policy's clock. */
    fun deadline(kind: Kind): AddressPgpDeadline = AddressPgpDeadline(now, kind.budgetMs)

    /** One eth_call under [deadline]. Null when nothing answered in time, or when too little time is left to start. */
    fun call(body: String, kind: Kind, deadline: AddressPgpDeadline): String? {
        if (deadline.remaining() < MIN_START_MS) return null
        val primary = rpcs.firstOrNull() ?: return null
        val secondary = rpcs.getOrNull(1)
        val reserve = if (secondary != null) kind.secondaryCapMs else 0L
        var firstFailureAt = -1L
        var timeouts = 0
        var lastTimedOut = false
        for (attempt in 0 until 3) {
            if (timeouts >= PRIMARY_TIMEOUTS_TO_SWITCH) break
            if (attempt > 0 && !lastTimedOut) {
                val wait = firstFailureAt + PRIMARY_RETRY_AT_MS[attempt - 1] - now()
                if (wait > 0L && !pause(wait)) return null
            }
            val cap = kind.primaryCapMs[minOf(attempt, 1)]
            val room = minOf(cap, deadline.remaining() - reserve)
            if (room < MIN_ATTEMPT_MS) break
            when (val reply = post(primary, body, room)) {
                is RpcReply.Result -> return reply.hex
                is RpcReply.Failed -> {
                    if (firstFailureAt < 0L) firstFailureAt = now()
                    lastTimedOut = reply.timedOut
                    if (reply.timedOut) timeouts++
                }
            }
        }
        if (secondary == null) return null
        var retryAfter: Long? = null
        for (attempt in 0 until SECONDARY_TRIES) {
            if (attempt > 0) {
                val wait = retryAfter?.coerceIn(0L, RETRY_AFTER_CAP_MS)
                    ?: ((if (attempt == 1) 1_000L else 2_000L) + jitterMs())
                if (deadline.remaining() - wait < MIN_ATTEMPT_MS) break
                if (wait > 0L && !pause(wait)) return null
            }
            val room = minOf(kind.secondaryCapMs, deadline.remaining())
            if (room < MIN_ATTEMPT_MS) break
            when (val reply = post(secondary, body, room)) {
                is RpcReply.Result -> return reply.hex
                is RpcReply.Failed -> retryAfter = reply.retryAfterMs
            }
        }
        return null
    }
}
