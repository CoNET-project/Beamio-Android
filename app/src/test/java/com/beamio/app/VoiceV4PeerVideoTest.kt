package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** H44: the peer's camera on the in-call screen. Same cases as the iOS side of the same order. */
class VoiceV4PeerVideoTest {
    /** What the screen was told, in order: "on", "off", "clear" or the picture's name. */
    private class Screen {
        val log = ArrayList<String>()
        val video = VoiceV4PeerVideo<String>(
            onState = { log += if (it) "on" else "off" },
            onPicture = { log += it ?: "clear" },
        )
        fun packet(name: String, sentAt: Long): Boolean = video.admit(sentAt) && video.show(name, sentAt)
    }

    @Test fun offClearsTheScreenAtOnce() {
        val s = Screen()
        assertTrue(s.packet("a", 1_000))
        assertTrue(s.video.control(enable = false, at = 2_000))
        assertEquals(listOf("a", "off", "clear"), s.log)
    }

    @Test fun lateFrameAfterOffNeverComesBack() {
        val s = Screen()
        s.video.control(enable = false, at = 2_000)
        assertFalse(s.packet("late", 1_900))
        assertFalse(s.packet("same-instant", 2_000))
        assertEquals(listOf("off", "clear"), s.log)
    }

    /** A packet admitted before the "off" is asked again when its queued work runs, and its picture is refused. */
    @Test fun queuedDecodeAndLateDecoderOutputAreDroppedAfterOff() {
        val s = Screen()
        assertTrue(s.video.admit(1_800))
        s.video.control(enable = false, at = 2_000)
        assertFalse(s.video.wanted(1_800))
        assertFalse(s.video.show("decoded-late", 1_800))
        assertFalse(s.video.show("decoder-without-time"))
        assertEquals(listOf("off", "clear"), s.log)
    }

    /** Admitted, then the camera goes off, then the decode finishes: a time after the "off" does not get it shown. */
    @Test fun nothingIsShownWhileOff() {
        val s = Screen()
        assertTrue(s.video.admit(2_500))
        s.video.control(enable = false, at = 2_000)
        assertFalse(s.video.show("stray", 2_500))
        assertEquals(listOf("off", "clear"), s.log)
    }

    @Test fun onAgainRestoresThePictureAndKeepsOldFramesOut() {
        val s = Screen()
        s.video.control(enable = false, at = 2_000)
        s.video.control(enable = true, at = 3_000)
        assertTrue(s.packet("new", 3_100))
        assertTrue(s.video.show("decoder-without-time"))
        assertFalse(s.packet("old", 1_990))
        assertEquals(listOf("off", "clear", "on", "new", "decoder-without-time"), s.log)
    }

    @Test fun repeatedOffOfTheEarlierPeriodDoesNotCloseTheReopenedCamera() {
        val s = Screen()
        s.video.control(enable = false, at = 2_000)
        s.video.control(enable = true, at = 3_000)
        s.packet("new", 3_100)
        assertFalse(s.video.control(enable = false, at = 2_000))
        assertTrue(s.packet("newer", 3_200))
        assertEquals(listOf("off", "clear", "on", "new", "newer"), s.log)
    }

    /** The "on" control was lost: the first later frame shows again, and a repeat of the old "off" leaves it up. */
    @Test fun lostOnControlThenOldRepeatKeepsTheNewPicture() {
        val s = Screen()
        s.video.control(enable = false, at = 2_000)
        assertTrue(s.packet("new", 3_100))
        assertFalse(s.video.control(enable = false, at = 2_000))
        assertEquals(listOf("off", "clear", "new"), s.log)
    }

    @Test fun aRepeatWhileStillOffStaysOff() {
        val s = Screen()
        s.video.control(enable = false, at = 2_000)
        assertTrue(s.video.control(enable = false, at = 2_000))
        assertFalse(s.packet("late", 1_900))
    }

    /** One instance per call: the next call starts clean, and the closed one posts nothing more. */
    @Test fun nothingCarriesIntoTheNextCall() {
        val first = Screen()
        first.video.control(enable = false, at = 9_000)
        first.video.close()
        assertFalse(first.packet("after-close", 9_500))
        assertFalse(first.video.control(enable = true, at = 9_600))
        assertEquals(listOf("off", "clear"), first.log)
        val next = Screen()
        assertTrue(next.packet("next-call", 100))
        assertEquals(listOf("next-call"), next.log)
    }
}
