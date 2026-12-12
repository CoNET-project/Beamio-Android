package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class VoiceV4ChannelStateTest {
    @get:Rule val fixtures = VoiceV4RelayTestFixtures.rule()

    private fun resource(name: String) = JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/$name")).bufferedReader().readText())
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val now = 1796256002000L

    /** Ready frames announce keyIDs derived from accept channel relayArmor (not legacy `relay`). */
    private fun acceptRelayKeyIds(accept: JSONObject): Pair<String, String> {
        val voice = checkNotNull(VoiceV4RelayKeyIds.of(accept.getJSONObject("ev").getString("relayArmor")))
        val video = checkNotNull(VoiceV4RelayKeyIds.of(accept.getJSONObject("eV").getString("relayArmor")))
        return voice to video
    }

    @Test fun authenticatedBlobUsesReceivingSidAndRejectsReplay() {
        val wire = resource("wire/offer-accept.json")
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val callee = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("to"), now,
            VoiceV4RelayTestFixtures.admission()))
        val caller = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now,
            VoiceV4RelayTestFixtures.admission()))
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
        val caller = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now,
            VoiceV4RelayTestFixtures.admission()))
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
        val caller = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now,
            VoiceV4RelayTestFixtures.admission()))
        val calleeEoa = accept.getString("from")
        caller.markOwnListenReady(caller.ownVoiceSid, now)
        caller.markOwnListenReady(caller.ownVideoSid, now)
        caller.noteOutboundReadyAccepted(caller.peerVoiceSid, now)
        caller.noteOutboundReadyAccepted(caller.peerVideoSid, now)
        fun control(type: String, seq: Int, sid: String, headerSeq: Long, badSig: Boolean = false): ByteArray {
            val frame = JSONObject().put("type", type).put("callId", offer.getString("callId"))
                .put("sessionId", offer.getString("sessionId")).put("from", calleeEoa)
                .put("at", now).put("seq", seq)
            val canonical = if (type == "voice_channel_ready_v3") {
                // Relay announce §2: a ready carries nine keys; voiceRelay/videoRelay are keyIDs from accept relayArmor.
                val (voiceRelay, videoRelay) = acceptRelayKeyIds(accept)
                frame.put("voiceRelay", voiceRelay).put("videoRelay", videoRelay)
                VoiceV4RelayAnnounce.readyCanonical(type, offer.getString("callId"), offer.getString("sessionId"),
                    calleeEoa, now, seq.toLong(), voiceRelay, videoRelay)
            } else VoiceV4HangupGate.canonical(frame)
            val signature = checkNotNull(BeamioNativeEthSigner.signEip191("22".repeat(32), canonical))
            frame.put("sig", if (badSig) "0x" + "0".repeat(130) else signature)
            val channel = offer.getJSONObject(if (sid == caller.ownVoiceSid) "cv" else "cV")
            val literal = encodeCvc2OrFail(sid, channel.getString("key"), channel.getString("wk"),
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

    /**
     * Relay announce §14.3 and §3: a seven-key ready, a malformed relay identifier and a bad signature are dropped without
     * state change; a verified ready naming a relay outside the local table fails the call before connect.
     */
    @Test fun readyWithoutRelaysOrWithBadRelayIsDroppedOrInvalidBeforeConnect() {
        val wire = resource("wire/offer-accept.json")
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val calleeEoa = accept.getString("from")
        val (voice, video) = acceptRelayKeyIds(accept)
        fun caller(known: (String) -> Boolean = { true }) =
            checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now,
                VoiceV4RelayTestFixtures.admission(), known))
        fun frame(sid: String, headerSeq: Long, body: JSONObject, sign: Boolean = true): ByteArray {
            val canonical = VoiceV4RelayAnnounce.readyCanonical("voice_channel_ready_v3", offer.getString("callId"),
                offer.getString("sessionId"), calleeEoa, now, body.getLong("seq"), body.optString("voiceRelay"), body.optString("videoRelay"))
            val signature = checkNotNull(BeamioNativeEthSigner.signEip191("22".repeat(32), canonical))
            body.put("sig", if (sign) signature else "0x" + "0".repeat(130))
            val channel = offer.getJSONObject(if (sid == offer.getJSONObject("cv").getString("sid")) "cv" else "cV")
            val literal = encodeCvc2OrFail(sid, channel.getString("key"), channel.getString("wk"),
                2, 1, headerSeq, now, 0, body.toString().toByteArray(), ByteArray(12) { (headerSeq + it + 1).toByte() })
            return literal.copyOfRange(36, literal.size)
        }
        fun ready(seq: Long, voiceRelay: String = voice, videoRelay: String = video) = JSONObject()
            .put("type", "voice_channel_ready_v3").put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("from", calleeEoa).put("at", now).put("seq", seq)
            .put("voiceRelay", voiceRelay).put("videoRelay", videoRelay)

        val sidVoice = offer.getJSONObject("cv").getString("sid")
        val state = caller()
        // Seven keys: the old ready shape is not admitted.
        val sevenKeys = JSONObject().put("type", "voice_channel_ready_v3").put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("from", calleeEoa).put("at", now).put("seq", 1L)
        assertNull(state.receive(sidVoice, frame(sidVoice, 0, sevenKeys.also { it.put("sig", "0x" + "0".repeat(130)) }, sign = false), now))
        // Lower-case identifier: a format error, silently dropped (not an invalid announcement).
        assertNull(caller().receive(sidVoice, frame(sidVoice, 0, ready(1L, voiceRelay = voice.lowercase())), now))
        // Bad signature: dropped, the window does not move.
        assertNull(caller().receive(sidVoice, frame(sidVoice, 0, ready(1L), sign = false), now))
        // Valid signature but a relay outside the local table: invalid before connect.
        val unknown = caller { it != voice }
        assertEquals(VoiceV4ChannelState.Receive.AnnounceInvalid,
            unknown.receive(sidVoice, frame(sidVoice, 0, ready(1L)), now))
        // A verified ready that names relays of the local table is accepted as a ready.
        val ok = caller()
        assertTrue(ok.receive(sidVoice, frame(sidVoice, 0, ready(1L)), now) is VoiceV4ChannelState.Receive.Ready)
    }
}
