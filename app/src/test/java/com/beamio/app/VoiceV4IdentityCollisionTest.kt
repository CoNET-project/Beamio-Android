package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import network.conet.chat.VoiceV4Wire as SdkVoiceV4Wire

/** Test-only keys match the public, one-time contract vectors. Every mutation is re-signed. */
class VoiceV4IdentityCollisionTest {
    private val wire by lazy {
        JSONObject(checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
            .bufferedReader().readText())
    }
    private val callerKey = "0x" + "11".repeat(32)
    private val calleeKey = "0x" + "22".repeat(32)
    private val roles = listOf("cv", "cV", "ev", "eV")
    private val now = 1796256002000L

    private fun signedPair(): Pair<JSONObject, JSONObject> =
        JSONObject(wire.getJSONObject("offer").toString()) to JSONObject(wire.getJSONObject("accept").toString())

    private fun id(offer: JSONObject, accept: JSONObject, name: String): String = when (name) {
        "callId", "sessionId" -> offer.getString(name)
        "cv", "cV" -> offer.getJSONObject(name).getString("sid")
        else -> accept.getJSONObject(name).getString("sid")
    }

    private fun setId(offer: JSONObject, accept: JSONObject, name: String, value: String) {
        when (name) {
            "callId", "sessionId" -> { offer.put(name, value); accept.put(name, value) }
            "cv", "cV" -> offer.getJSONObject(name).put("sid", value)
            else -> accept.getJSONObject(name).put("sid", value)
        }
    }

    private fun resign(offer: JSONObject, accept: JSONObject) {
        for (role in roles) {
            val channel = (if (role.startsWith("c")) offer else accept).getJSONObject(role)
            val auth = channel.getJSONObject("auth")
            val canonical = SdkVoiceV4Wire.authCanonical(offer.getString("callId"), offer.getString("sessionId"), role, channel)
            auth.put("sig", BeamioNativeEthSigner.signEip191(if (role.startsWith("c")) callerKey else calleeKey, canonical))
        }
        offer.put("sig", BeamioNativeEthSigner.signEip191(callerKey, SdkVoiceV4Wire.offerCanonical(offer)))
        accept.put("sig", BeamioNativeEthSigner.signEip191(calleeKey, SdkVoiceV4Wire.acceptCanonical(offer, accept)))
    }

    @Test fun allSixIdentifiersMustBePairwiseDistinctAfterValidResigning() {
        val names = listOf("callId", "sessionId") + roles
        val (validOffer, validAccept) = signedPair()
        assertEquals(6, names.map { id(validOffer, validAccept, it) }.toSet().size)
        assertNull(VoiceV4Admission.offerError(validOffer, validOffer.getString("to"), now))
        assertNull(VoiceV4Admission.acceptError(validOffer, validAccept, validOffer.getString("from"), now))
        for (left in names.indices) for (right in left + 1 until names.size) {
            val (offer, accept) = signedPair()
            setId(offer, accept, names[right], id(offer, accept, names[left]))
            resign(offer, accept)
            val label = "${names[left]}=${names[right]}"
            assertEquals(label, offer.getString("from"), SdkVoiceV4Wire.recover(SdkVoiceV4Wire.offerCanonical(offer), offer.getString("sig")))
            assertEquals(label, accept.getString("from"), SdkVoiceV4Wire.recover(SdkVoiceV4Wire.acceptCanonical(offer, accept), accept.getString("sig")))
            for (role in roles) {
                val channel = (if (role.startsWith("c")) offer else accept).getJSONObject(role)
                val auth = channel.getJSONObject("auth")
                assertEquals("$label/$role", auth.getString("from"), SdkVoiceV4Wire.recover(
                    SdkVoiceV4Wire.authCanonical(offer.getString("callId"), offer.getString("sessionId"), role, channel), auth.getString("sig")))
            }
            val offerError = VoiceV4Admission.offerError(offer, offer.getString("to"), now)
            val acceptError = VoiceV4Admission.acceptError(offer, accept, offer.getString("from"), now)
            assertNotNull(label, offerError ?: acceptError)
        }
    }
}
