package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceV4ChannelStateTest {
    private fun resource(name: String) = JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/$name")).bufferedReader().readText())
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val now = 1796256002000L

    @Test fun authenticatedBlobUsesReceivingSidAndRejectsReplay() {
        val wire = resource("wire/offer-accept.json")
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val callee = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("to"), now))
        val caller = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now))
        assertEquals(accept.getJSONObject("ev").getString("sid"), callee.ownVoiceSid)
        assertEquals(offer.getJSONObject("cv").getString("sid"), caller.ownVoiceSid)
        val cases = resource("lifecycle/cvc2-bytes.json").getJSONArray("cases")
        val audio = cases.getJSONObject(0)
        val sid = accept.getJSONObject("ev").getString("sid")
        val blob = hex(audio.getString("blobHex"))
        val first = callee.receive(sid, blob, now)
        assertTrue(first is VoiceV4ChannelState.Receive.Media)
        assertArrayEquals(hex(audio.getString("payloadHex")), (first as VoiceV4ChannelState.Receive.Media).payload)
        assertNull(callee.receive(sid, blob, now))
        assertNull(caller.receive(sid, blob, now))
        assertNull(callee.receive(sid, blob.also { it[20] = (it[20].toInt() xor 1).toByte() }, now))
    }

    @Test fun fourChannelSelectionIsDirectionallyBound() {
        val wire = resource("wire/offer-accept.json")
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val caller = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now))
        assertEquals(offer.getJSONObject("cV").getString("sid"), caller.ownVideoSid)
        assertEquals(accept.getJSONObject("ev").getString("sid"), caller.peerVoiceSid)
        assertEquals(accept.getJSONObject("eV").getString("sid"), caller.peerVideoSid)
        assertTrue(caller.markOwnListenReady(caller.ownVoiceSid, now))
        assertTrue(caller.markOwnListenReady(caller.ownVideoSid, now))
        assertTrue(caller.noteOutboundReadyAccepted(caller.peerVoiceSid, now))
        assertTrue(caller.noteOutboundReadyAccepted(caller.peerVideoSid, now))
        assertFalse(caller.active) // The peer's signed ready still has to arrive on both own sid.
    }

    @Test fun signedReadyThenAuthenticatedEndActivatesAndTerminatesWithoutConsumingBadFrame() {
        val wire = resource("wire/offer-accept.json")
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val caller = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now))
        val calleeEoa = accept.getString("from")
        caller.markOwnListenReady(caller.ownVoiceSid, now)
        caller.markOwnListenReady(caller.ownVideoSid, now)
        caller.noteOutboundReadyAccepted(caller.peerVoiceSid, now)
        caller.noteOutboundReadyAccepted(caller.peerVideoSid, now)
        fun control(type: String, seq: Int, sid: String, headerSeq: Long, badSig: Boolean = false): ByteArray {
            val frame = JSONObject().put("type", type).put("callId", offer.getString("callId"))
                .put("sessionId", offer.getString("sessionId")).put("from", calleeEoa)
                .put("at", now).put("seq", seq)
            val signature = checkNotNull(BeamioNativeEthSigner.signEip191("22".repeat(32), VoiceV4HangupGate.canonical(frame)))
            frame.put("sig", if (badSig) "0x" + "0".repeat(130) else signature)
            val channel = offer.getJSONObject(if (sid == caller.ownVoiceSid) "cv" else "cV")
            val literal = VoiceV4Cvc2Sender.encodeForTest(sid, channel.getString("key"), channel.getString("wk"),
                2, 1, headerSeq, now, 0, frame.toString().toByteArray(), ByteArray(12) { (headerSeq + it + 1).toByte() })
            return literal.copyOfRange(36, literal.size)
        }
        assertNull(caller.receive(caller.ownVoiceSid, control("voice_end_v1", 2, caller.ownVoiceSid, 1), now))
        assertFalse(caller.ended) // Preconnect end must use the protected chat signal.
        assertTrue(caller.receive(caller.ownVoiceSid, control("voice_channel_ready_v3", 1, caller.ownVoiceSid, 0), now) is VoiceV4ChannelState.Receive.Ready)
        assertFalse(caller.active)
        assertTrue(caller.receive(caller.ownVideoSid, control("voice_channel_ready_v3", 1, caller.ownVideoSid, 0), now) is VoiceV4ChannelState.Receive.Ready)
        assertTrue(caller.active)
        assertNull(caller.receive(caller.ownVoiceSid, control("voice_end_v1", 2, caller.ownVoiceSid, 1, badSig = true), now))
        assertEquals(VoiceV4ChannelState.Receive.PeerEnd,
            caller.receive(caller.ownVoiceSid, control("voice_end_v1", 2, caller.ownVoiceSid, 1), now))
        assertTrue(caller.ended)
        assertNull(caller.receive(caller.ownVideoSid, control("voice_end_v1", 2, caller.ownVideoSid, 1), now))
    }
}
