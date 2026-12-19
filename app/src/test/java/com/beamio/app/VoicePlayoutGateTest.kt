package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePlayoutGateTest {
    /** 20 ms of 16 kHz mono, in frames (samples). */
    private val block = 320L

    /** R4a: the 160 ms window starts at the first block and is not restarted by later blocks. */
    @Test fun windowStartsAtTheFirstBlockAndLaterBlocksDoNotRestartIt() {
        val gate = VoicePlayoutGate()
        var now = 0L
        assertFalse(gate.onBlockWhileBuffering(now, block))
        assertEquals("the poll may wait only to the 160 ms mark", 160L, gate.pollTimeoutMs(now))
        for (i in 1..7) {
            now += 20L
            assertFalse("a block at ${now} ms must not start playback yet", gate.onBlockWhileBuffering(now, block))
            assertEquals("the remaining wait shrinks with the first block, not with the last", 160L - now, gate.pollTimeoutMs(now))
        }
        now = 160L
        assertTrue("playback starts exactly 160 ms after the first block", gate.onTimeout(now))
    }

    /** R4a: 240 ms held starts playback at once, before the 160 ms window. */
    @Test fun twoHundredFortyMsStartsAtOnce() {
        val gate = VoicePlayoutGate()
        assertFalse(gate.onBlockWhileBuffering(0L, 2_560L))
        assertTrue(gate.onBlockWhileBuffering(20L, 1_280L))
    }

    /** R4b: a block gap while audio still plays does not re-buffer; the gap is only real once the played head catches up. */
    @Test fun gapDoesNotRebufferWhileWrittenAudioIsStillPlaying() {
        val gate = VoicePlayoutGate()
        gate.onBlockWhileBuffering(0L, 3_840L)
        gate.startPlayback(head = 0)
        // 160 ms of audio is still in the track: no block arrives, the head is at 2560 of 3840.
        assertFalse("still playing, must keep waiting", gate.onIdle(head = 2_560))
        assertFalse(gate.buffering)
        // The track has played everything written: now re-buffer.
        assertTrue(gate.onIdle(head = 3_840))
        assertTrue(gate.buffering)
    }

    /** R4b: BPCM blocks of 160 ms arriving every 160 ms never look like an underrun while the head is keeping up. */
    @Test fun blocksEvery160msDoNotCauseAGapRebuffer() {
        val gate = VoicePlayoutGate()
        gate.onBlockWhileBuffering(0L, 2_560L)
        gate.onBlockWhileBuffering(0L, 1_280L)  // 3840 held: playback starts with these frames counted once
        gate.startPlayback(head = 0)
        var head = 0
        var rebuffers = 0
        for (i in 1..20) {
            // One block every 160 ms; the track plays 2560 frames in that time, so it never runs empty.
            head += 2_560
            if (gate.onIdle(head)) rebuffers++
            gate.onWritten(2_560L)
        }
        assertEquals(0, rebuffers)
    }

    /** R4b: the played head wraps at 2^32; the played count still follows. */
    @Test fun headWrapDoesNotFakeAnUnderrun() {
        val gate = VoicePlayoutGate()
        val start = Int.MAX_VALUE - 1_000
        gate.onBlockWhileBuffering(0L, 3_840L)
        gate.startPlayback(head = start)
        // Advance 2000 frames across the wrap: the head goes past Int.MAX_VALUE and becomes negative.
        val after = start + 2_000
        assertFalse("2000 of 3840 frames played across the wrap: still playing", gate.onIdle(head = after))
        assertTrue(gate.onIdle(head = start + 3_840))
    }

    /** P1: a block that arrives after everything written has played re-buffers; it is not written at once. */
    @Test fun blockAfterFullPlayoutRebuffersInsteadOfWriting() {
        val gate = VoicePlayoutGate()
        gate.onBlockWhileBuffering(0L, 3_840L)
        gate.startPlayback(head = 0)
        assertTrue("a block after full playout is held, not written", gate.onBlockWhilePlaying(head = 3_840, frames = block))
        assertTrue(gate.buffering)
        assertFalse("the first re-buffered block alone does not start playback", gate.onBlockWhileBuffering(50L, block))
    }

    /** P1: a block that arrives while written audio is still playing is written at once. */
    @Test fun blockWhileStillPlayingIsWrittenAtOnce() {
        val gate = VoicePlayoutGate()
        gate.onBlockWhileBuffering(0L, 3_840L)
        gate.startPlayback(head = 0)
        assertFalse(gate.onBlockWhilePlaying(head = 2_560, frames = block))
        assertFalse(gate.buffering)
    }
}
