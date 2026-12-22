package com.beamio.app

/** One RPC attempt's outcome: a JSON-RPC hex result, or anything else (HTTP error, 429, JSON-RPC error, bad body, timeout). */
internal sealed class RpcReply {
    class Result(val hex: String) : RpcReply()
    class Failed(val retryAfterMs: Long?) : RpcReply()
}

/**
 * Retry and fallback for one read-only eth_call under one wall-clock budget. The primary RPC gets its first try and then
 * retries at +1.2 s and +2.3 s from its first failure (covers a ~2 s DNS negative cache). The secondary RPC then gets
 * tries, with a valid Retry-After (capped at [RETRY_AFTER_CAP_MS]) or 1 s and 2 s backoff plus jitter.
 *
 * Every attempt is capped on the wall clock at min([singleCapMs], time left). While a primary attempt runs, [reserveMs]
 * is kept free for the secondary. [post] must enforce the cap itself and return [RpcReply.Failed] when it passes; this
 * class never relies on socket timeouts alone. Returns null when no RPC gave a hex result in time, which is never a
 * "no record" answer.
 *
 * Three call kinds, selected by [Kind] in [call]:
 * - wait ([WAIT_BUDGET_MS], [WAIT_CAP_MS]): inbound offers and the callee's own route, full retries.
 * - dial ([DIAL_BUDGET_MS], [DIAL_CAP_MS]): outgoing offer, two primary tries and one secondary try.
 * - once ([ONCE_BUDGET_MS], [ONCE_CAP_MS]): one attempt per endpoint, for hangup and mailbox fallback.
 */
internal class AddressPgpRpcPolicy(
    private val rpcs: List<String>,
    private val post: (rpc: String, body: String, timeoutMs: Long) -> RpcReply,
    private val now: () -> Long,
    /** False when the wait was interrupted. */
    private val pause: (Long) -> Boolean,
    private val jitterMs: () -> Long,
    private val reserveMs: Long = RESERVE_MS,
) {
    companion object {
        const val WAIT_BUDGET_MS = 11_000L
        const val WAIT_CAP_MS = 4_000L
        const val DIAL_BUDGET_MS = 8_000L
        const val DIAL_CAP_MS = 3_000L
        const val ONCE_BUDGET_MS = 4_000L
        const val ONCE_CAP_MS = 2_000L
        /** Kept free for one secondary attempt while a primary attempt runs. */
        const val RESERVE_MS = 1_500L
        /** A shorter slot is not worth a request (the DNS and socket cost alone exceeds it). */
        const val MIN_ATTEMPT_MS = 300L
        val PRIMARY_RETRY_AT_MS = longArrayOf(1_200L, 2_300L)
        const val SECONDARY_TRIES = 3
        const val RETRY_AFTER_CAP_MS = 3_000L
    }

    enum class Kind { WAIT, DIAL, ONCE }

    fun call(body: String, kind: Kind): String? = when (kind) {
        Kind.WAIT -> run(body, WAIT_BUDGET_MS, WAIT_CAP_MS, primaryTries = PRIMARY_RETRY_AT_MS.size + 1, secondaryTries = SECONDARY_TRIES)
        Kind.DIAL -> run(body, DIAL_BUDGET_MS, DIAL_CAP_MS, primaryTries = 2, secondaryTries = 1)
        Kind.ONCE -> run(body, ONCE_BUDGET_MS, ONCE_CAP_MS, primaryTries = 1, secondaryTries = 1)
    }

    private fun run(body: String, budgetMs: Long, singleCapMs: Long, primaryTries: Int, secondaryTries: Int): String? {
        val deadline = now() + budgetMs
        val primary = rpcs.firstOrNull() ?: return null
        val reserve = if (rpcs.size > 1) reserveMs else 0L
        var firstFailureAt = -1L
        val primaryAttempts = primaryTries
        for (attempt in 0 until primaryAttempts) {
            if (attempt > 0) {
                val wait = firstFailureAt + PRIMARY_RETRY_AT_MS[attempt - 1] - now()
                if (wait > 0L && !pause(wait)) return null
            }
            val room = deadline - now() - reserve
            if (room < MIN_ATTEMPT_MS) break
            when (val reply = post(primary, body, minOf(singleCapMs, room))) {
                is RpcReply.Result -> return reply.hex
                is RpcReply.Failed -> if (firstFailureAt < 0L) firstFailureAt = now()
            }
        }
        val secondary = rpcs.getOrNull(1) ?: return null
        var retryAfter: Long? = null
        for (attempt in 0 until secondaryTries) {
            if (attempt > 0) {
                val wait = retryAfter?.coerceIn(0L, RETRY_AFTER_CAP_MS)
                    ?: ((if (attempt == 1) 1_000L else 2_000L) + jitterMs())
                if (now() + wait >= deadline - MIN_ATTEMPT_MS) break
                if (wait > 0L && !pause(wait)) return null
            }
            val left = deadline - now()
            if (left < MIN_ATTEMPT_MS) break
            when (val reply = post(secondary, body, minOf(singleCapMs, left))) {
                is RpcReply.Result -> return reply.hex
                is RpcReply.Failed -> retryAfter = reply.retryAfterMs
            }
        }
        return null
    }
}
