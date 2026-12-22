package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Playout pacing (VoiceV4Playout.kt): BPCM first, Opus paced by the blocking write, short silence on a dry path,
 * writer fast, slow, failing and stopped, and a bounded backlog that counts what it drops.
 */
class VoiceV4PlayoutTest {
    /** A fake track: [take] decides how many bytes each write takes; [head] is the playback head in frames. */
    private class FakeTrack(private val take: (Int) -> Int = { it }) : VoiceV4PlayoutTrack {
        var head: Int = 0
        var bytesWritten: Long = 0L
        var writes: Int = 0
        override fun write(bytes: ByteArray, offset: Int, length: Int): Int {
            writes++
            val n = take(length)
            if (n > 0) bytesWritten += n
            return n
        }
        override fun headFrames(): Int = head
    }

    private fun pacer(
        backlog: VoiceV4PlayoutBacklog,
        opus: Boolean = false,
        pull: () -> ByteArray? = { null },
        closed: () -> Boolean = { false },
    ) = VoiceV4PlayoutPacer(backlog, { opus }, pull, closed)

    /** 200 ms of 16 kHz mono PCM16 is 6400 bytes; 1 ms is 32 bytes. */
    private fun ms(n: Int) = ByteArray(n * 32) { 1 }

    @Test
    fun queuedBpcmIsWrittenFirst() {
        val backlog = VoiceV4PlayoutBacklog()
        val p = pacer(backlog, opus = true, pull = { ByteArray(1920) })
        val track = FakeTrack()
        p.attach(track)
        backlog.offer(ms(10))
        assertEquals(VoiceV4PlayoutStep.BACKLOG, p.step(0L))
        assertEquals(320L, track.bytesWritten)
    }

    @Test
    fun opusBlockIsPacedByTheWrite() {
        val p = pacer(VoiceV4PlayoutBacklog(), opus = true, pull = { ByteArray(1920) })
        val track = FakeTrack()
        p.attach(track)
        repeat(5) { assertEquals(VoiceV4PlayoutStep.OPUS, p.step(it * 60L)) }
        assertEquals(5L * 1920L, track.bytesWritten)
    }

    @Test
    fun slowWriterIsCompletedInPieces() {
        val p = pacer(VoiceV4PlayoutBacklog(), opus = true, pull = { ByteArray(1920) })
        val track = FakeTrack(take = { minOf(it, 100) })
        p.attach(track)
        assertEquals(VoiceV4PlayoutStep.OPUS, p.step(0L))
        assertEquals(1920L, track.bytesWritten)
        assertEquals(20, track.writes)
    }

    @Test
    fun fastWriterTakesEveryBlockWhole() {
        val p = pacer(VoiceV4PlayoutBacklog(), opus = true, pull = { ByteArray(1920) })
        val track = FakeTrack()
        p.attach(track)
        assertEquals(VoiceV4PlayoutStep.OPUS, p.step(0L))
        assertEquals(1, track.writes)
    }

    @Test
    fun negativeWriteReportsErrorAndRecoversOnANewTrack() {
        val p = pacer(VoiceV4PlayoutBacklog(), opus = true, pull = { ByteArray(1920) })
        p.attach(FakeTrack(take = { -5 }))
        assertEquals(VoiceV4PlayoutStep.ERROR, p.step(0L))
        assertEquals(-5, p.lastError)
        val fresh = FakeTrack()
        p.attach(fresh)
        assertEquals(VoiceV4PlayoutStep.OPUS, p.step(100L))
        assertEquals(1920L, fresh.bytesWritten)
    }

    @Test
    fun zeroWriteIsAnError() {
        val p = pacer(VoiceV4PlayoutBacklog(), opus = true, pull = { ByteArray(1920) })
        p.attach(FakeTrack(take = { 0 }))
        assertEquals(VoiceV4PlayoutStep.ERROR, p.step(0L))
        assertEquals(0, p.lastError)
    }

    @Test
    fun stoppedPacerWritesNothing() {
        val track = FakeTrack()
        val p = pacer(VoiceV4PlayoutBacklog(), opus = true, pull = { ByteArray(1920) }, closed = { true })
        p.attach(track)
        assertEquals(VoiceV4PlayoutStep.IDLE, p.step(0L))
        assertEquals(0, track.writes)
    }

    @Test
    fun dryBpcmPathWritesSilenceWithoutStoppingAndResumesAtOnce() {
        val backlog = VoiceV4PlayoutBacklog()
        val p = pacer(backlog)
        val track = FakeTrack()
        p.attach(track)
        backlog.offer(ms(200)) // 3200 frames
        assertEquals(VoiceV4PlayoutStep.BACKLOG, p.step(0L))
        // The track has played all of it and nothing else is queued: silence keeps it running.
        track.head = 3_200
        assertEquals(VoiceV4PlayoutStep.SILENCE, p.step(10L))
        assertEquals(1, p.underrunCount)
        // Further dry steps are one run of silence, so the underrun is counted once.
        repeat(2) { assertEquals(VoiceV4PlayoutStep.SILENCE, p.step(20L + it * 10L)) }
        assertEquals(1, p.underrunCount)
        // New data plays at once: nothing is held back to re-buffer.
        backlog.offer(ms(200))
        assertEquals(VoiceV4PlayoutStep.BACKLOG, p.step(60L))
    }

    @Test
    fun wellFedTrackWaitsInsteadOfWritingSilence() {
        val backlog = VoiceV4PlayoutBacklog()
        val p = pacer(backlog)
        val track = FakeTrack()
        p.attach(track)
        backlog.offer(ByteArray(1920))
        assertEquals(VoiceV4PlayoutStep.BACKLOG, p.step(0L))
        // 60 ms written and not played: not below the low-water mark yet, so the step waits.
        assertEquals(VoiceV4PlayoutStep.IDLE, p.step(10L))
    }

    @Test
    fun headCounterWrapIsForwardPlayback() {
        val backlog = VoiceV4PlayoutBacklog()
        val p = pacer(backlog)
        val track = FakeTrack()
        track.head = Int.MAX_VALUE
        p.attach(track)
        backlog.offer(ByteArray(1920))
        assertEquals(VoiceV4PlayoutStep.BACKLOG, p.step(0L))
        assertEquals(VoiceV4PlayoutStep.IDLE, p.step(10L))
        // The 32-bit head wraps: five more frames played, so the unplayed audio falls below the low-water mark.
        track.head = Int.MIN_VALUE + 4
        assertEquals(VoiceV4PlayoutStep.SILENCE, p.step(20L))
    }

    @Test
    fun backlogDropsTheOldestBeyondItsBound() {
        val backlog = VoiceV4PlayoutBacklog()
        for (i in 0 until 15) backlog.offer(ByteArray(3200) { i.toByte() }) // 100 ms each, 1500 ms in all
        assertEquals(3, backlog.evictedCount)
        assertEquals(1200, backlog.queuedMs)
        assertEquals(3.toByte(), backlog.poll(0L)!![0])
    }

    @Test
    fun sustainedBacklogAboveTargetShrinksOncePerSecond() {
        val backlog = VoiceV4PlayoutBacklog()
        repeat(4) { backlog.offer(ms(200)) } // 800 ms, above the 480 ms target
        backlog.poll(0L)
        assertEquals(0, backlog.evictedCount)
        backlog.poll(1_000L)
        assertEquals(1, backlog.evictedCount)
        backlog.poll(1_500L)
        assertEquals(1, backlog.evictedCount)
    }

    @Test(timeout = 2_000)
    fun closeWakesAWaiterAndRefusesLaterOffers() {
        val backlog = VoiceV4PlayoutBacklog()
        backlog.close()
        backlog.offer(ms(200))
        assertEquals(0, backlog.queuedMs)
        backlog.awaitData(10_000L)
        assertNull(backlog.poll(0L))
        assertTrue(backlog.queuedMs == 0)
    }
}
