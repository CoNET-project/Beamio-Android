package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Retry, fallback and budgets of one AddressPGP eth_call on a fake clock: [Rig] advances time by each step's latency,
 * so nothing really waits and nothing touches the network. Judged by the returned hex and the elapsed fake time.
 * Written 2026-12-22 for commit two; NOT RUN (no Android SDK here). Standalone pure-logic run is labelled separately.
 */
private const val PRIMARY = "https://rpc1.conet.network"
private const val SECONDARY = "https://publicrpc.conet.network"

class BeamioAddressPgpRetryTest {
    private val primary = PRIMARY
    private val secondary = SECONDARY
    private val hex = "0x" + "ab".repeat(64)
    private val hang = Long.MAX_VALUE

    private class Step(val latency: Long, val reply: RpcReply)

    /** Each RPC answers its steps in call order; past the end of its list a call fails at once (fast DNS style). */
    private class Rig(script: Map<String, List<Step>>) {
        var t = 0L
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
                    RpcReply.Failed(null)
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
    }

    private fun ok(latency: Long = 0L) = Step(latency, RpcReply.Result(hex))
    private fun fail(latency: Long = 0L, retryAfterMs: Long? = null) = Step(latency, RpcReply.Failed(retryAfterMs))
    private fun hung() = Step(hang, RpcReply.Failed(null))

    /** 1. Primary's first try fails fast (DNS); its retry at +1.2 s answers. No fallback, no pause beyond that. */
    @Test fun primaryRecoversAtFirstRetry() {
        val rig = Rig(mapOf(primary to listOf(fail(), ok())))
        assertEquals(hex, rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT))
        assertEquals(listOf(1_200L), rig.pauses)
        assertEquals(listOf(primary to 0L, primary to 1_200L), rig.calls)
    }

    /** 2. Primary down past the ~2 s DNS negative cache: retries at +1.2 s and +2.3 s, then the secondary. */
    @Test fun primaryRetriesAtOneTwoAndTwoThreeSecondsThenFallback() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(ok())))
        assertEquals(hex, rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT))
        assertEquals(listOf(primary to 0L, primary to 1_200L, primary to 2_300L, secondary to 2_300L), rig.calls)
    }

    /** 3. A slow but good primary (3 s, under the 4 s single cap) is used; no fallback. */
    @Test fun slowThreeSecondSuccessUnderCapIsKept() {
        val rig = Rig(mapOf(primary to listOf(ok(latency = 3_000L))))
        assertEquals(hex, rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT))
        assertEquals(3_000L, rig.t)
        assertEquals(listOf(primary to 0L), rig.calls)
    }

    /** 4. Both endpoints hang: null, within the 11 s wait budget, and the secondary gets at least one try. */
    @Test fun hangingEndpointsReturnNullWithinWaitBudgetWithOneSecondaryTry() {
        val rig = Rig(mapOf(primary to listOf(hung(), hung(), hung()), secondary to listOf(hung(), hung(), hung())))
        assertNull(rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT))
        assertTrue("elapsed ${rig.t}", rig.t <= AddressPgpRpcPolicy.WAIT_BUDGET_MS)
        assertTrue(rig.calls.any { it.first == secondary })
    }

    /** 5. Dial kind: both endpoints hang: null within 8 s; primary two tries, secondary one. */
    @Test fun dialBudgetIsEightSecondsWithTwoPrimaryAndOneSecondaryTry() {
        val rig = Rig(mapOf(primary to listOf(hung(), hung()), secondary to listOf(hung())))
        assertNull(rig.policy.call("{}", AddressPgpRpcPolicy.Kind.DIAL))
        assertTrue("elapsed ${rig.t}", rig.t <= AddressPgpRpcPolicy.DIAL_BUDGET_MS)
        assertEquals(2, rig.calls.count { it.first == primary })
        assertEquals(1, rig.calls.count { it.first == secondary })
    }

    /** 6. Once kind: both endpoints hang: null within 4 s; one attempt per endpoint. */
    @Test fun onceIsOneAttemptPerEndpointWithinFourSeconds() {
        val rig = Rig(mapOf(primary to listOf(hung()), secondary to listOf(hung())))
        assertNull(rig.policy.call("{}", AddressPgpRpcPolicy.Kind.ONCE))
        assertTrue("elapsed ${rig.t}", rig.t <= AddressPgpRpcPolicy.ONCE_BUDGET_MS)
        assertEquals(listOf(primary to 0L, secondary to 2_000L), rig.calls)
    }

    /** 7. Secondary answers 429 with Retry-After 2 s: waits 2 s, then succeeds. */
    @Test fun retryAfterOnSecondaryIsHonouredWhenUnderCap() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(fail(retryAfterMs = 2_000L), ok())))
        assertEquals(hex, rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT))
        assertEquals(2_000L, rig.pauses.last())
    }

    /** 8. Retry-After of 10 s is capped at 3 s. */
    @Test fun retryAfterIsCappedAtThreeSeconds() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(fail(retryAfterMs = 10_000L), ok())))
        assertEquals(hex, rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT))
        assertEquals(AddressPgpRpcPolicy.RETRY_AFTER_CAP_MS, rig.pauses.last())
    }

    /** 9. Every endpoint refuses fast with no Retry-After: null, never a fabricated hex. */
    @Test fun allFastFailuresReturnNull() {
        val rig = Rig(emptyMap())
        assertNull(rig.policy.call("{}", AddressPgpRpcPolicy.Kind.WAIT))
        assertTrue(rig.t <= AddressPgpRpcPolicy.WAIT_BUDGET_MS)
    }
}
