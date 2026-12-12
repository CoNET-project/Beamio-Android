package com.beamio.app

import network.conet.chat.ENTRY_BAND_MIN_SAMPLES
import network.conet.chat.ENTRY_BAND_PROBE_EVERY
import network.conet.chat.ENTRY_BAND_RATIO
import network.conet.chat.ENTRY_BAND_SLACK_MS
import network.conet.chat.ENTRY_POOL_MAX_TRIED
import network.conet.chat.ENTRY_POOL_TARGET
import network.conet.chat.VoiceEntryNode
import network.conet.chat.VoiceEntryPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-1 shell pin: media-frame entry selection uses SDK [VoiceEntryPool] and SDK constants only.
 */
class ShellVoiceEntryPoolTest {
    private data class Node(val d: String) : VoiceEntryNode {
        override fun domain(): String = d
    }

    private val entries = listOf("a", "b", "c", "d", "e", "f")

    @Test
    fun sdkConstantsAreTheOnlyBandNumbers() {
        assertEquals(6, ENTRY_POOL_TARGET)
        assertEquals(12, ENTRY_POOL_MAX_TRIED)
        assertEquals(3, ENTRY_BAND_MIN_SAMPLES)
        assertEquals(1.0, ENTRY_BAND_RATIO, 0.0)
        assertEquals(50, ENTRY_BAND_SLACK_MS)
        assertEquals(8, ENTRY_BAND_PROBE_EVERY)
        assertEquals(18, ENTRY_POOL_TARGET * ENTRY_BAND_MIN_SAMPLES)
    }

    private val means = HashMap<String, Double>()
    private val universe = ArrayList<Node>()
    private var seed = 11L

    private fun rand(): Double {
        seed = (seed * 1103515245L + 12345L) % 2147483648L
        return seed / 2147483648.0
    }

    private fun resetUniverse() {
        means.clear()
        universe.clear()
        for (i in 0 until 25) {
            val domain = "e$i"
            universe.add(Node(domain))
            means[domain] = 300.0 + ((i * 37) % 400)
        }
    }

    private fun picker(count: Int, exclude: Set<String>): List<Node> {
        val free = universe.filter { it.domain() !in exclude }.toMutableList()
        val out = ArrayList<Node>()
        while (out.size < count && free.isNotEmpty()) {
            val idx = (rand() * free.size).toInt().coerceIn(0, free.lastIndex)
            out.add(free.removeAt(idx))
        }
        return out
    }

    @Test
    fun poolExcludesMailboxesAndTargetRelay() {
        resetUniverse()
        seed = 11
        val pool = VoiceEntryPool(::picker, ::rand)
        val exclude = setOf("e0", "e1", "e2") // both mailboxes + target relay
        repeat(40) {
            val node = pool.next(exclude)
            assertNotNull(node)
            assertFalse(exclude.contains(node!!.domain()))
            pool.record(node.domain(), means[node.domain()]!!, true)
        }
    }

    @Test
    fun a1_poolExcludesBothMailboxesAndFourRelays() {
        resetUniverse()
        val pool = VoiceEntryPool(::picker, { 0.25 })
        val excluded = setOf("e0", "e1", "e2", "e3", "e4", "e5")
        repeat(40) { index ->
            val node = pool.next(excluded, 2_000_000L + index * 4_000L)
            assertNotNull(node)
            assertFalse("excluded domain ${node!!.domain()}", node.domain() in excluded)
            pool.record(node.domain(), 180.0, true, httpStatus = 200, gotResponse = true,
                nowMs = 2_000_000L + index * 4_000L)
        }
    }

    @Test
    fun a1_c1b_rateLimitExpandsBandAndNeverReturnsNullAtCap() {
        resetUniverse()
        val pool = VoiceEntryPool(::picker, { 0.3 })
        val used = mutableSetOf<String>()
        repeat(80) { index ->
            val now = 3_000_000L + index * 50L
            val node = pool.next(emptySet(), now)
            assertNotNull("rate-limited pick $index must remain available", node)
            used += node!!.domain()
            pool.record(node.domain(), 120.0 + index, true, 200, true, nowMs = now)
        }
        assertTrue("rate pressure should spread picks across candidates", used.size > 2)
    }

    @Test
    fun a1_c1_budgetExhaustedFallsBackToFullTable() {
        resetUniverse()
        val pool = VoiceEntryPool(::picker, { 0.0 })
        val excluded = linkedSetOf<String>()
        var now = 4_000_000L
        repeat(ENTRY_POOL_MAX_TRIED) {
            val node = pool.next(excluded, now++)
            assertNotNull("candidate within try budget", node)
            excluded += node!!.domain()
        }
        val fallback = pool.next(excluded, now)
        assertNotNull("full-table fallback must find an eligible candidate", fallback)
        assertFalse(fallback!!.domain() in excluded)
    }

    @Test
    fun poolTriedCountRespectsCallBudget() {
        resetUniverse()
        seed = 21
        val candidatesTried = linkedSetOf<String>()
        val pool = VoiceEntryPool(
            pickCandidates = { count, exclude ->
                picker(count, exclude).also { batch -> candidatesTried.addAll(batch.map(Node::domain)) }
            },
            random = ::rand,
        )
        var nowMs = 1_000_000L
        repeat(400) {
            nowMs += 1_000L
            val node = pool.next(emptySet(), nowMs = nowMs)!!
            pool.record(node.domain(), means[node.domain()]!! + (rand() * 40.0 - 20.0), true, nowMs = nowMs)
        }
        // B6 A-1 starts with six entries and tries at most twelve for one call; C1 uses the exhausted quota.
        // See "Beamio Chat Voice V4 B6 Relay Notice" lines 60 and 63, and chat/src/main/java/network/conet/chat/VoiceEntryPool.kt lines 37 and 39.
        assertTrue("expected at least the six initial candidates, got ${candidatesTried.size}", candidatesTried.size >= ENTRY_POOL_TARGET)
        assertTrue("call tried ${candidatesTried.size} distinct candidates", candidatesTried.size <= ENTRY_POOL_MAX_TRIED)
    }

    @Test
    fun mutation_warmUpMustNotBandEarly() {
        val nodes = listOf("a", "b", "c", "d", "e", "f").map(::Node)
        val latency = mapOf(
            "a" to 100.0, "b" to 110.0, "c" to 120.0,
            "d" to 500.0, "e" to 600.0, "f" to 700.0,
        )
        var nowMs = 2_000_000L
        val pool = VoiceEntryPool(
            pickCandidates = { count, exclude -> nodes.filterNot { it.domain() in exclude }.take(count) },
            random = { 0.99 },
        )
        val initialPick = pool.next(emptySet(), nowMs = nowMs)!!
        for (node in nodes) {
            repeat(ENTRY_BAND_MIN_SAMPLES) {
                pool.record(node.domain(), latency.getValue(node.domain()), true, nowMs = nowMs)
            }
        }
        nowMs += 1_000L
        val warmUpPick = pool.next(emptySet(), nowMs = nowMs)!!
        assertEquals("f", initialPick.domain())
        assertTrue("warm-up must still admit slower candidates, picked ${warmUpPick.domain()}", warmUpPick.domain() in setOf("d", "e", "f"))
    }
}
