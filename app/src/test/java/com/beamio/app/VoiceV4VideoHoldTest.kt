package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** P5 / R2: one BV01 frame's slot reservation, shared by the encoder units of one submit. */
class VoiceV4VideoHoldTest {
    private fun packets(n: Int) = List(n) { ByteArray(10) { n.toByte() } }

    @Test fun oneToFourPacketsReturnTheSpareSlotsAndKeepTheRest() {
        for (n in 1..4) {
            val slots = VoiceV4SlotLedger(4)
            val hold = VoiceV4VideoHold(slots)
            assertTrue(hold.reserve())
            var queued = 0
            hold.unit(packets(n)) { queued = it.size; true }
            assertEquals("n=$n queued", n, queued)
            assertFalse("n=$n no keyframe", hold.finish())
            assertEquals("n=$n only the packets' slots are held", 4 - n, slots.free())
            slots.give(n)
            assertEquals(4, slots.free())
        }
    }

    @Test fun moreThanFourPacketsDropsTheFrameAndRequestsAKeyframe() {
        val slots = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(slots)
        assertTrue(hold.reserve())
        var called = false
        hold.unit(packets(5)) { called = true; true }
        assertFalse("five packets are never queued", called)
        assertTrue(hold.finish())
        assertEquals(4, slots.free())
    }

    @Test fun emptyEncodeReturnsAllFourSlotsWithoutKeyframe() {
        val slots = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(slots)
        assertTrue(hold.reserve())
        assertFalse(hold.finish())
        assertEquals(4, slots.free())
    }

    @Test fun emptyUnitIsDroppedAndAsksForAKeyframe() {
        val slots = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(slots)
        assertTrue(hold.reserve())
        hold.unit(emptyList()) { true }
        assertTrue(hold.finish())
        assertEquals(4, slots.free())
    }

    @Test fun secondUnitInTheSameSubmitIsQueuedWhileTheReservationCoversIt() {
        val slots = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(slots)
        assertTrue(hold.reserve())
        hold.unit(packets(2)) { true }
        var called = false
        hold.unit(packets(1)) { called = true; true }
        assertTrue("the second unit fits the reservation", called)
        assertFalse(hold.finish())
        assertEquals("three packets hold three slots", 1, slots.free())
        slots.give(3)
        assertEquals(4, slots.free())
    }

    @Test fun unitBeyondTheReservationIsDroppedAndDoesNotReturnSlotsTwice() {
        val slots = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(slots)
        assertTrue(hold.reserve())
        hold.unit(packets(3)) { true }
        var called = false
        hold.unit(packets(2)) { called = true; true }
        assertFalse("five packets in all are never queued", called)
        assertTrue(hold.finish())
        assertEquals("the first unit's three packets still hold three", 1, slots.free())
        slots.give(3)
        assertEquals(4, slots.free())
    }

    @Test fun queueFullReturnsTheFrameSlotsAndAsksForAKeyframe() {
        val slots = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(slots)
        assertTrue(hold.reserve())
        hold.unit(packets(3)) { false }
        assertTrue(hold.finish())
        assertEquals(4, slots.free())
    }

    @Test fun randomOutcomesAlwaysEndWithAllFourSlots() {
        val random = Random(20261219)
        repeat(500) {
            val slots = VoiceV4SlotLedger(4)
            val hold = VoiceV4VideoHold(slots)
            if (hold.reserve()) {
                val queued = mutableListOf<Int>()
                repeat(random.nextInt(0, 3)) {
                    val n = random.nextInt(0, 6)
                    hold.unit(packets(n)) { list ->
                        val accept = random.nextBoolean()
                        if (accept) queued += list.size
                        accept
                    }
                }
                hold.finish()
                queued.forEach { slots.give(it) }
            }
            assertEquals(4, slots.free())
        }
    }
}
