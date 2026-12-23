package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Pure cache tests for commit two: peek makes no network call, and a follower wait is bounded. NOT RUN (no Android SDK here). */
class AddressPgpCachePeekTest {
    private val addr = "0x" + "a".repeat(40)

    @Test fun peekNeverAsksTheSource() {
        val loads = AtomicInteger(0)
        val cache = AddressPgpCache<String>(load = { loads.incrementAndGet(); "v" }, complete = { true }, clock = { 0L })
        assertNull(cache.peek(addr))
        assertEquals(0, loads.get())
        cache.get(addr)
        assertEquals("v", cache.peek(addr))
        assertEquals(1, loads.get())
    }

    @Test fun followerWaitIsBoundedByItsOwnLimit() {
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val cache = AddressPgpCache<String>(
            load = { started.countDown(); release.await(5, TimeUnit.SECONDS); "late" },
            complete = { true },
            clock = { 0L },
        )
        val owner = Thread { cache.get(addr) }.apply { start() }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val begun = System.nanoTime()
        val follower = cache.get(addr, followerWaitMs = 50L)
        val elapsedMs = (System.nanoTime() - begun) / 1_000_000L
        assertNull(follower)
        assertTrue("follower waited ${elapsedMs}ms", elapsedMs < 1_000L)
        release.countDown()
        owner.join(2_000L)
    }
}
