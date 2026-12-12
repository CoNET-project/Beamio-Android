package com.beamio.app

import com.beamio.app.VoicePeerEndMatch.Observer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePeerEndMatchTest {
    private val x = "call-x" to "sess-x"
    private val y = "call-y" to "sess-y"
    private val caller = "0x" + "ab".repeat(20)
    private val other = "0x" + "cd".repeat(20)

    private fun observe(
        type: String = "voice_end_v1",
        peer: String = this.caller,
        signer: String = this.caller,
        live: Boolean = true,
        answered: Boolean = false,
    ): Observer = VoicePeerEndMatch.observerDecision(type, peer, signer, live, answered)

    @Test
    fun `peerDidEnd ends only the call named by the frame`() {
        // The on-screen call is another call: nothing on screen or current is ended.
        assertNull(VoicePeerEndMatch.endTarget(x, y, y, false))
        // A ringing call the frame names ends even when another call is on screen; the other call stays.
        assertEquals(x, VoicePeerEndMatch.endTarget(x, y, y, true))
        assertEquals(x, VoicePeerEndMatch.endTarget(x, null, null, true))
        // A backlog end for a call that is no longer current must not end the current call.
        assertNull(VoicePeerEndMatch.endTarget("call-old" to "sess-old", y, y, false))
        // The frame's call is on screen.
        assertEquals(x, VoicePeerEndMatch.endTarget(x, x, null, false))
        // The frame's call is the active call and nothing is on screen.
        assertEquals(x, VoicePeerEndMatch.endTarget(x, null, x, false))
        // Only one identifier in common is not the same call.
        assertNull(VoicePeerEndMatch.endTarget(x, "call-x" to "sess-other", null, false))
        assertNull(VoicePeerEndMatch.endTarget(x, "call-other" to "sess-x", null, false))
        // No current call at all: nothing to end.
        assertNull(VoicePeerEndMatch.endTarget(x, null, null, false))
        // A frame without both identifiers names no call.
        assertNull(VoicePeerEndMatch.pairOf("call-x", ""))
        assertNull(VoicePeerEndMatch.pairOf("", "sess-x"))
        assertEquals(x, VoicePeerEndMatch.pairOf(" call-x ", "sess-x"))
    }

    @Test
    fun `a verified caller end before answer is handed to the peer-end path`() {
        assertEquals(Observer.HANDOVER, observe())
    }

    @Test
    fun `the caller is compared case-insensitively`() {
        assertEquals(Observer.HANDOVER, observe(peer = "0x" + "AB".repeat(20), signer = caller))
    }

    @Test
    fun `an end signed by someone other than the caller is dropped while live`() {
        assertEquals(Observer.DROP, observe(signer = other))
    }

    @Test
    fun `an end signed by someone other than the caller is dropped when not live`() {
        assertEquals(Observer.DROP, observe(signer = other, live = false))
    }

    @Test
    fun `an end is dropped when the caller of a live call is not known`() {
        assertEquals(Observer.DROP, observe(peer = ""))
    }

    @Test
    fun `a caller end after the call was answered is handed over (relay handle lost)`() {
        assertEquals(Observer.HANDOVER, observe(answered = true))
    }

    @Test
    fun `an answered-call end signed by someone other than the caller is dropped`() {
        assertEquals(Observer.DROP, observe(signer = other, answered = true))
    }

    @Test
    fun `an answered-call end whose call is not this caller's call is dropped`() {
        assertEquals(Observer.DROP, observe(peer = "", answered = true))
    }

    @Test
    fun `an end for a call that is not live settles before the ring`() {
        assertEquals(Observer.SETTLE_BEFORE_RING, observe(live = false))
    }

    @Test
    fun `an end whose caller is not known is dropped before the ring as well`() {
        assertEquals(Observer.DROP, observe(peer = "", live = false))
        assertEquals(Observer.DROP, observe(peer = "", live = true))
    }

    @Test
    fun `an end signed by someone other than the caller does not settle a ring that has not started`() {
        assertEquals(Observer.DROP, observe(signer = other, live = false))
    }

    @Test
    fun `the end is applied with the screen identifiers when the screen shows the same session`() {
        // The screen shows (sid, sid) for a call the frame names as (callId, sid): the screen pair is used.
        val screen = "sid" to "sid"
        assertEquals(screen, VoicePeerEndMatch.endPair("callId" to "sid", screen))
        // A different session on screen is not the frame's call: the frame's own pair is used.
        assertEquals(x, VoicePeerEndMatch.endPair(x, "call-z" to "sess-z"))
        assertEquals(x, VoicePeerEndMatch.endPair(x, null))
    }

    @Test
    fun `a timeout control from the peer is not handed over`() {
        assertEquals(Observer.DROP, observe(type = "voice_call_timeout_v1"))
    }

    @Test
    fun `an end push does not hold back a call that was answered`() {
        assertFalse(VoicePeerEndMatch.endPushHolds(recorded = true, answered = true))
    }

    @Test
    fun `an end push holds a ring that has not been answered`() {
        assertTrue(VoicePeerEndMatch.endPushHolds(recorded = true, answered = false))
        assertFalse(VoicePeerEndMatch.endPushHolds(recorded = false, answered = false))
    }

    @Test
    fun `a caller's counterpart is the callee named by its own offer`() {
        assertEquals(other, VoicePeerEndMatch.counterpart(local = caller, from = caller, to = other))
    }

    @Test
    fun `a callee's counterpart is the caller of the offer`() {
        assertEquals(caller, VoicePeerEndMatch.counterpart(local = other, from = caller, to = other))
    }

    @Test
    fun `a device that is neither party of the offer has no counterpart`() {
        assertNull(VoicePeerEndMatch.counterpart(local = "0x" + "ee".repeat(20), from = caller, to = other))
    }

    @Test
    fun `the callee's end of an outgoing call is handed over to the caller`() {
        val peer = VoicePeerEndMatch.counterpart(local = caller, from = caller, to = other) ?: ""
        assertEquals(Observer.HANDOVER, observe(peer = peer, signer = other, answered = true))
    }

    @Test
    fun `a third party's end of an outgoing call is dropped`() {
        val peer = VoicePeerEndMatch.counterpart(local = caller, from = caller, to = other) ?: ""
        assertEquals(Observer.DROP, observe(peer = peer, signer = "0x" + "ee".repeat(20), answered = true))
    }
}
