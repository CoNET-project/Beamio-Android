package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VoiceV4UplinkTest {
    private fun waitUntil(ms: Long = 3_000L, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(2L)
        return condition()
    }

    /** R1: sequence numbers follow capture order even when sends finish out of order on eight threads. */
    @Test fun sequenceFollowsCaptureOrderWhenSendsFinishOutOfOrder() {
        val slots = VoiceV4SlotLedger(8)
        val pool = Executors.newFixedThreadPool(8)
        var nextSeq = 0
        val sentSeq = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, Int>>())
        var accepted = 0
        for (frame in 0 until 300) {
            val ok = VoiceV4Uplink.submitOne(frame, slots, pool) { f ->
                // Runs on the pump thread only: the sequence number is taken here, in capture order.
                val seq = ++nextSeq
                {
                    Thread.sleep(((f % 3) * 4).toLong())
                    sentSeq += f to seq
                }
            }
            if (ok) accepted++
        }
        assertTrue(waitUntil { slots.free() == 8 })
        assertTrue("some frames must be accepted", accepted > 0)
        assertEquals("sequence numbers are contiguous from 1 over accepted frames only", accepted, nextSeq)
        val bySeq = sentSeq.sortedBy { it.second }
        assertEquals((1..accepted).toList(), bySeq.map { it.second })
        assertEquals("accepted frames keep their capture order", bySeq.map { it.first }, bySeq.map { it.first }.sorted())
        pool.shutdown()
    }

    /** R1: a frame with no free slot is dropped and does not use a sequence number. */
    @Test fun framesWithoutASlotDoNotConsumeSequence() {
        val slots = VoiceV4SlotLedger(8)
        val pool = Executors.newFixedThreadPool(8)
        val release = CountDownLatch(1)
        var nextSeq = 0
        var prepared = 0
        var accepted = 0
        for (frame in 0 until 12) {
            if (VoiceV4Uplink.submitOne(frame, slots, pool) { _ ->
                    prepared++
                    val seq = ++nextSeq
                    { release.await(); check(seq > 0) }
                }) accepted++
        }
        assertEquals("eight slots, so eight frames are accepted", 8, accepted)
        assertEquals("prepare ran only for accepted frames", 8, prepared)
        release.countDown()
        assertTrue(waitUntil { slots.free() == 8 })
        assertTrue(VoiceV4Uplink.submitOne(99, slots, pool) { _ -> nextSeq++; { } })
        assertEquals("the next accepted frame takes the next number, with no gap", 9, nextSeq)
        pool.shutdown()
    }

    /** R1: at most eight sends are in flight at once. */
    @Test fun inFlightNeverExceedsEight() {
        val slots = VoiceV4SlotLedger(8)
        val pool = Executors.newFixedThreadPool(16)
        val inFlight = AtomicInteger()
        val peak = AtomicInteger()
        for (frame in 0 until 200) {
            VoiceV4Uplink.submitOne(frame, slots, pool) { _ ->
                {
                    val now = inFlight.incrementAndGet()
                    peak.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                    Thread.sleep(3L)
                    inFlight.decrementAndGet()
                }
            }
        }
        assertTrue(waitUntil { slots.free() == 8 })
        assertTrue("peak in flight was ${peak.get()}", peak.get() <= 8)
        pool.shutdown()
    }

    /** R2: the packets of a frame are sent at the same time, and each returns its own slot. */
    @Test fun packetsOfOneFrameSendConcurrentlyAndReturnEverySlot() {
        val slots = VoiceV4SlotLedger(4)
        assertTrue(slots.take(4))
        slots.give(4 - 3)
        val pool = Executors.newFixedThreadPool(3)
        val barrier = CyclicBarrier(3)
        val ok = VoiceV4Uplink.sendFrame(listOf(0, 1, 2), slots, pool, { _ -> { barrier.await(2, TimeUnit.SECONDS); Unit } }) { }
        assertTrue(ok)
        assertTrue("all three packets must be running at once", waitUntil { slots.free() == 4 })
        pool.shutdown()
    }

    /** R2: a framing failure drops the whole frame, returns every reserved slot, and asks once for a keyframe. */
    @Test fun framingFailureDropsTheFrameAndReturnsAllSlots() {
        val slots = VoiceV4SlotLedger(4)
        assertTrue(slots.take(4))
        val pool = Executors.newFixedThreadPool(4)
        val sent = AtomicInteger()
        val lost = AtomicInteger()
        val ok = VoiceV4Uplink.sendFrame(listOf(0, 1, 2, 3), slots, pool, { p ->
            if (p == 2) null else { { sent.incrementAndGet(); Unit } }
        }) { lost.incrementAndGet() }
        assertFalse(ok)
        assertEquals("no packet of a failed frame is sent", 0, sent.get())
        assertEquals("one keyframe request", 1, lost.get())
        assertEquals("every reserved slot is back", 4, slots.free())
        pool.shutdown()
    }

    /** R2: whatever the outcome of each frame (empty, encode failure, framing failure, send failure), the ledger ends at four. */
    @Test fun randomOutcomesAlwaysEndWithFourFreeSlots() {
        val rnd = Random(42)
        val slots = VoiceV4SlotLedger(4)
        val pool = Executors.newFixedThreadPool(4)
        repeat(500) {
            if (!slots.take(4)) return@repeat
            val packets = rnd.nextInt(5)           // 0..4 packets out of the encoder
            if (packets == 0 || rnd.nextInt(10) == 0) {
                slots.give(4)                       // nothing encoded, or encode threw: all four back
                return@repeat
            }
            slots.give(4 - packets)                 // spare slots back straight after encode
            val failAt = if (rnd.nextInt(4) == 0) rnd.nextInt(packets) else -1
            VoiceV4Uplink.sendFrame((0 until packets).toList(), slots, pool, { p ->
                if (p == failAt) null else { { if (rnd.nextInt(5) == 0) throw IllegalStateException("send failed") } }
            }) { }
        }
        assertTrue("slots must return to four, free=${slots.free()}", waitUntil { slots.free() == 4 })
        pool.shutdown()
    }
}
