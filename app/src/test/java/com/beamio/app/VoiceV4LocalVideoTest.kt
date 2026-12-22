package com.beamio.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** H44: this side's camera controls, their repeats and the video packet times. */
class VoiceV4LocalVideoTest {
    private class Side(var now: Long = 10_000L) {
        val sent = ArrayList<Pair<Boolean, Long>>()
        val pending = ArrayList<Pair<Long, () -> Unit>>()
        val video = VoiceV4LocalVideo(
            clockMs = { now },
            later = { delay, action -> pending += delay to action },
            send = { enable, at -> sent += enable to at },
        )
        fun runPending() {
            val due = ArrayList(pending)
            pending.clear()
            due.forEach { it.second() }
        }
    }

    @Test fun offIsSentAtOnceAndRepeatedWithTheSameTime() {
        val s = Side()
        s.video.off()
        assertEquals(listOf(false to 10_000L), s.sent)
        assertEquals(BeamioPeerVideoGate.OFF_REPEAT_MS.filter { it > 0 }, s.pending.map { it.first })
        s.now = 14_000L
        s.runPending()
        assertEquals(List(3) { false to 10_000L }, s.sent)
    }

    @Test fun onAgainCancelsThePendingRepeats() {
        val s = Side()
        s.video.off()
        s.now = 10_200L
        s.video.on()
        s.runPending()
        assertEquals(listOf(false to 10_000L, true to 10_200L), s.sent)
    }

    @Test fun aSecondOffKeepsOnlyItsOwnRepeats() {
        val s = Side()
        s.video.off()
        s.now = 10_100L
        s.video.on()
        s.now = 10_300L
        s.video.off()
        s.sent.clear()
        s.runPending()
        assertEquals(List(2) { false to 10_300L }, s.sent)
    }

    /** Hang-up and the move to the next call close the instance with the media object. */
    @Test fun closeCancelsThePendingRepeats() {
        val s = Side()
        s.video.off()
        s.sent.clear()
        s.video.close()
        s.runPending()
        s.video.on()
        s.video.off()
        assertEquals(emptyList<Pair<Boolean, Long>>(), s.sent)
        assertNull(s.video.frame { it })
    }

    /**
     * Runs [call] on another thread while a packet thread is parked inside [VoiceV4LocalVideo.frame], as it can be while
     * it waits for the call runtime. Latches only; every wait is bounded, and a call that waits fails here.
     */
    private fun returnsWhileFraming(s: Side, what: String, call: () -> Unit) {
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val framing = thread(isDaemon = true) {
            s.video.frame { inside.countDown(); release.await(10, TimeUnit.SECONDS) }
        }
        var calling: Thread? = null
        try {
            assertTrue("frame action never ran", inside.await(5, TimeUnit.SECONDS))
            calling = thread(isDaemon = true) { call(); returned.countDown() }
            assertTrue("$what waited for the frame in progress", returned.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            framing.join(5_000)
            calling?.join(5_000)
        }
    }

    /** The close runs on the main thread under the call host's lock: it must not wait for a packet thread. */
    @Test fun closeReturnsWhileAPacketIsBeingFramed() {
        val s = Side()
        returnsWhileFraming(s, "close()") { s.video.close() }
        s.video.on()
        s.video.off()
        s.runPending()
        assertNull(s.video.frame { it })
        assertEquals(emptyList<Pair<Boolean, Long>>(), s.sent)
    }

    @Test fun theCameraThreadCheckDoesNotWaitForAPacket() {
        val s = Side()
        var off: Boolean? = null
        returnsWhileFraming(s, "isOff()") { off = s.video.isOff() }
        assertEquals(false, off)
    }

    @Test fun noVideoPacketIsFramedWhileOff() {
        val s = Side()
        assertNotNull(s.video.frame { it })
        s.video.off()
        assertTrue(s.video.isOff())
        assertNull(s.video.frame { it })
        s.video.on()
        assertFalse(s.video.isOff())
        assertNotNull(s.video.frame { it })
    }

    /** Same millisecond, or a wall clock that steps back: the order off < on < frames still holds. */
    @Test fun timesStayOrderedWhenTheClockDoesNot() {
        val s = Side()
        val before = s.video.frame { it }!!
        s.now = 9_000L
        s.video.off()
        val off = s.sent.last().second
        assertTrue(before <= off)
        s.video.on()
        val on = s.sent.last().second
        assertTrue(on > off)
        assertTrue(s.video.frame { it }!! > off)
    }

    /** Sender and receiver together: what left before the "off" stays out, what leaves after "on" is shown. */
    @Test fun peerSeesNoLateFrameAndSeesTheCameraReturn() {
        val s = Side()
        val shown = ArrayList<String?>()
        val peer = VoiceV4PeerVideo<String>(onState = {}, onPicture = { shown += it })
        val queued = s.video.frame { it }!!
        s.video.off()
        s.sent.forEach { (enable, at) -> peer.control(enable, at) }
        assertFalse(peer.admit(queued))
        s.sent.clear()
        s.video.on()
        s.sent.forEach { (enable, at) -> peer.control(enable, at) }
        val fresh = s.video.frame { it }!!
        assertTrue(peer.admit(fresh))
        assertTrue(peer.show("fresh", fresh))
        peer.control(false, 10_000L)
        assertEquals(listOf(null, "fresh"), shown)
    }
}
