package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceV4AnswerIntentTest {
    @Test fun originalOfferAndOsAnswerPrecedeUnlockAckAndResume() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val eoa = offer.getString("to")
        val now = offer.getLong("createdAt") + 2_000L
        val ledger = VoiceV4BridgeLedger().apply { setRuntimeReady(eoa, true) }
        var bound = 0
        var authorizations = 0
        var unbound = 0
        val gate = VoiceV4AnswerIntent(ledger, { id, account ->
            assertEquals(offer.getString("callId"), id); assertEquals(eoa, account); bound++; true
        }, { _, _ -> authorizations++; "allow" }, { unbound++ })
        val call = checkNotNull(gate.retainVerifiedOffer(eoa, offer, now))
        assertNull(gate.request(call, now))
        assertEquals(0, bound)
        val request = checkNotNull(gate.answer(call, now))
        assertEquals(1, bound)
        assertEquals(call.generation, request.getString("generation"))
        assertEquals("load", request.getString("phase"))
        assertEquals(58_000L, request.getLong("remainingMs"))
        val args = JSONObject().put("callId", call.callId).put("sessionId", call.sessionId)
            .put("eoa", eoa).put("generation", call.generation)
        assertNull(gate.resume(args, now))
        assertEquals(0, authorizations)
        assertNull(gate.answer(call, now))
        assertEquals(1, bound)
        assertTrue(gate.shown(args, now))
        assertFalse(gate.shown(args, now))
        assertEquals("input", gate.request(call, now)!!.getString("phase"))
        assertFalse(gate.unlockAcknowledged(args, JSONObject().put("type", "ack"), now))
        assertTrue(gate.bindUnlock(args, 19, now))
        assertFalse(gate.bindUnlock(args, 20, now))
        val goodAck = JSONObject().put("type", "ack").put("reqId", 19).put("generation", call.generation)
            .put("ok", true).put("result", JSONObject().put("unlocked", true).put("eoa", eoa))
        assertFalse(gate.unlockAcknowledged(JSONObject(args.toString()).put("generation", "0".repeat(32)), goodAck, now))
        assertFalse(gate.unlockAcknowledged(args, JSONObject(goodAck.toString()).put("generation", "0".repeat(32)), now))
        assertFalse(gate.unlockAcknowledged(args, JSONObject(goodAck.toString()).put("reqId", 20), now))
        assertTrue(gate.unlockAcknowledged(args, goodAck, now))
        assertFalse(gate.unlockAcknowledged(args, goodAck, now))
        assertEquals(call, gate.resume(args, now))
        assertTrue(gate.authorized(call))
        assertNull(gate.resume(args, now))
        assertEquals(1, authorizations)
        gate.end(call)
        assertEquals(1, unbound)
    }

    @Test fun expiredOrReloadedIntentCannotAuthorize() {
        val offer = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText()).getJSONObject("offer")
        val eoa = offer.getString("to")
        val now = offer.getLong("createdAt") + 2_000L
        val ledger = VoiceV4BridgeLedger().apply { setRuntimeReady(eoa, true) }
        val gate = VoiceV4AnswerIntent(ledger, { _, _ -> true }, { _, _ -> "allow" }, {})
        val call = checkNotNull(gate.retainVerifiedOffer(eoa, offer, now))
        assertNull(gate.answer(call, offer.getLong("createdAt") + 60_000L))
        assertNotNull(gate.answer(call, now))
        ledger.invalidateRuntime()
        assertNull(gate.request(call, now))
        assertFalse(gate.authorized(call))
    }
}
