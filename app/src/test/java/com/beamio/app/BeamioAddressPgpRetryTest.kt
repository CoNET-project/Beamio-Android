package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PRIMARY = "https://rpc1.conet.network"
private const val SECONDARY = "https://publicrpc.conet.network"

/**
 * Retry, fallback and the shared deadline of one AddressPGP eth_call (PLAN-H46-r2 §2.1/§2.3, CONFIRM-H46-r3).
 * A fake clock: each step advances time by its latency, so nothing waits and nothing touches the network.
 * Written 2026-12-22 for commit four; NOT RUN under Gradle (no Android SDK here). Standalone pure-logic run is labelled separately.
 */
class BeamioAddressPgpRetryTest {
    private val hex = "0x" + "ab".repeat(64)
    private val hang = Long.MAX_VALUE

    private class Step(val latency: Long, val reply: RpcReply)

    /** Each RPC answers its steps in call order; past its list a call fails at once (fast DNS style). */
    private class Rig(script: Map<String, List<Step>>, startAt: Long = 0L) {
        var t = startAt
        val calls = mutableListOf<Pair<String, Long>>()
        val pauses = mutableListOf<Long>()
        private val queues = script.mapValues { ArrayDeque(it.value) }
        val policy = AddressPgpRpcPolicy(
            rpcs = listOf(PRIMARY, SECONDARY),
            post = { rpc, _, timeoutMs ->
                calls += rpc to t
                val step = queues[rpc]?.removeFirstOrNull() ?: Step(0L, RpcReply.Failed(null))
                if (step.latency > timeoutMs) {
                    t += timeoutMs
                    RpcReply.Failed(null, timedOut = true)
                } else {
                    t += step.latency
                    step.reply
                }
            },
            now = { t },
            pause = { ms ->
                pauses += ms
                t += ms
                true
            },
            jitterMs = { 100L },
        )

        fun waitCall(): String? = policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT, policy.deadline(AddressPgpRpcPolicy.Kind.WAIT))
    }

    private fun ok(latency: Long = 0L) = Step(latency, RpcReply.Result(hex))
    private fun fail(latency: Long = 0L, retryAfterMs: Long? = null) = Step(latency, RpcReply.Failed(retryAfterMs))
    private fun hung() = Step(hang, RpcReply.Failed(null))

    /** 1. Primary's first try fails fast (DNS); its retry at +1.2 s answers. No fallback, one pause of 1.2 s. */
    @Test fun primaryRecoversAtFirstRetry() {
        val rig = Rig(mapOf(PRIMARY to listOf(fail(), ok())))
        assertEquals(hex, rig.waitCall())
        assertEquals(listOf(1_200L), rig.pauses)
        assertEquals(listOf(PRIMARY to 0L, PRIMARY to 1_200L), rig.calls)
    }

    /** 2. Fast failures on the primary: retries at +1.2 s and +2.3 s from the first failure, then the secondary. */
    @Test fun fastFailuresRetryAtOneTwoAndTwoThreeThenFallback() {
        val rig = Rig(mapOf(PRIMARY to listOf(fail(), fail(), fail()), SECONDARY to listOf(ok())))
        assertEquals(hex, rig.waitCall())
        assertEquals(listOf(PRIMARY to 0L, PRIMARY to 1_200L, PRIMARY to 2_300L, SECONDARY to 2_300L), rig.calls)
    }

    /** 3. A slow but good primary (3 s, under its 4.5 s first cap) is used; no fallback. */
    @Test fun slowThreeSecondSuccessUnderFirstCapIsKept() {
        val rig = Rig(mapOf(PRIMARY to listOf(ok(latency = 3_000L))))
        assertEquals(hex, rig.waitCall())
        assertEquals(3_000L, rig.t)
        assertEquals(listOf(PRIMARY to 0L), rig.calls)
    }

    /** 4. Both endpoints hang (wait kind): null at the 12 s deadline; primary 4.5 s then 3.5 s, then the secondary's 4 s. */
    @Test fun hangingEndpointsReturnNullAtTwelveSecondsWithCapsPerSegment() {
        val rig = Rig(mapOf(PRIMARY to listOf(hung(), hung()), SECONDARY to listOf(hung())))
        assertNull(rig.waitCall())
        assertEquals(12_000L, rig.t)
        assertEquals(listOf(PRIMARY to 0L, PRIMARY to 4_500L, SECONDARY to 8_000L), rig.calls)
    }

    /** 5. Dial kind: both endpoints hang: null at 8 s; primary 3.5 s then 1.5 s, then the secondary's 3 s. */
    @Test fun dialBudgetIsEightSecondsWithItsOwnSegments() {
        val rig = Rig(mapOf(PRIMARY to listOf(hung(), hung()), SECONDARY to listOf(hung())))
        assertNull(rig.policy.call("{}", AddressPgpRpcPolicy.Kind.DIAL, rig.policy.deadline(AddressPgpRpcPolicy.Kind.DIAL)))
        assertEquals(8_000L, rig.t)
        assertEquals(listOf(PRIMARY to 0L, PRIMARY to 3_500L, SECONDARY to 5_000L), rig.calls)
    }

    /** 6. The deadline is shared: an operation that already used 9 s has 3 s left and goes straight to the secondary. */
    @Test fun sharedDeadlineLeavesOnlyTheRemainingTime() {
        val rig = Rig(mapOf(SECONDARY to listOf(ok())))
        val deadline = rig.policy.deadline(AddressPgpRpcPolicy.Kind.WAIT)
        rig.t = 9_000L
        assertEquals(hex, rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT, deadline))
        assertEquals(listOf(SECONDARY to 9_000L), rig.calls)
    }

    /** 7. Less than one second left: no request is started at all, and the answer is unconfirmed (null). */
    @Test fun lessThanOneSecondLeftStartsNothing() {
        val rig = Rig(mapOf(PRIMARY to listOf(ok())))
        val deadline = rig.policy.deadline(AddressPgpRpcPolicy.Kind.WAIT)
        rig.t = 11_200L
        assertNull(rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT, deadline))
        assertTrue(rig.calls.isEmpty())
    }

    /** 8. A non-timeout failure at 1.5 s is still fast-fail: the next primary waits until +1.2 s from it. */
    @Test fun nonTimeoutFailureIsClassedFastWhateverItsDuration() {
        val rig = Rig(mapOf(PRIMARY to listOf(fail(latency = 1_500L), ok())))
        assertEquals(hex, rig.waitCall())
        assertEquals(listOf(1_200L), rig.pauses)
    }

    /** 9. A timed-out primary is followed at once by the next primary try, with no pause. */
    @Test fun timedOutPrimaryRetriesAtOnceWithoutWaiting() {
        val rig = Rig(mapOf(PRIMARY to listOf(hung(), ok())))
        assertEquals(hex, rig.waitCall())
        assertTrue(rig.pauses.isEmpty())
        assertEquals(listOf(PRIMARY to 0L, PRIMARY to 4_500L), rig.calls)
    }

    /** 10. Secondary 429 with Retry-After 2 s is honoured; 10 s is capped at 3 s. */
    @Test fun retryAfterIsHonouredAndCapped() {
        val honoured = Rig(mapOf(PRIMARY to listOf(fail(), fail(), fail()), SECONDARY to listOf(fail(retryAfterMs = 2_000L), ok())))
        assertEquals(hex, honoured.waitCall())
        assertEquals(2_000L, honoured.pauses.last())
        val capped = Rig(mapOf(PRIMARY to listOf(fail(), fail(), fail()), SECONDARY to listOf(fail(retryAfterMs = 10_000L), ok())))
        assertEquals(hex, capped.waitCall())
        assertEquals(AddressPgpRpcPolicy.RETRY_AFTER_CAP_MS, capped.pauses.last())
    }

    /** 11. Every endpoint refuses fast: null, never a fabricated hex, within the deadline. */
    @Test fun allFastFailuresReturnNull() {
        val rig = Rig(emptyMap())
        assertNull(rig.waitCall())
        assertTrue(rig.t <= 12_000L)
    }
}
