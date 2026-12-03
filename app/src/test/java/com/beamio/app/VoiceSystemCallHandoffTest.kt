package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceSystemCallHandoffTest {
    private val wire by lazy { JSONObject(checkNotNull(
        javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json")
    ).bufferedReader().readText()) }

    @Test fun v4DialRequiresCompleteSdkVerifiedOffer() {
        val offer = wire.getJSONObject("offer")
        val body = JSONObject().put("dialerProto", 4).put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("peerAddress", offer.getString("to"))
        assertEquals("missing_offer", VoiceSystemCallHandoff.v4DialError(body, offer.getString("from"), 1796256002000L))
        body.put("offer", offer)
        assertNull(VoiceSystemCallHandoff.v4DialError(body, offer.getString("from"), 1796256002000L))
        body.put("peerAddress", offer.getString("from"))
        assertEquals("binding_mismatch", VoiceSystemCallHandoff.v4DialError(body, offer.getString("from"), 1796256002000L))
    }

    @Test fun v4OfferDisguisedAsV3CannotCreateTelecomRinging() {
        val legacyLabel = JSONObject().put("proto", 3).put("callerPgp", "").put("callerRoute", "")
        assertFalse(VoiceSystemCallHandoff.hasV3CallerMaterial(legacyLabel))
        val armor = java.util.Base64.getEncoder().encodeToString(
            "-----BEGIN PGP PUBLIC KEY BLOCK-----\nfixture".toByteArray()
        )
        legacyLabel.put("callerPgp", armor).put("callerRoute", armor)
        assertTrue(VoiceSystemCallHandoff.hasV3CallerMaterial(legacyLabel))
    }
}
