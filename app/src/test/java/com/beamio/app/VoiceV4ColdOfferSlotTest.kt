package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceV4ColdOfferSlotTest {
    private val account = "0x" + "a".repeat(40)
    private val otherAccount = "0x" + "b".repeat(40)
    private val callId = "1".repeat(32)
    private val sessionId = "2".repeat(32)
    private val deadline = 60_000L

    @Test fun duplicateSystemAnswerCannotConsumeTheColdOfferAgain() {
        val slot = pendingOffer()
        assertEquals(VoiceV4ColdOfferSlot.Answer.ACCEPTED, slot.answer(callId, sessionId, account, deadline - 2, ended = false))
        assertEquals(VoiceV4ColdOfferSlot.Answer.DUPLICATE, slot.answer(sessionId, sessionId, account, deadline - 1, ended = false))
        assertTrue(slot.snapshot(account, deadline - 1)?.second == true)
        assertFalse(slot.canRing(callId, sessionId, account, deadline - 1))
    }

    @Test fun accountSwitchRejectsQueuedRingAndSystemAnswer() {
        val slot = pendingOffer()
        assertTrue(slot.canRing(callId, sessionId, account, deadline - 1))
        assertFalse(slot.canRing(callId, sessionId, otherAccount, deadline - 1))
        assertFalse(slot.canRing(callId, sessionId, null, deadline - 1))
        assertEquals(VoiceV4ColdOfferSlot.Answer.STALE, slot.answer(callId, sessionId, otherAccount, deadline - 1, ended = false))
        assertNull(slot.snapshot(otherAccount, deadline - 1))
        assertEquals(false, slot.snapshot(account, deadline - 1)?.second)
    }

    @Test fun mismatchedExpiredAndTerminatedPairsCannotAnswer() {
        val slot = pendingOffer()
        val differentSession = "3".repeat(32)
        assertEquals(VoiceV4ColdOfferSlot.Answer.NOT_PENDING,
            slot.answer(callId, differentSession, account, deadline - 1, ended = false))
        assertEquals(VoiceV4ColdOfferSlot.Answer.STALE, slot.answer(callId, sessionId, account, deadline, ended = false))
        assertEquals(VoiceV4ColdOfferSlot.Answer.STALE, slot.answer(callId, sessionId, account, deadline - 1, ended = true))
        assertTrue(slot.clear(callId, sessionId))
        assertFalse(slot.clear(sessionId, sessionId))
        assertEquals(VoiceV4ColdOfferSlot.Answer.NOT_PENDING,
            slot.answer(callId, sessionId, account, deadline - 1, ended = false))
    }

    private fun pendingOffer(): VoiceV4ColdOfferSlot = VoiceV4ColdOfferSlot().apply {
        val body = JSONObject().put("callId", callId).put("sessionId", sessionId).put("to", account)
        assertTrue(offer(body, deadline) { true })
    }
}
