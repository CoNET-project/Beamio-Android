package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceV4EarlyMediaTest {
    private fun packet(kind: Int, seq: Long) = VoiceV4EarlyMedia.Packet(kind, ByteArray(1), seq, 0L)

    /** V8: early video is kept and delivered in arrival order when the call goes live; later packets go straight through. */
    @Test fun keptVideoIsDeliveredInArrivalOrderOnOpen() {
        val gate = VoiceV4EarlyMedia<String>()
        for (seq in 0L..4L) assertFalse(gate.offer("A", packet(1, seq)) { })
        val out = ArrayList<Long>()
        assertFalse(gate.open("A") { out.add(it.seq) })
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L), out)
        assertTrue(gate.offer("A", packet(1, 5L)) { out.add(it.seq) })
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L), out)
    }

    /** V8: audio is never kept; late speech would only add delay. */
    @Test fun audioBeforeOpenIsNotKept() {
        val gate = VoiceV4EarlyMedia<String>()
        assertFalse(gate.offer("A", packet(0, 0L)) { })
        val out = ArrayList<Long>()
        gate.open("A") { out.add(it.seq) }
        assertEquals(emptyList<Long>(), out)
    }

    /**
     * V8 ordering under concurrent arrival: a producer offers 1000 packets while another thread opens the call at an arbitrary
     * point. Every packet must be delivered exactly once and in arrival order.
     */
    @Test fun concurrentArrivalDuringOpenKeepsOrder() {
        val gate = VoiceV4EarlyMedia<String>(max = 2_000)
        val out = ArrayList<Long>()
        val producer = Thread {
            for (seq in 0L until 1_000L) gate.offer("A", packet(1, seq)) { out.add(it.seq) }
        }
        val opener = Thread { gate.open("A") { out.add(it.seq) } }
        producer.start()
        opener.start()
        producer.join()
        opener.join()
        assertEquals((0L until 1_000L).toList(), out)
    }

    /** V8 overflow: the earliest packets stay, later ones are dropped, and the open reports the overflow once. */
    @Test fun overflowKeepsEarliestAndReports() {
        val gate = VoiceV4EarlyMedia<String>(max = 3)
        for (seq in 0L..5L) gate.offer("A", packet(1, seq)) { }
        val out = ArrayList<Long>()
        assertTrue(gate.open("A") { out.add(it.seq) })
        assertEquals(listOf(0L, 1L, 2L), out)
        assertFalse(gate.open("A") { })
    }

    /** A packet for another call clears the kept packets of the earlier one. */
    @Test fun otherCallClearsKeptPackets() {
        val gate = VoiceV4EarlyMedia<String>()
        gate.offer("A", packet(1, 0L)) { }
        gate.offer("B", packet(1, 1L)) { }
        val out = ArrayList<Long>()
        gate.open("B") { out.add(it.seq) }
        assertEquals(listOf(1L), out)
    }

    /** After the call ends its kept packets are gone and its late packets are not kept again. */
    @Test fun closedCallDropsKeptAndRefusesLatePackets() {
        val gate = VoiceV4EarlyMedia<String>()
        gate.offer("A", packet(1, 0L)) { }
        gate.close("A")
        assertFalse(gate.offer("A", packet(1, 1L)) { })
        val out = ArrayList<Long>()
        gate.open("A") { out.add(it.seq) }
        assertEquals(emptyList<Long>(), out)
    }
    /** R5a: a blocked decode on a live call must not hold the gate; another packet of the same call still goes through. */
    @Test fun blockedDecodeDoesNotHoldTheGate() {
        val gate = VoiceV4EarlyMedia<String>()
        gate.open("A") { }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val first = Thread {
            gate.offer("A", packet(1, 0L)) { entered.countDown(); release.await() }
        }
        first.start()
        assertTrue("first decode did not start", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val second = java.util.concurrent.CompletableFuture.supplyAsync {
            gate.offer("A", packet(0, 1L)) { }
        }
        val finished = runCatching { second.get(2, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()
        release.countDown()
        first.join(2_000)
        assertTrue("a second packet waited behind a blocked decode", finished == true)
    }

    /** R5b: closing an old call must not close the new one. */
    @Test fun closingOldCallLeavesNewCallLive() {
        val gate = VoiceV4EarlyMedia<String>()
        gate.open("B") { }
        gate.close("A")
        val out = ArrayList<Long>()
        assertTrue(gate.offer("B", packet(1, 7L)) { out.add(it.seq) })
        assertEquals(listOf(7L), out)
    }
}
