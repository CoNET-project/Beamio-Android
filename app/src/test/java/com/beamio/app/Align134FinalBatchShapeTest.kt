package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Final batch (12-19): Q1 rebuild after an encode failure, Q2 four media threads, Q3 start threshold after the state check. */
class Align134FinalBatchShapeTest {
    private fun media(): String = File("src/main/java/com/beamio/app/VoiceV4AndroidMedia.kt").readText()

    /** Q1: an encode failure discards the sender and skips the keyframe request; slots are returned before anything else. */
    @Test
    fun encodeFailureDiscardsTheSenderAndReturnsSlotsFirst() {
        val text = media()
        val send = text.substringAfter("@Synchronized fun sendBv01Frame").substringBefore("fun close()")
        assertTrue(send.contains("bvSenderSlot.get()"))
        assertTrue(send.indexOf("bvHold.finish()") < send.indexOf("bvSenderSlot.discard()"))
        assertTrue(send.contains("if (failed) bvSenderSlot.discard()"))
        assertTrue(send.contains("else if (keyframe) sender?.requestKeyframe("))
        assertFalse(text.contains("private var bvSender"))
    }

    /** Q2: BJPG and control frames share a four-thread pool; each kind keeps two slots. */
    @Test
    fun mediaPoolHasFourThreads() {
        val text = media()
        val i = text.indexOf("\"voice-v4-tx-media\"")
        assertTrue(i > 0)
        val j = text.lastIndexOf("newFixedThreadPool(", i)
        assertTrue(text.substring(j).startsWith("newFixedThreadPool(4)"))
    }

    /** Q3: the start threshold is set after the state check, inside runCatching, and before the track is published. */
    @Test
    fun startThresholdIsGuardedAfterTheStateCheck() {
        val text = media()
        val threshold = text.indexOf("runCatching { player.setStartThresholdInFrames(1) }")
        assertTrue(threshold > 0)
        assertTrue(threshold > text.indexOf("player.state != AudioTrack.STATE_INITIALIZED"))
        assertTrue(threshold < text.indexOf("track = player"))
    }

    /** Q3 tidy: no orphan comments left from the removed fields and constants. */
    @Test
    fun orphanCommentsAreGone() {
        val text = media()
        assertFalse(text.contains("packets held for the current encode"))
        assertFalse(text.contains("A3: at most eight audio frames"))
        assertFalse(text.contains("A7: playout waits for 240 ms of audio"))
    }
}
