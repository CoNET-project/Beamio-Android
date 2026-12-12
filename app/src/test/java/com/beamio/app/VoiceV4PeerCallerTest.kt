package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The caller of a held cold offer is read only for the exact identifier pair of a verified offer. */
class VoiceV4PeerCallerTest {
    private val caller = "0x" + "ab".repeat(20)

    private fun slotWith(callId: String, sessionId: String): VoiceV4ColdOfferSlot {
        val offer = JSONObject().put("callId", callId).put("sessionId", sessionId).put("from", caller)
        val slot = VoiceV4ColdOfferSlot()
        assertTrue(slot.offer(VoiceV4ColdOfferSlot.body(offer, "0x" + "cd".repeat(20)), 10_000L) { true })
        return slot
    }

    @Test
    fun `the held offer names its caller for the exact pair`() {
        val slot = slotWith("c1", "s1")
        assertEquals(caller, slot.peerFor("c1", "s1"))
    }

    @Test
    fun `a partial or swapped pair names no caller`() {
        val slot = slotWith("c1", "s1")
        assertNull(slot.peerFor("c1", "other"))
        assertNull(slot.peerFor("other", "s1"))
        assertNull(slot.peerFor("s1", "c1"))
        assertNull(slot.peerFor("s1", "s1"))
    }

    @Test
    fun `nothing is named once the offer is cleared`() {
        val slot = slotWith("c1", "s1")
        assertTrue(slot.clear("c1", "s1"))
        assertNull(slot.peerFor("c1", "s1"))
    }

    @Test
    fun `an empty pending slot names no caller`() {
        assertNull(VoiceV4ColdOfferSlot().peerFor("c1", "s1"))
    }
}
