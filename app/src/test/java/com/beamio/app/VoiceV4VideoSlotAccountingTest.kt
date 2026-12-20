package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Video hold against a real slot ledger of four. The sender returns the slots it used; finish returns the rest. After every
 * case the ledger is back at four.
 */
class VoiceV4VideoSlotAccountingTest {
    private fun packets(n: Int): List<ByteArray> = List(n) { byteArrayOf(it.toByte()) }

    @Test fun oneThenOneReturnsTwoThroughTheSenderAndTwoThroughFinish() {
        val ledger = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(ledger, 4)
        assertTrue(hold.reserve())
        assertEquals(0, ledger.free())
        hold.unit(packets(1)) { ledger.give(1); true }
        assertEquals(1, ledger.free())
        hold.unit(packets(1)) { ledger.give(1); true }
        assertEquals(2, ledger.free())
        assertFalse(hold.finish())
        assertEquals(4, ledger.free())
    }

    @Test fun oneThenThreeLeavesNothingHeldAtFinish() {
        val ledger = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(ledger, 4)
        assertTrue(hold.reserve())
        hold.unit(packets(1)) { ledger.give(1); true }
        assertEquals(1, ledger.free())
        hold.unit(packets(3)) { ledger.give(3); true }
        assertEquals(4, ledger.free())
        assertFalse(hold.finish())
        assertEquals(4, ledger.free())
    }

    @Test fun fourInOneUnitReturnsEverySlotThroughTheSender() {
        val ledger = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(ledger, 4)
        assertTrue(hold.reserve())
        hold.unit(packets(4)) { ledger.give(4); true }
        assertEquals(4, ledger.free())
        assertFalse(hold.finish())
        assertEquals(4, ledger.free())
    }

    @Test fun twoThenThreeRefusesTheSecondUnitAndFinishReturnsTheRest() {
        val ledger = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(ledger, 4)
        assertTrue(hold.reserve())
        hold.unit(packets(2)) { ledger.give(2); true }
        assertEquals(2, ledger.free())
        var handedOver = false
        hold.unit(packets(3)) { handedOver = true; true }
        assertFalse("three packets exceed the two still held", handedOver)
        assertTrue("the frame needs a keyframe after a drop", hold.finish())
        assertEquals(4, ledger.free())
    }

    @Test fun refusedHandOverReturnsItsSlotsAndAsksForAKeyframe() {
        val ledger = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(ledger, 4)
        assertTrue(hold.reserve())
        hold.unit(packets(2)) { false }
        assertEquals("refused slots stay with the frame", 0, ledger.free())
        assertTrue(hold.finish())
        assertEquals(4, ledger.free())
    }

    @Test fun closeMidFrameReturnsEverySlot() {
        val ledger = VoiceV4SlotLedger(4)
        val hold = VoiceV4VideoHold(ledger, 4)
        assertTrue(hold.reserve())
        hold.unit(packets(1)) { ledger.give(1); true }
        assertEquals(1, ledger.free())
        hold.finish()
        assertEquals(4, ledger.free())
    }

    @Test fun reserveIsRefusedWhenTheLedgerIsShortAndChangesNothing() {
        val ledger = VoiceV4SlotLedger(4)
        assertTrue(ledger.take(1))
        val hold = VoiceV4VideoHold(ledger, 4)
        assertFalse(hold.reserve())
        assertFalse(hold.finish())
        assertEquals(3, ledger.free())
    }
}
