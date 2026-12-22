package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Kind 2 media controls on the caller channel: a picture-loss request is dropped before the call is active, and a refused
 * control does not move the header window, so the same sequence number is still accepted afterwards.
 */
class VoiceV4PliChannelGateTest {
    @get:Rule val fixtures = VoiceV4RelayTestFixtures.rule()

    private val now = 1796256002000L

    private fun resource(name: String) = JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/$name")).bufferedReader().readText())

    private fun acceptRelayKeyIds(accept: JSONObject): Pair<String, String> {
        val voice = checkNotNull(VoiceV4RelayKeyIds.of(accept.getJSONObject("ev").getString("relayArmor")))
        val video = checkNotNull(VoiceV4RelayKeyIds.of(accept.getJSONObject("eV").getString("relayArmor")))
        return voice to video
    }

    private class Call(val offer: JSONObject, val accept: JSONObject, val state: VoiceV4ChannelState) {
        val calleeEoa: String = accept.getString("from")
        val callId: String = offer.getString("callId")
        val sessionId: String = offer.getString("sessionId")
    }

    private fun call(): Call {
        val wire = resource("wire/offer-accept.json")
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val state = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now,
            VoiceV4RelayTestFixtures.admission()))
        return Call(offer, accept, state)
    }

    /** Encodes [payload] as a kind 2 blob on [sid] (channel key from [channel] "cv" or "cV") with header sequence [headerSeq]. */
    private fun blob(offer: JSONObject, channel: String, sid: String, headerSeq: Long, payload: String): ByteArray {
        val key = offer.getJSONObject(channel)
        val literal = encodeCvc2OrFail(sid, key.getString("key"), key.getString("wk"), 2, 1, headerSeq, now, 0,
            payload.toByteArray(), ByteArray(12) { (headerSeq + it + 1).toByte() })
        return literal.copyOfRange(36, literal.size)
    }

    private fun pli(c: Call, callId: String = c.callId, from: String = c.calleeEoa): String = JSONObject()
        .put("type", "voice_video_pli_v1").put("callId", callId).put("sessionId", c.sessionId)
        .put("from", from).put("at", now).toString()

    /** A signed ready on [channel]: the peer's announce that makes the call active once both sids have one. */
    private fun ready(c: Call, channel: String, sid: String, headerSeq: Long): ByteArray {
        val (voiceRelay, videoRelay) = acceptRelayKeyIds(c.accept)
        val canonical = VoiceV4RelayAnnounce.readyCanonical("voice_channel_ready_v3", c.callId, c.sessionId,
            c.calleeEoa, now, 1L, voiceRelay, videoRelay)
        val signature = checkNotNull(BeamioNativeEthSigner.signEip191("22".repeat(32), canonical))
        val body = JSONObject().put("type", "voice_channel_ready_v3").put("callId", c.callId)
            .put("sessionId", c.sessionId).put("from", c.calleeEoa).put("at", now).put("seq", 1L)
            .put("voiceRelay", voiceRelay).put("videoRelay", videoRelay).put("sig", signature)
        return blob(c.offer, channel, sid, headerSeq, body.toString())
    }

    private fun activate(c: Call) {
        c.state.markOwnListenReady(c.state.ownVoiceSid, now)
        c.state.markOwnListenReady(c.state.ownVideoSid, now)
        c.state.noteOutboundReadyAccepted(c.state.peerVoiceSid, now)
        c.state.noteOutboundReadyAccepted(c.state.peerVideoSid, now)
        assertTrue(c.state.receive(c.state.ownVoiceSid, ready(c, "cv", c.state.ownVoiceSid, 0), now)
            is VoiceV4ChannelState.Receive.Ready)
        assertTrue(c.state.receive(c.state.ownVideoSid, ready(c, "cV", c.state.ownVideoSid, 0), now)
            is VoiceV4ChannelState.Receive.Ready)
        assertTrue(c.state.active)
    }

    @Test fun pictureLossRequestBeforeTheCallIsActiveIsDropped() {
        val c = call()
        val sid = c.state.ownVideoSid
        assertNull(c.state.receive(sid, blob(c.offer, "cV", sid, 0, pli(c)), now))
        assertFalse(c.state.active)
    }

    @Test fun pictureLossRequestAfterActivationIsAMediaControl() {
        val c = call()
        activate(c)
        val sid = c.state.ownVideoSid
        val got = c.state.receive(sid, blob(c.offer, "cV", sid, 1, pli(c)), now)
        assertTrue(got is VoiceV4ChannelState.Receive.Media)
        assertTrue((got as VoiceV4ChannelState.Receive.Media).mediaControl)
    }

    @Test fun refusedControlDoesNotMoveTheHeaderWindow() {
        val c = call()
        activate(c)
        val sid = c.state.ownVideoSid
        assertNull(c.state.receive(sid, blob(c.offer, "cV", sid, 2, pli(c, callId = "c".repeat(32))), now))
        val got = c.state.receive(sid, blob(c.offer, "cV", sid, 2, pli(c)), now)
        assertTrue("the same sequence is still admitted after a refused control", got is VoiceV4ChannelState.Receive.Media)
    }

    /** The media capability announce on the voice channel is a media control, so audio ordering is told about its sequence. */
    @Test fun mediaCapsAnnounceOnTheVoiceChannelIsAMediaControl() {
        val c = call()
        activate(c)
        val sid = c.state.ownVoiceSid
        val caps = JSONObject().put("type", "voice_media_caps_v1").toString()
        val got = c.state.receive(sid, blob(c.offer, "cv", sid, 1, caps), now)
        assertTrue(got is VoiceV4ChannelState.Receive.Media)
        assertTrue("a caps announce must mark the audio control sequence", (got as VoiceV4ChannelState.Receive.Media).mediaControl)
    }
}
