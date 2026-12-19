package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** P4: control frames wait in their queue for a slot and are never dropped while waiting. */
class VoiceV4UplinkPumpTest {
    private fun waitUntil(ms: Long, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(5)
    }

    @Test fun controlFrameWaitsInQueueForASlotAndIsNotDropped() {
        val slots = VoiceV4SlotLedger(2)
        assertTrue(slots.take(2))
        val queue = ArrayBlockingQueue<Int>(8)
        listOf(1, 2, 3).forEach { queue.offer(it) }
        val sent = CopyOnWriteArrayList<Int>()
        val running = AtomicBoolean(true)
        val executor = Executors.newSingleThreadExecutor()
        val pump = Thread {
            VoiceV4Uplink.pumpWaiting(queue, slots, executor, { running.get() }) { f -> { sent.add(f) } }
        }
        pump.start()
        Thread.sleep(150)
        assertEquals("nothing leaves the queue while no slot is free", 3, queue.size)
        assertTrue(sent.isEmpty())
        slots.give(2)
        waitUntil(2_000) { sent.size == 3 }
        running.set(false)
        pump.join(2_000)
        executor.shutdownNow()
        assertEquals(listOf(1, 2, 3), sent.toList())
        assertEquals(2, slots.free())
    }

    @Test fun frameWithNoSlotIsDroppedNotQueued() {
        val slots = VoiceV4SlotLedger(1)
        assertTrue(slots.take(1))
        val executor = Executors.newSingleThreadExecutor()
        var ran = false
        val queued = VoiceV4Uplink.submitOne(9, slots, executor) { { ran = true } }
        executor.shutdownNow()
        assertFalse(queued)
        assertFalse(ran)
        assertEquals(0, slots.free())
    }
}
