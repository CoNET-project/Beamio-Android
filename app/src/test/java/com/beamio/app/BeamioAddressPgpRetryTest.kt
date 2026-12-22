package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Retry and fallback of one AddressPGP eth_call, on a fake clock: no real waiting, no network. */
class BeamioAddressPgpRetryTest {
    private val primary = "https://rpc1.conet.network"
    private val secondary = "https://publicrpc.conet.network"
    private val hex = "0x" + "ab".repeat(64)

    /** [script] gives each RPC's answers in call order; a call past the end of its list is a failure. */
    private class Rig(script: Map<String, List<RpcReply>>, rpcs: List<String> = listOf(
        "https://rpc1.conet.network",
        "https://publicrpc.conet.network",
    )) {
        var t = 0L
        val calls = mutableListOf<Pair<String, Long>>()
        val pauses = mutableListOf<Long>()
        var interruptPause = false
        private val queues = script.mapValues { ArrayDeque<RpcReply>(it.value) }
        val policy = AddressPgpRpcPolicy(
            rpcs = rpcs,
            post = { rpc, _, _, _ ->
                calls += rpc to t
                queues[rpc]?.removeFirstOrNull() ?: RpcReply.Failed(null)
            },
            now = { t },
            pause = { ms ->
                pauses += ms
                if (interruptPause) false else {
                    t += ms
                    true
                }
            },
            jitterMs = { 100L },
        )
    }

    private fun ok(value: String): RpcReply = RpcReply.Result(value)
    private fun fail(retryAfterMs: Long? = null): RpcReply = RpcReply.Failed(retryAfterMs)

    /** 1. The primary's first try fails (DNS), its retry at +1.2 s answers: no pause beyond that, no fallback. */
    @Test fun primaryRecoversAtFirstRetry() {
        val rig = Rig(mapOf(primary to listOf(fail(), ok("0xaa")), secondary to emptyList()))
        assertEquals("0xaa", rig.policy.call("{}"))
        assertEquals(listOf(1_200L), rig.pauses)
        assertEquals(listOf(primary to 0L, primary to 1_200L), rig.calls)
    }

    /** 2. The primary stays down past the ~2 s DNS negative cache: retries at +1.2 s and +2.3 s, then the secondary. */
    @Test fun primaryRetriesAreAtOneTwoAndTwoThreeSecondsThenFallback() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(ok(hex))))
        assertEquals(hex, rig.policy.call("{}"))
        assertEquals(listOf(primary to 0L, primary to 1_200L, primary to 2_300L, secondary to 2_300L), rig.calls)
    }

    /** 3. The secondary is never tried before all primary tries are used up. */
    @Test fun secondaryWaitsForPrimaryRetries() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(ok(hex))))
        assertEquals(hex, rig.policy.call("{}"))
        val firstSecondary = rig.calls.indexOfFirst { it.first == secondary }
        assertEquals(3, firstSecondary)
        assertEquals(3, rig.calls.count { it.first == primary })
    }

    /** 4. Secondary 429 with Retry-After 2 s: waits 2 s, then succeeds. */
    @Test fun retryAfterIsHonoured() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(fail(2_000L), ok(hex))))
        assertEquals(hex, rig.policy.call("{}"))
        assertEquals(2_000L, rig.pauses.last())
    }

    /** 5. A Retry-After above the cap is cut to 3 s. */
    @Test fun retryAfterIsCapped() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(fail(60_000L), ok(hex))))
        assertEquals(hex, rig.policy.call("{}"))
        assertEquals(3_000L, rig.pauses.last())
    }

    /** 6. Without a valid Retry-After the secondary backs off 1 s then 2 s, each with jitter (fixed at 100 ms here). */
    @Test fun backoffWithoutRetryAfterIsOneThenTwoSeconds() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(fail(), fail(), ok(hex))))
        assertEquals(hex, rig.policy.call("{}"))
        assertEquals(listOf(1_200L, 1_100L, 1_100L, 2_100L), rig.pauses)
    }

    /** 7. Nothing answers: null, and the whole lookup stays inside the 12 s budget. */
    @Test fun allFailureReturnsNullWithinBudget() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail()), secondary to listOf(fail(), fail(), fail())))
        assertNull(rig.policy.call("{}"))
        assertTrue(rig.t <= AddressPgpRpcPolicy.BUDGET_MS)
    }

    /** 8. A healthy primary answers at once: no pause and no secondary. */
    @Test fun healthyPrimaryNeverPausesOrFallsBack() {
        val rig = Rig(mapOf(primary to listOf(ok(hex)), secondary to emptyList()))
        assertEquals(hex, rig.policy.call("{}"))
        assertEquals(emptyList<Long>(), rig.pauses)
        assertEquals(1, rig.calls.size)
    }

    /** 9. An interrupted wait ends the lookup with null: no further request. */
    @Test fun interruptedWaitEndsWithNull() {
        val rig = Rig(mapOf(primary to listOf(fail(), ok(hex)), secondary to emptyList()))
        rig.interruptPause = true
        assertNull(rig.policy.call("{}"))
        assertEquals(1, rig.calls.size)
    }

    /** 10. Negative control: a single-RPC config never reaches for a secondary, and a run of failures stays null. */
    @Test fun singleRpcNeverFallsBack() {
        val rig = Rig(mapOf(primary to listOf(fail(), fail(), fail())), rpcs = listOf(primary))
        assertNull(rig.policy.call("{}"))
        assertEquals(3, rig.calls.size)
        assertTrue(rig.calls.all { it.first == primary })
    }
}
