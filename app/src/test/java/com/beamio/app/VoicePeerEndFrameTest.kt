package com.beamio.app

import network.conet.chat.VoiceV4PreconnectGuard
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The relay-loss end frame, as the peer receives it (built, serialised, parsed), checked by the SDK's own
 * pre-connect guard. The guard is the shape check the SDK admission applies before any delivery.
 */
class VoicePeerEndFrameTest {
    private val me = "0x" + "ab".repeat(20)
    private val peer = "0x" + "cd".repeat(20)
    private val callId = "1".repeat(32)
    private val sessionId = "2".repeat(32)
    private val createdAt = 1_765_000_000_000L
    private val nowMs = createdAt + 5_000L

    private fun wire(from: String = me, to: String = peer): JSONObject =
        JSONObject(VoicePeerEndFrame.build(from, to, callId, sessionId,
            VoicePeerEndFrame.expiresAtFor(nowMs), nowMs).toString())

    @Test fun `the frame passes the SDK pre-connect guard as the peer receives it`() {
        assertTrue(VoiceV4PreconnectGuard.valid(wire(), me, peer, nowMs))
    }

    @Test fun `the frame has exactly the nine pre-connect cancel keys with proto 4`() {
        val frame = wire()
        assertEquals(setOf("type", "proto", "callId", "sessionId", "from", "to", "createdAt", "expiresAt", "timestamp"),
            frame.keys().asSequence().toSet())
        assertEquals(4, frame.getInt("proto"))
        assertEquals("voice_end_v1", frame.getString("type"))
    }

    @Test fun `expiresAt is the signal lifetime after the frame's own createdAt, not the offer's expiry`() {
        val frame = wire()
        assertEquals(BeamioNativeVoiceSignaling.VOICE_SIGNAL_LIFETIME_MS,
            frame.getLong("expiresAt") - frame.getLong("createdAt"))
        assertEquals(nowMs + BeamioNativeVoiceSignaling.VOICE_SIGNAL_LIFETIME_MS, frame.getLong("expiresAt"))
    }

    @Test fun `a frame sent 20 minutes after the offer keeps the full signal lifetime and passes the guard`() {
        // The offer is 15 minutes old at this point, so an offer-expiry frame would already be dead.
        val lateCreated = createdAt + 20L * 60L * 1000L
        val frame = JSONObject(VoicePeerEndFrame.build(me, peer, callId, sessionId,
            VoicePeerEndFrame.expiresAtFor(lateCreated), lateCreated).toString())
        assertEquals(BeamioNativeVoiceSignaling.VOICE_SIGNAL_LIFETIME_MS,
            frame.getLong("expiresAt") - frame.getLong("createdAt"))
        assertTrue(VoiceV4PreconnectGuard.valid(frame, me, peer, lateCreated + 60_000L))
    }

    @Test fun `addresses are sent lower-case so the guard can read them`() {
        val frame = wire(from = "0x" + "AB".repeat(20), to = "0x" + "CD".repeat(20))
        assertEquals(me, frame.getString("from"))
        assertEquals(peer, frame.getString("to"))
        assertTrue(VoiceV4PreconnectGuard.valid(frame, me, peer, nowMs))
    }

    @Test fun `the guard refuses the frame after its expiresAt`() {
        val expires = wire().getLong("expiresAt")
        assertFalse(VoiceV4PreconnectGuard.valid(wire(), me, peer, expires + 1))
    }

    @Test fun `the guard refuses the frame when it is not addressed to this device`() {
        assertFalse(VoiceV4PreconnectGuard.valid(wire(), me, me, nowMs))
    }
}
