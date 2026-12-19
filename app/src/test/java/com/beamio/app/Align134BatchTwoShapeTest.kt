package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-shape checks for the align-to-iOS-134 batch two in the V4 media path (plan items A1, A3 audio, A6, A7, A8, V5).
 * Each check names the text it needs; before the change that text is missing, so the check is red on the base commit.
 */
class Align134BatchTwoShapeTest {
    private val media = File("src/main/java/com/beamio/app/VoiceV4AndroidMedia.kt").readText()

    /** A1: the three speech effects are attached to the new call's recorder and their results are enumerated. */
    @Test
    fun recorderAttachesEchoNoiseAndGainEffects() {
        assertTrue(media.contains("AcousticEchoCanceler.create("))
        assertTrue(media.contains("NoiseSuppressor.create("))
        assertTrue(media.contains("AutomaticGainControl.create("))
        assertTrue(media.contains("voiceV4 enum mediaEffect aec="))
        assertTrue(media.contains("voiceV4 enum mediaEffect ns="))
        assertTrue(media.contains("voiceV4 enum mediaEffect agc="))
    }

    /** A3: audio has at most 8 frames in flight on a bounded pool; a frame that finds no permit is dropped. */
    @Test
    fun audioUplinkHasEightInFlightOnBoundedPool() {
        assertTrue(media.contains("VoiceV4SlotLedger(8)"))
        assertTrue(media.contains("Executors.newFixedThreadPool(8"))
        assertTrue(media.contains("VoiceV4Uplink.submitOne(frame, audioSlots"))
    }

    /** A6: BPCM packets are 160 ms (5120 bytes); the muted heartbeat is the iOS 648-byte shape (8 header + 640 zero bytes). */
    @Test
    fun bpcmPacketsAreOneHundredSixtyMilliseconds() {
        assertTrue(media.contains("RATE * 2 * 160 / 1_000"))
        assertTrue(media.contains("ByteArray(640)"))
        assertFalse(media.contains("ByteArray(320)"))
    }

    /** A7: playout pre-buffers 240 ms, waits at most 160 ms, and writes every byte in blocking mode (no dropped tail). */
    @Test
    fun playoutPrebuffersAndWritesWithoutDroppingTail() {
        // Moved to VoicePlayoutGate (fourth batch, 12-19): 240 ms = 3840 frames, 160 ms window.
        val gate = File("src/main/java/com/beamio/app/VoicePlayoutGate.kt").readText()
        assertTrue(gate.contains("prefillFrames: Long = 3_840L"))
        assertTrue(gate.contains("maxWaitMs: Long = 160L"))
        assertTrue(media.contains("AudioTrack.WRITE_BLOCKING"))
        assertFalse(media.contains("AudioTrack.WRITE_NON_BLOCKING"))
    }

    /** A8: capture and playout run at audio priority, uplink threads above normal. */
    @Test
    fun threadPrioritiesFollowIos() {
        assertTrue(media.contains("Process.THREAD_PRIORITY_AUDIO"))
        assertTrue(media.contains("Process.THREAD_PRIORITY_MORE_FAVORABLE"))
    }

    /** V5: a BV01 frame reserves 4 slots before encoding, skips the frame when they are not free, and never calls reportBacklog. */
    @Test
    fun bv01FrameReservesFourSlotsBeforeEncoding() {
        // P5: the four-slot reservation moved to VoiceV4VideoHold (12-19 fourth batch).
        assertTrue(media.contains("bvHold.reserve()"))
        assertTrue(File("src/main/java/com/beamio/app/VoiceV4VideoHold.kt").readText().contains("slots.take(total)"))
        assertFalse(media.contains("reportBacklog()"))
    }
}
