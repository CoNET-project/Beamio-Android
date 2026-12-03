package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceSystemCallHandoffTest {
    private val wire by lazy { JSONObject(checkNotNull(
        javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json")
    ).bufferedReader().readText()) }
    private val r4 by lazy { JSONObject(checkNotNull(
        javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/lifecycle/native-bridge-r4.json")
    ).bufferedReader().readText()) }

    @Test fun r4NativeBridgeVectorsMatchBothSystemCallEntrances() {
        val outgoing = r4.getJSONObject("outgoing").getJSONObject("payload")
        val incoming = r4.getJSONObject("incoming").getJSONObject("payload")
        assertNull(VoiceSystemCallHandoff.v4DialError(outgoing, outgoing.getJSONObject("offer").getString("from"), 1796256002000L))
        assertNull(VoiceSystemCallHandoff.v4IncomingError(incoming, incoming.getJSONObject("offer").getString("to"), 1796256002000L))
    }

    @Test fun v4DialRequiresCompleteSdkVerifiedOffer() {
        val offer = wire.getJSONObject("offer")
        val body = JSONObject().put("dialerProto", 4).put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("peerAddress", offer.getString("to"))
        assertEquals("missing_offer", VoiceSystemCallHandoff.v4DialError(body, offer.getString("from"), 1796256002000L))
        body.put("offer", offer)
        assertEquals("missing_handoff_field", VoiceSystemCallHandoff.v4DialError(body, offer.getString("from"), 1796256002000L))
        body.put("prepareId", "prepare-test").put("dialId", "dial-test")
            .put("displayName", "test only").put("offerCreatedAt", offer.getLong("createdAt"))
        assertNull(VoiceSystemCallHandoff.v4DialError(body, offer.getString("from"), 1796256002000L))
        body.put("peerAddress", offer.getString("from"))
        assertEquals("binding_mismatch", VoiceSystemCallHandoff.v4DialError(body, offer.getString("from"), 1796256002000L))
        body.put("peerAddress", offer.getString("to")).put("offerCreatedAt", 1796256000000.5)
        assertEquals("missing_handoff_field", VoiceSystemCallHandoff.v4DialError(body, offer.getString("from"), 1796256002000L))
    }

    @Test fun v4IncomingRequiresExactHandoffBindings() {
        val offer = wire.getJSONObject("offer")
        val body = JSONObject().put("proto", 4).put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("peerAddress", offer.getString("from"))
            .put("to", offer.getString("to")).put("offer", offer).put("displayName", "Beamio")
        assertNull(VoiceSystemCallHandoff.v4IncomingError(body, offer.getString("to"), 1796256002000L))
        body.put("sessionId", offer.getString("callId"))
        assertEquals("binding_mismatch", VoiceSystemCallHandoff.v4IncomingError(body, offer.getString("to"), 1796256002000L))
    }

    @Test fun v4OfferDisguisedAsV3CannotCreateTelecomRinging() {
        val legacyLabel = JSONObject().put("proto", 3).put("callerPgp", "").put("callerRoute", "")
        assertFalse(VoiceSystemCallHandoff.hasV3CallerMaterial(legacyLabel))
        val armor = java.util.Base64.getEncoder().encodeToString(
            "-----BEGIN PGP PUBLIC KEY BLOCK-----\nfixture".toByteArray()
        )
        legacyLabel.put("callerPgp", armor).put("callerRoute", armor)
        assertTrue(VoiceSystemCallHandoff.hasV3CallerMaterial(legacyLabel))
        legacyLabel.put("offer", wire.getJSONObject("offer"))
        assertFalse(VoiceSystemCallHandoff.hasV3CallerMaterial(legacyLabel))
        val outgoing = JSONObject().put("dialerProto", 3).put("offer", wire.getJSONObject("offer"))
        assertTrue(VoiceSystemCallHandoff.isV4Outgoing(outgoing))
        assertNotNull(VoiceSystemCallHandoff.v4DialError(outgoing,
            wire.getJSONObject("offer").getString("from"), 1796256002000L))
    }
}
