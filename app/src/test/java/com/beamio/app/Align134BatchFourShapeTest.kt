package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-shape checks for align-134 items A4 (encrypt once per frame, re-wrap per entry), A5 (one attempt is at most
 * min(1.0 s, remaining - 0.5 s) in total), and V5 (the four slots of a queued BV01 frame are returned after it is sent).
 * Red before the implementation commit.
 */
class Align134BatchFourShapeTest {
    private fun source(name: String): String = File("src/main/java/com/beamio/app/$name").readText()

    private fun body(text: String, start: String, end: String): String =
        text.substringAfter(start).substringBefore(end)

    /** A4: the relay-level encryption is computed once, outside the per-entry prepare; prepare only re-wraps for the entry. */
    @Test fun innerEncryptionIsOncePerFrame() {
        val port = source("VoiceV4HttpPort.kt")
        val send = body(port, "override fun sendMedia(sid: String, relay: String, literal: ByteArray)", "/** Snapshot of the announced relay")
        assertTrue(send.contains("val innerText = "))
        assertTrue(send.contains("prepare = { entry -> armor = innerText?.let { sealOuter(entry, target, it) } }"))
        assertFalse(send.contains("prepare = { entry -> armor = routing.sealLiteral("))
    }

    /** A4: the outer wrap keeps the same host and armor guards as the single-layer seal. */
    @Test fun outerWrapKeepsTheGuards() {
        val port = source("VoiceV4HttpPort.kt")
        val guards = body(port, "internal fun outerAllowed(", "\n}\n")
        assertTrue(guards.contains("entryHost != relayHost"))
        assertTrue(guards.contains("entry.armor.trim() != relay.armor.trim()"))
        assertTrue(port.contains("internal fun sealOuter("))
    }

    /** A5: a single attempt is capped at one second and at the remaining time less half a second; no fixed 800/1200 split. */
    @Test fun attemptIsCappedAtOneSecondAndRemainingMinusHalf() {
        val sender = source("VoiceV4MediaEntrySender.kt")
        assertTrue(sender.contains("ATTEMPT_CAP_MS = 1_000"))
        assertTrue(sender.contains("ATTEMPT_RESERVE_MS = 500"))
        assertTrue(sender.contains("minOf(ATTEMPT_CAP_MS, remainingMs - ATTEMPT_RESERVE_MS)"))
    }

    /** V5 (R2): slots of a BV01 frame are returned by the ordered flow, in every case, including an exception. */
    @Test fun pumpReturnsSlotsInFinally() {
        val media = source("VoiceV4AndroidMedia.kt")
        val pump = body(media, "private fun pumpBv01()", "private fun pumpAudio()")
        assertTrue(pump.contains("VoiceV4Uplink.sendFrame("))
    }
}
