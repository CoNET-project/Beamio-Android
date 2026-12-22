package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-shape supplements for the fourth batch (P1–P5, d). Behaviour is in VoicePlayoutGateTest, VoiceV4RxGuardTest,
 * VoiceV4UplinkPumpTest and VoiceV4VideoHoldTest; these only guard the wiring.
 */
class Align134BatchFourthShapeTest {
    private fun media(): String = File("src/main/java/com/beamio/app/VoiceV4AndroidMedia.kt").readText()

    /** P2: API 31 and above start at one frame, so the first write sounds without filling the buffer. */
    @Test
    fun startThresholdIsOneFrameOnApi31AndAbove() {
        val text = media()
        assertTrue(text.contains("Build.VERSION.SDK_INT >= 31"))
        assertTrue(text.contains("setStartThresholdInFrames(1)"))
    }

    /**
     * P1: a block that arrives while playing reaches the track through the backlog and the pacer, not through the old
     * gate. Wiring only; the write order (queued BPCM first) is checked in VoiceV4PlayoutTest.queuedBpcmIsWrittenFirst.
     */
    @Test
    fun playingBlocksPassTheBacklogAndPacerBeforeWrite() {
        val text = media()
        assertTrue(text.contains("VoiceV4PlayoutBacklog("))
        assertTrue(text.contains("VoiceV4PlayoutPacer("))
        assertFalse(text.contains("gate.onBlockWhilePlaying("))
    }

    /** d: the unused prebuffer constants are gone; the gate owns the hold rules. */
    @Test
    fun prebufferConstantsAreRemoved() {
        val text = media()
        assertFalse(text.contains("PREBUFFER_BYTES"))
        assertFalse(text.contains("PREBUFFER_MAX_WAIT_MS"))
    }

    /** P3: the receive worker and onPicture both check the guard; close sets it before the release is queued. */
    @Test
    fun rxWorkerChecksTheGuardAndCloseSetsItFirst() {
        val text = media()
        assertTrue(text.contains("rxGuard.run {"))
        assertTrue(text.contains("rxGuard.picture("))
        assertTrue(text.indexOf("rxGuard.close()") < text.indexOf("bvRx.close {"))
    }

    /** P4: control frames use the waiting pump; BJPG uses the dropping submit; both share one bounded pool with two slots each. */
    @Test
    fun controlAndVideoUplinkUseOrderedSlots() {
        val text = media()
        assertTrue(text.contains("VoiceV4Uplink.pumpWaiting(outgoingCaps"))
        assertTrue(text.contains("VoiceV4Uplink.submitOne(packet, videoSlots, mediaSendPool)"))
        assertTrue(text.contains("capsSlots = VoiceV4SlotLedger(2)"))
        assertTrue(text.contains("videoSlots = VoiceV4SlotLedger(2)"))
        assertTrue(text.contains("mediaSendPool.shutdownNow()"))
    }

    /** P5: the BV01 reservation lives in VoiceV4VideoHold, not in loose fields. */
    @Test
    fun bv01ReservationUsesTheHoldClass() {
        val text = media()
        assertTrue(text.contains("VoiceV4VideoHold("))
        assertFalse(text.contains("bvEncoded("))
        assertFalse(text.contains("private var bvHeld"))
    }
}
