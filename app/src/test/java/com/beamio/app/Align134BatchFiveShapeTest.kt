package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-shape checks for the third batch (R1–R8, R5c). Red before the implementation commit; behaviour
 * tests for the new pure classes are in the implementation commit.
 */
class Align134BatchFiveShapeTest {
    private fun source(name: String): String = File("src/main/java/com/beamio/app/$name").readText()

    private fun body(text: String, start: String, end: String): String =
        text.substringAfter(start).substringBefore(end)

    /** R1: the sequence number and framing happen on the caller's thread; the send is the returned action. */
    @Test fun runtimeSplitsPrepareFromSend() {
        val rt = source("VoiceV4CallRuntime.kt")
        assertTrue(rt.contains("fun prepareMedia("))
        val send = body(rt, "override fun sendMedia(kind: Int, payload: ByteArray, nowMs: Long, captureMs: Long)", "/** Claim local terminal")
        assertTrue(send.contains("prepareMedia(kind, payload, captureMs)"))
    }

    /** R1: the audio pump takes its in-flight slot before the sequence number is taken. */
    @Test fun audioPumpTakesSlotBeforeSequence() {
        val media = source("VoiceV4AndroidMedia.kt")
        val pump = body(media, "private fun pumpAudio()", "private fun writeAllBlocking")
        assertTrue(pump.indexOf("submitOne(frame, audioSlots") < pump.indexOf("prepareMedia("))
    }

    /** R2: the BV01 frame is sent by the ordered flow (packets framed in order, then sent concurrently). */
    @Test fun bv01FrameUsesOrderedFlow() {
        val media = source("VoiceV4AndroidMedia.kt")
        assertTrue(media.contains("VoiceV4Uplink.sendFrame("))
        assertFalse(media.contains("sendVoiceV4WholeFrame(frame"))
        assertFalse(media.contains("bvSlots.release(4)"))
    }

    /** R3: capture reads 20 ms blocks and accumulates BPCM to 5120 bytes; silence clears the accumulator. */
    @Test fun captureReadsTwentyMsBlocks() {
        val media = source("VoiceV4AndroidMedia.kt")
        assertTrue(media.contains("CAPTURE_BLOCK_BYTES = 640"))
        assertTrue(media.contains("val pcm = ByteArray(CAPTURE_BLOCK_BYTES)"))
        assertFalse(media.contains("val pcm = ByteArray(PCM_BYTES)"))
    }

    /**
     * R4: the playout wait is paced by the played position of the track. Wiring only: the behaviour (silence on a dry
     * BPCM path, no re-buffer, Opus paced by the blocking write) is in VoiceV4PlayoutTest. The former VoicePlayoutGate
     * is no longer on the media path (AND219, B-W 2026-12-22).
     */
    @Test fun playoutUsesRemainingWaitAndPlayedPosition() {
        val media = source("VoiceV4AndroidMedia.kt")
        assertTrue(media.contains("playbackHeadPosition"))
        assertTrue(media.contains("VoiceV4PlayoutPacer("))
        assertFalse(media.contains("VoicePlayoutGate("))
    }

    /** R5c: BV01 accept, tick and release all run on one serial queue; the magic check is done before queuing. */
    @Test fun bv01ReceiveUsesSerialQueue() {
        val media = source("VoiceV4AndroidMedia.kt")
        assertTrue(media.contains("VoiceV4SerialQueue("))
        assertTrue(media.contains("bvRx.submit {"))
        assertTrue(media.contains("bvRx.close {"))
        val receive = body(media, "fun receive(kind: Int, payload: ByteArray, seq: Long, captureMs: Long = 0L)", "fun markControlSeq")
        assertFalse(receive.contains("when (bvReceiver.accept("))
    }

    /** R6: when the relay layer cannot be sealed, the frame ends before any entry is tried. */
    @Test fun sealFailureEndsBeforeEntryLoop() {
        val port = source("VoiceV4HttpPort.kt")
        val send = body(port, "override fun sendMedia(sid: String, relay: String, literal: ByteArray)", "/** Snapshot of the announced relay")
        assertTrue(send.contains("val innerText = runCatching"))
        assertTrue(send.contains("if (innerText == null) return VoiceV4RelayReply.Unknown"))
    }

    /** R7: the enumeration once-set is safe for concurrent access. */
    @Test fun enumOnceSetIsConcurrent() {
        val session = source("VoiceV4HostSession.kt")
        assertTrue(session.contains("ConcurrentHashMap.newKeySet<String>()"))
        assertFalse(session.contains("private val enumSeen = HashSet<String>()"))
    }
}
