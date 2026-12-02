package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceV4HangupGateTest {
    private val crypto by lazy {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/crypto/canonical.json"))
        JSONObject(stream.bufferedReader().readText())
    }
    private val wire by lazy {
        val stream = checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        JSONObject(stream.bufferedReader().readText())
    }

    @Test fun authenticatedPeerEndIsImmediateAndIdempotent() {
        val o = wire.getJSONObject("offer")
        val signed = crypto.getJSONObject("endFrame")
        val sid = o.getJSONObject("cv").getString("sid")
        val gate = VoiceV4HangupGate(o.getString("callId"), o.getString("sessionId"), o.getString("from"), 0, setOf(sid))
        val frame = JSONObject().put("type", "voice_end_v1").put("callId", o.getString("callId"))
            .put("sessionId", o.getString("sessionId")).put("from", o.getString("from"))
            .put("at", o.getLong("createdAt") + 2000).put("seq", 1).put("sig", signed.getString("sig"))
        assertEquals(signed.getString("canonical"), VoiceV4HangupGate.canonical(frame))
        assertTrue(gate.accept(sid, 0, 1, frame, o.getLong("createdAt") + 3000))
        assertFalse(gate.accept(sid, 0, 1, frame, o.getLong("createdAt") + 3000))
    }

    @Test fun badHighSequenceDoesNotBlockValidEnd() {
        val o = wire.getJSONObject("offer")
        val signed = crypto.getJSONObject("endFrame")
        val sid = o.getJSONObject("cv").getString("sid")
        val gate = VoiceV4HangupGate(o.getString("callId"), o.getString("sessionId"), o.getString("from"), 0, setOf(sid))
        val frame = JSONObject().put("type", "voice_end_v1").put("callId", o.getString("callId"))
            .put("sessionId", o.getString("sessionId")).put("from", o.getString("from"))
            .put("at", o.getLong("createdAt") + 2000).put("seq", 1).put("sig", signed.getString("sig"))
        assertFalse(gate.accept(sid, 0, 999999, JSONObject(frame.toString()).put("seq", 999999), o.getLong("createdAt") + 3000))
        assertFalse(gate.accept("f".repeat(32), 0, 1, frame, o.getLong("createdAt") + 3000))
        assertFalse(gate.accept(sid, 1, 1, frame, o.getLong("createdAt") + 3000))
        assertFalse(gate.accept(sid, 0, 1, frame, o.getLong("createdAt") + VoiceV4HangupGate.AT_PAST_MS + 3000))
        assertTrue(gate.accept(sid, 0, 1, frame, o.getLong("createdAt") + 3000))
    }

    @Test fun mediaHeaderSequenceIsIndependentFromSignedControlSequence() {
        val o = wire.getJSONObject("offer")
        val signed = crypto.getJSONObject("endFrame")
        val sid = o.getJSONObject("cv").getString("sid")
        val gate = VoiceV4HangupGate(o.getString("callId"), o.getString("sessionId"), o.getString("from"), 0, setOf(sid))
        val frame = JSONObject().put("type", "voice_end_v1").put("callId", o.getString("callId"))
            .put("sessionId", o.getString("sessionId")).put("from", o.getString("from"))
            .put("at", o.getLong("createdAt") + 2000).put("seq", 1).put("sig", signed.getString("sig"))
        assertTrue(gate.accept(sid, 0, 9, frame, o.getLong("createdAt") + 3000))
    }
}
