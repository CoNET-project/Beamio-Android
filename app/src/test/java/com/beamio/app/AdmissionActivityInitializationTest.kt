package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class AdmissionActivityInitializationTest {
    @Test fun applicationAdmissionRejectsMalformedOffer() {
        val admission = BeamioGuardApplication().voiceV4Admission
        val rejection = admission.offerError(JSONObject(), "0x${"1".repeat(40)}", 1796256002000L)
        assertNotNull(rejection)
    }

    @Test fun applicationAdmissionRejectsWellFormedOfferWithZeroedSignature() {
        val input = checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        val offer = JSONObject(input.bufferedReader().use { it.readText() }).getJSONObject("offer")
        offer.put("sig", "0x" + "0".repeat(130))
        val rejection = BeamioGuardApplication().voiceV4Admission.offerError(
            offer, offer.getString("to"), 1796256002000L,
        )
        assertEquals("signature" /* VoiceV4ContractVectorTest.kt:52 */, rejection)
    }
}
