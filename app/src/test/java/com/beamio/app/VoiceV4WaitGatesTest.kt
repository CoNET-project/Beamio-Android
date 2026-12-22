package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the pure wait, deadline, call-thread delivery and late-send logic (fake clock, no sleeping, no Android).
 * Status: 未运行 (not run). Written 2026-12-22. The compile slot is held by C11, so neither Gradle nor a standalone kotlinc run
 * has executed this file. Each case names the rule it proves.
 */
class VoiceV4WaitGatesTest {

    /** A fake clock: sleep advances it, so every wait's total time is read directly. */
    private class Clock {
        var t = 0L
        val sleeps = mutableListOf<Long>()
        fun now() = t
        fun sleep(ms: Long) {
            sleeps += ms
            t += ms
        }
    }

    // ---------- PeerMailboxWait ----------

    @Test fun cachedValueReturnsAtOnceWithoutPrefetchOrSleep() {
        val c = Clock()
        var prefetches = 0
        assertEquals("keys", PeerMailboxWait.await(8_000L, 250L, c::now, c::sleep, peek = { "keys" }, prefetch = { prefetches++ }))
        assertEquals(0, prefetches)
        assertTrue(c.sleeps.isEmpty())
        assertEquals(0L, c.t)
    }

    @Test fun missPrefetchesOnceAndReturnsWhenTheCacheFills() {
        val c = Clock()
        var prefetches = 0
        val got = PeerMailboxWait.await(8_000L, 250L, c::now, c::sleep,
            peek = { if (c.t >= 1_000L) "keys" else null }, prefetch = { prefetches++ })
        assertEquals("keys", got)
        assertEquals(1, prefetches)
        assertEquals(1_000L, c.t)
    }

    @Test fun neverCachedGivesUpAtExactlyTheBudget() {
        val c = Clock()
        var prefetches = 0
        assertNull(PeerMailboxWait.await(8_000L, 250L, c::now, c::sleep, peek = { null as String? }, prefetch = { prefetches++ }))
        assertEquals(8_000L, c.t)
        assertEquals(1, prefetches)
    }

    @Test fun interruptedWaitReturnsNullAtOnce() {
        val c = Clock()
        assertNull(PeerMailboxWait.await(8_000L, 250L, c::now, sleep = { throw InterruptedException() },
            peek = { null as String? }, prefetch = {}))
        assertEquals(0L, c.t)
    }

    // ---------- Shared dial deadline (CONFIRM-r3 item 1) ----------

    @Test fun listenGetsOnlyTheTimeTheDialLeftWhenTheDialStalledSevenSeconds() {
        val c = Clock()
        val registry = VoiceV4DialDeadlineRegistry(c::now)
        val dial = registry.start("0xPeer")
        c.t = 7_000L // the dial's route lookup took 7 s
        val listen = registry.getOrStart("0xpeer")
        assertSame("listen must read the same deadline as the dial", dial, listen)
        assertNull(PeerMailboxWait.awaitWithin(listen, 250L, c::sleep, peek = { null as String? }, prefetch = {}))
        assertEquals("both stages together stay within 8 s", 8_000L, c.t)
        assertEquals("the listen waited at most the 1 s that was left", 1_000L, c.sleeps.sum())
    }

    @Test fun bothStagesStalledTotalNeverExceedsEightSeconds() {
        val c = Clock()
        val registry = VoiceV4DialDeadlineRegistry(c::now)
        val dial = registry.start("0xPeer")
        // The dial's route lookup runs the whole 8 s through the real policy: every RPC hangs to its cap.
        val policy = AddressPgpRpcPolicy(
            rpcs = listOf("https://rpc1.example", "https://rpc2.example"),
            post = { _, _, timeoutMs -> c.t += timeoutMs; RpcReply.Failed(null, timedOut = true) },
            now = c::now,
            pause = { ms -> c.t += ms; true },
            jitterMs = { 0L },
        )
        assertNull(policy.call("{}", AddressPgpRpcPolicy.Kind.DIAL, dial))
        assertTrue("the route lookup alone stays within 8 s, got ${c.t}", c.t <= 8_000L)
        val before = c.t
        assertNull(PeerMailboxWait.awaitWithin(registry.getOrStart("0xPeer"), 250L, c::sleep, peek = { null as String? }, prefetch = {}))
        assertEquals("listen with no time left must not wait", before, c.t)
        assertTrue("the whole dial stays within 8 s, got ${c.t}", c.t <= 8_000L)
    }

    @Test fun releaseEndsTheDeadlineSoANewCallStartsFresh() {
        val c = Clock()
        val registry = VoiceV4DialDeadlineRegistry(c::now)
        val first = registry.start("0xPeer")
        registry.release("0xPEER")
        assertNotSame(first, registry.getOrStart("0xpeer"))
    }
}
