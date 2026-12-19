package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Q1: the BV01 sender is built on demand, released once when discarded, and rebuilt by the next frame. */
class VoiceV4SenderSlotTest {
    private class Fake(val id: Int) {
        var released = 0
    }

    @Test fun getBuildsOnceAndReturnsTheSameInstance() {
        var built = 0
        val slot = VoiceV4SenderSlot({ Fake(++built) }, { it.released++ })
        val first = slot.get()
        assertSame(first, slot.get())
        assertEquals(1, built)
        assertSame(first, slot.peek())
    }

    @Test fun peekDoesNotBuild() {
        var built = 0
        val slot = VoiceV4SenderSlot({ Fake(++built) }, { it.released++ })
        assertNull(slot.peek())
        assertEquals(0, built)
    }

    @Test fun discardReleasesOnceAndTheNextGetBuildsAFreshOne() {
        var built = 0
        val slot = VoiceV4SenderSlot({ Fake(++built) }, { it.released++ })
        val old = slot.get()
        slot.discard()
        assertEquals("the old sender is released exactly once", 1, old.released)
        assertNull(slot.peek())
        val fresh = slot.get()
        assertNotSame(old, fresh)
        assertEquals(2, built)
        slot.discard()
        slot.discard()
        assertEquals("a second discard releases nothing more", 1, old.released)
    }

    @Test fun discardWithNothingBuiltDoesNothing() {
        var released = 0
        val slot = VoiceV4SenderSlot({ Fake(1) }, { released++ })
        slot.discard()
        assertEquals(0, released)
    }

    @Test fun failingReleaseStillClearsTheSlot() {
        val slot = VoiceV4SenderSlot({ Fake(1) }, { throw IllegalStateException("boom") })
        slot.get()
        slot.discard()
        assertNull(slot.peek())
    }

    @Test fun failingCreateLeavesNothingBehindAndTheNextGetTriesAgain() {
        var attempts = 0
        val slot = VoiceV4SenderSlot({ if (++attempts == 1) throw IllegalStateException("encoder") else Fake(attempts) }, { })
        try {
            slot.get()
            fail("the first create must throw")
        } catch (_: IllegalStateException) {
        }
        assertNull(slot.peek())
        assertTrue(slot.get().id == 2)
    }
}
