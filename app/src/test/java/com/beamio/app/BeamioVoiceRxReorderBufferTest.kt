package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-2 audio RX reorder: window 8 / max ahead 12, PWA defect fixes, counter split,
 * heartbeat (tiny payload) not swallowed.
 */
class BeamioVoiceRxReorderBufferTest {
    private fun pcm(n: Int) = ByteArray(n) { it.toByte() }

    private fun assertReleased(
        expected: List<Pair<Int, ByteArray>>,
        actual: List<Pair<Int, ByteArray>>,
    ) {
        assertEquals("seq list", expected.map { it.first }, actual.map { it.first })
        expected.zip(actual).forEachIndexed { i, (e, a) ->
            assertTrue("payload[$i]", e.second.contentEquals(a.second))
        }
    }

    private fun assertReleasedLong(
        expected: List<Pair<Long, ByteArray>>,
        actual: List<Pair<Long, ByteArray>>,
    ) {
        assertEquals("seq list", expected.map { it.first }, actual.map { it.first })
        expected.zip(actual).forEachIndexed { i, (e, a) ->
            assertTrue("payload[$i]", e.second.contentEquals(a.second))
        }
    }

    @Test
    fun defaultsAreWindow8Max12() {
        val b = BeamioVoiceRxReorderBuffer()
        assertEquals(8, b.windowN)
        assertEquals(12, b.maxAhead)
        assertEquals(240, b.holdMs)
    }

    @Test
    fun inOrderFramesPassStraightThrough() {
        val b = BeamioVoiceRxReorderBuffer()
        assertReleased(listOf(1 to pcm(2)), b.accept(1, pcm(2)))
        assertReleased(listOf(2 to pcm(2)), b.accept(2, pcm(2)))
        assertEquals(0, b.skippedByWindow)
        assertEquals(0, b.skippedByTimeout)
    }

    @Test
    fun outOfOrderHeldUntilGapFilled() {
        val b = BeamioVoiceRxReorderBuffer()
        assertTrue(b.accept(1, pcm(2)).isNotEmpty())
        assertTrue(b.accept(3, pcm(4)).isEmpty())
        assertTrue(b.needsHoldTimer())
        val released = b.accept(2, pcm(3))
        assertReleased(listOf(2 to pcm(3), 3 to pcm(4)), released)
    }

    @Test
    fun heartbeatTinyPcmPassesWhenDue() {
        // 10-byte BPCM strips to 2 bytes PCM — must not be swallowed.
        val heartbeat = pcm(2)
        val b = BeamioVoiceRxReorderBuffer()
        val out = b.accept(10, heartbeat)
        assertEquals(1, out.size)
        assertEquals(10, out[0].first)
        assertEquals(2, out[0].second.size)
    }

    @Test
    fun timeoutSkipsOnlyCurrentHole_notLaterHeld() {
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        b.accept(3L, pcm(3), 0L)
        b.accept(4L, pcm(4), 0L)
        assertEquals(2L, b.next)
        assertTrue(b.needsHoldTimer())
        b.markHoldTimerArmed(2)
        val released = b.onHoldTimeout(240L)
        // Skipped hole 2 only; then drains 3 and 4.
        assertEquals(1, b.skippedByTimeout)
        assertEquals(0, b.skippedByWindow)
        assertReleasedLong(listOf(3L to pcm(3), 4L to pcm(4)), released)
        assertEquals(5L, b.next)
    }

    @Test
    fun headGapChangeClearsArmedTimer() {
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1, pcm(1))
        b.accept(3, pcm(3))
        b.markHoldTimerArmed(2)
        assertEquals(2L, b.armedHoldSeq())
        // Filling the hole advances next → armed timer for old hole is stale.
        b.accept(2, pcm(2))
        assertEquals(null, b.armedHoldSeq())
    }

    @Test
    fun windowForceSkipsWhenAheadReachesWindow() {
        val b = BeamioVoiceRxReorderBuffer(windowN = 8, maxAhead = 12)
        b.accept(1, pcm(1))
        // Hold 9 frames ahead of next=2 → ahead = 9 >= window 8.
        for (s in 3..10) {
            b.accept(s, pcm(s))
        }
        // Accepting 10 should force-skip hole 2 and drain 3..10.
        assertTrue(b.skippedByWindow >= 1)
        assertEquals(0, b.skippedByTimeout)
        assertTrue((b.next ?: 0) >= 11)
    }

    @Test
    fun maxAhead12CapsForceSkip() {
        val b = BeamioVoiceRxReorderBuffer(windowN = 8, maxAhead = 12)
        b.accept(1, pcm(1))
        // next=2; hold seq 14 → ahead=12 → force.
        b.accept(14, pcm(14))
        assertTrue(b.skippedByWindow >= 1)
        assertEquals(7L, b.next)
    }

    @Test
    fun a2_c4_holdDeadlineUsesEarliestArrivedFrame_notLatest() {
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        b.accept(3L, pcm(3), 100L)
        b.accept(4L, pcm(4), 400L)
        assertEquals(340L, b.nextHoldDeadlineMs())

        val second = BeamioVoiceRxReorderBuffer()
        second.accept(1L, pcm(1), 0L)
        second.accept(5L, pcm(5), 0L)
        second.accept(2L, pcm(2), 300L)
        assertEquals(240L, second.nextHoldDeadlineMs())
    }

    @Test
    fun a2_headGapFilledInvalidatesStaleTimer() {
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        b.accept(3L, pcm(3), 0L)
        assertReleasedLong(listOf(2L to pcm(2), 3L to pcm(3)), b.accept(2L, pcm(2), 320L))
        assertEquals(null, b.nextHoldDeadlineMs())
        b.accept(5L, pcm(5), 320L)
        assertTrue(b.onHoldTimeout(500L).isEmpty())
        assertEquals(0, b.skippedByTimeout)
        assertReleasedLong(listOf(5L to pcm(5)), b.onHoldTimeout(960L))
    }

    @Test
    fun a2_timeoutSkipsExpiredHeadGapOnly_preservesLaterHole() {
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        b.accept(3L, pcm(3), 0L)
        b.accept(5L, pcm(5), 320L)
        assertReleasedLong(listOf(3L to pcm(3)), b.onHoldTimeout(240L))
        assertEquals(1, b.skippedByTimeout)
        assertEquals(1, b.heldSize)
        assertReleasedLong(listOf(5L to pcm(5)), b.onHoldTimeout(960L))
        assertEquals(2, b.skippedByTimeout)
    }

    @Test
    fun a2_timeoutSkipsMultiSeqHeadGapInOneFire() {
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        b.accept(4L, pcm(4), 0L)
        assertReleasedLong(listOf(4L to pcm(4)), b.onHoldTimeout(240L))
        assertEquals(2, b.skippedByTimeout)
    }

    @Test
    fun markNonAudioFillsSharedAudioSequenceWithoutFakePcm() {
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        b.accept(3L, pcm(3), 10L)
        assertReleasedLong(listOf(3L to pcm(3)), b.markNonAudio(2L, 20L))
        assertEquals(null, b.nextHoldDeadlineMs())
        val wide = BeamioVoiceRxReorderBuffer()
        assertReleasedLong(listOf(2_147_483_648L to pcm(2)), wide.accept(2_147_483_648L, pcm(2), 30L))
    }

    @Test
    fun mutation_timeoutMustNotFlushAllHeld() {
        // If timeout wrongly flushed all held keys as skips, 3 and 4 would be lost.
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        b.accept(3L, pcm(3), 0L)
        b.accept(4L, pcm(4), 0L)
        val released = b.onHoldTimeout(240L)
        assertTrue(
            "timeout must release later held frames, not discard them",
            released.any { it.first == 3L } && released.any { it.first == 4L },
        )
        assertFalse(
            "timeout must not count later frames as window skips",
            b.skippedByWindow >= 2 && b.skippedByTimeout == 0,
        )
    }

    @Test
    fun mutation_headGapChangeMustInvalidateTimer() {
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1, pcm(1))
        b.accept(4, pcm(4))
        b.markHoldTimerArmed(2)
        // Delivering 2 then 3 moves the head; old timer for hole 2 must clear.
        b.accept(2, pcm(2))
        assertTrue(
            "armed timer must clear when head gap changes (else stale timeout skips wrong hole)",
            b.armedHoldSeq() == null || b.armedHoldSeq() == b.next,
        )
    }

    @Test
    fun waitForAMissingFrameNeverExceeds240Ms() {
        // Even with the default window of 8 frames of 80 ms, the wait for a hole is capped at 240 ms.
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        b.accept(3L, pcm(3), 0L)
        assertEquals(240L, b.nextHoldDeadlineMs())
        assertTrue(b.onHoldTimeout(239L).isEmpty())
        assertReleasedLong(listOf(3L to pcm(3)), b.onHoldTimeout(240L))
    }

    @Test
    fun burstReleaseKeepsEveryHeldFrame() {
        // One hole filled while seven later frames are held (the window of 8 holds at most 7 ahead of the hole;
        // an eighth would force-skip the hole): all eight come out, in order, none dropped.
        val b = BeamioVoiceRxReorderBuffer()
        b.accept(1L, pcm(1), 0L)
        for (s in 3L..9L) b.accept(s, pcm(s.toInt()), 0L)
        val released = b.accept(2L, pcm(2), 10L)
        assertEquals((2L..9L).toList(), released.map { it.first })
        assertEquals(0, b.heldSize)
        assertEquals(0, b.skippedHoles)
    }
}
