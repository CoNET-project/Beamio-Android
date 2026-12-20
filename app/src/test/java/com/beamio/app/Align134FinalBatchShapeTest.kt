package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Final batch (12-19): Q1 rebuild after an encode failure, Q2 four media threads, Q3 start threshold after the state check. */
class Align134FinalBatchShapeTest {
    private fun media(): String = File("src/main/java/com/beamio/app/VoiceV4AndroidMedia.kt").readText()

    /** Q1: an encode failure discards the sender and asks nothing of it; slots are returned before anything else. */
    @Test
    fun encodeFailureDiscardsTheSenderAndReturnsSlotsFirst() {
        val text = media()
        val send = text.substringAfter("fun sendBv01Frame").substringBefore("fun close()")
        assertTrue(send.contains("bvEncode.submit {"))
        assertFalse("the camera thread takes no lock and encodes nothing", text.contains("@Synchronized fun sendBv01Frame"))
        assertTrue(text.contains("finish = { bvHold.finish() }"))
        assertFalse(text.contains("private var bvSender"))
        val worker = File("src/main/java/com/beamio/app/VoiceV4VideoEncodeWorker.kt").readText().substringAfter("finally {")
        assertTrue(worker.contains("if (!encoded) slot.discard()"))
        assertTrue(worker.indexOf("finish()") in 0 until worker.indexOf("slot.discard()"))
        assertTrue(worker.contains("else if (lost) frameLost.set(true)"))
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
