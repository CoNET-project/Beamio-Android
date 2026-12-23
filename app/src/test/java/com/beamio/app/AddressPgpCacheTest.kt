package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AddressPgpCacheTest {
    private val address = "0x" + "ab".repeat(20)
    private val other = "0x" + "cd".repeat(20)

    private class Rig(maxEntries: Int = AddressPgpCache.MAX_ENTRIES) {
        var now = 1_000L
        var answer: (String) -> String? = { "v1" }
        val loads = ArrayList<String>()
        val cache = AddressPgpCache<String>(
            load = { key -> loads.add(key); answer(key) },
            complete = { it != "partial" },
            clock = { now },
            maxEntries = maxEntries,
        )
    }

    @Test fun aValueIsServedFor599SecondsAndAskedAgainAt600() {
        val rig = Rig()
        assertEquals("v1", rig.cache.get(address))
        rig.answer = { "v2" }
        rig.now += 599_999L
        assertEquals("v1", rig.cache.get(address))
        assertEquals(1, rig.loads.size)
        rig.now += 1L
        assertEquals("a value of 600 s must be asked again", "v2", rig.cache.get(address))
        assertEquals(2, rig.loads.size)
    }

    @Test fun aFailureIsNeverStoredAndNeverAHit() {
        val rig = Rig()
        rig.answer = { null }
        assertNull(rig.cache.get(address))
        assertNull(rig.cache.get(address))
        assertEquals("a failure must be asked again", 2, rig.loads.size)
        rig.answer = { "v1" }
        assertEquals("v1", rig.cache.get(address))
    }

    @Test fun aFailureAfterExpiryNeverReturnsTheOldValue() {
        val rig = Rig()
        assertEquals("v1", rig.cache.get(address))
        rig.now += AddressPgpCache.TTL_MS
        rig.answer = { null }
        assertNull(rig.cache.get(address))
        assertNull(rig.cache.get(address))
        assertEquals(3, rig.loads.size)
    }

    @Test fun aPartialResultIsReturnedButNotStored() {
        val rig = Rig()
        rig.answer = { "partial" }
        assertEquals("partial", rig.cache.get(address))
        rig.answer = { "v1" }
        assertEquals("v1", rig.cache.get(address))
        assertEquals(2, rig.loads.size)
    }

    @Test fun oneAddressInAnyCaseIsOneEntryAndANonAddressIsNeverAsked() {
        val rig = Rig()
        assertEquals("v1", rig.cache.get(" 0x" + "AB".repeat(20) + " "))
        assertEquals("v1", rig.cache.get(address))
        assertEquals(listOf(address), rig.loads)
        assertNull(rig.cache.get("0x1234"))
        assertNull(rig.cache.latest(""))
        assertEquals(1, rig.loads.size)
    }

    @Test fun latestAlwaysAsksAndRefreshesTheStoredValue() {
        val rig = Rig()
        assertEquals("v1", rig.cache.get(address))
        rig.answer = { "v2" }
        assertEquals("v2", rig.cache.latest(address))
        assertEquals("v2", rig.cache.get(address))
        assertEquals(2, rig.loads.size)
        rig.answer = { null }
        assertNull("a failed latest lookup must not answer from memory", rig.cache.latest(address))
    }

    @Test fun theOldestEntryLeavesAtTheLimit() {
        val rig = Rig(maxEntries = 1)
        rig.cache.get(address)
        rig.cache.get(other)
        rig.cache.get(other)
        assertEquals(2, rig.loads.size)
        rig.cache.get(address)
        assertEquals(listOf(address, other, address), rig.loads)
    }

    private fun waitUntilParked(thread: Thread) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (thread.state != Thread.State.TIMED_WAITING || thread.stackTrace.map { "${it.className}.${it.methodName}" }.let { s -> "java.util.concurrent.CountDownLatch.await" !in s || "com.beamio.app.AddressPgpCache.get" !in s || s.any { it.endsWith(".loadAndStore") } }) {
            assertTrue("the second lookup did not wait for the first", System.nanoTime() < limit && thread.isAlive)
            Thread.sleep(1)
        }
    }

    private fun overlapping(result: String?): Pair<Int, List<String?>> {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loads = AtomicInteger()
        val cache = AddressPgpCache<String>(
            load = {
                loads.incrementAndGet()
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                result
            },
            complete = { true }, clock = { 0L },
        )
        val first = AtomicReference<String?>("unset")
        val second = AtomicReference<String?>("unset")
        val a = Thread { first.set(cache.get(address)) }.apply { isDaemon = true; start() }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val b = Thread { second.set(cache.get(address)) }.apply { isDaemon = true; start() }
        waitUntilParked(b)
        release.countDown()
        a.join(10_000)
        b.join(10_000)
        val shared = loads.get()
        // The next caller after a failure is not held back by it; after a success it is a hit.
        cache.get(address)
        assertEquals(if (result == null) shared + 1 else shared, loads.get())
        return shared to listOf(first.get(), second.get())
    }

    @Test fun overlappingLookupsOfOneAddressShareOneRequest() {
        assertEquals(1 to listOf<String?>("v1", "v1"), overlapping("v1"))
    }

    @Test fun aSharedFailureIsAFailureForBothAndBlocksNobodyLater() {
        assertEquals(1 to listOf<String?>(null, null), overlapping(null))
    }

    @Test fun prefetchQueuesOnceAndNothingWhenFresh() {
        val rig = Rig()
        val queue = ArrayList<Runnable>()
        rig.cache.prefetch(address) { queue.add(it) }
        rig.cache.prefetch(address.uppercase().replace("0X", "0x")) { queue.add(it) }
        assertEquals(1, queue.size)
        assertEquals("prefetch itself must not ask", 0, rig.loads.size)
        queue.removeAt(0).run()
        assertEquals(1, rig.loads.size)
        rig.cache.prefetch(address) { queue.add(it) }
        assertTrue(queue.isEmpty())
        assertEquals("v1", rig.cache.get(address))
        assertEquals(1, rig.loads.size)
        rig.now += AddressPgpCache.TTL_MS
        rig.cache.prefetch(address) { queue.add(it) }
        assertEquals(1, queue.size)
    }

    @Test fun prefetchNeverThrowsAndAFullQueueDoesNotBlockTheNextOne() {
        val rig = Rig()
        rig.cache.prefetch(address) { throw RejectedExecutionException() }
        val queue = ArrayList<Runnable>()
        rig.answer = { throw IllegalStateException("load") }
        rig.cache.prefetch(address) { queue.add(it) }
        assertEquals(1, queue.size)
        queue.removeAt(0).run()
        rig.answer = { "v1" }
        assertEquals("a failed prefetch must not leave a lookup behind", "v1", rig.cache.get(address))
    }

    private fun source(name: String) = File("src/main/java/com/beamio/app/$name").readText()

    /** Relay selection reads the stored keys; a message sealed to a key, and the published-key comparison, always ask. */
    @Test fun onlyRelaySelectionReadsStoredKeys() {
        val lookup = source("BeamioAddressPgp.kt")
        assertTrue(lookup.contains("fun searchKey(address: String): Keys? =\n        searchKeyWithin(address, AddressPgpRpcPolicy.Kind.WAIT, newDeadline(AddressPgpRpcPolicy.Kind.WAIT))"))
        assertTrue(lookup.contains("fun peek(address: String): Keys? = cache.peek(address)"))
        assertTrue(lookup.contains("fun searchKeyLatest(address: String): Keys? = cache.latest(address)"))
        assertTrue(lookup.contains("clock = { SystemClock.elapsedRealtime() }"))
        assertTrue(source("BeamioVoiceOfferIdentity.kt").contains("BeamioAddressPgp.searchKeyLatest(secrets.eoa)"))
        val signaling = source("BeamioNativeVoiceSignaling.kt")
        // Call thread: cache only (peek). The full lookup is handed to the background task (fullLookup), which reads the latest value.
        for (function in listOf("private fun postHangupToMailbox(", "fun endPeerMailboxAfterRelayLoss(")) {
            val body = signaling.substringAfter(function).substringBefore("\n    }")
            assertTrue(function, body.contains("BeamioAddressPgp.peek("))
            assertTrue(function, body.contains("BeamioAddressPgp.searchKeyLatest("))
            assertFalse(function, body.contains("BeamioAddressPgp.searchKey("))
        }
    }

    /** The lookup ahead of the accept starts only after the call was reported as ringing, on both entry paths. */
    @Test fun theCallerIsLookedUpOnlyOnceTheVerifiedCallRings() {
        val ring = source("MainActivity.kt").substringAfter("override fun ring(").substringBefore("override fun dial(")
        assertTrue(ring.indexOf("BeamioAddressPgp.prefetch(peer)") > ring.indexOf("BeamioTelecomService.reportIncoming("))
        val retain = source("VoiceV4ColdOffer.kt").substringAfter("private fun retain(").substringBefore("main.postDelayed")
        val report = retain.indexOf("BeamioTelecomService.reportIncoming(")
        assertTrue(report >= 0 && retain.indexOf("BeamioAddressPgp.prefetch(signer)") > report)
    }
}
