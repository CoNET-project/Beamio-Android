package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The cold-wake path keeps the offer checks and the push-handle shape; there is no V4 switch.
 * Not covered here, because they need a Context (no Robolectric on the JVM): the embedded-proof
 * marker in `canWake`, the `onPush` legacy fallback, and the MainActivity readiness guard.
 */
class VoiceV4ColdGateRemovalTest {
    private val wire by lazy {
        val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        JSONObject(bytes.bufferedReader().readText())
    }
    private val offer get() = JSONObject(wire.getJSONObject("offer").toString())
    private val caller get() = offer.getString("from")
    private val callee get() = offer.getString("to")
    private val callId get() = offer.getString("callId")
    private val sessionId get() = offer.getString("sessionId")
    private val now = 1796256002000L

    private fun wake(callId: String, sessionId: String, expiresAt: String, calleeEoa: String) =
        VoiceV4OfferFetch.Wake.fromPush(
            mapOf("callId" to callId, "sessionId" to sessionId, "expiresAt" to expiresAt, "calleeEoa" to calleeEoa))

    @Test fun pushWakeAcceptsCanonicalLowercaseIds() {
        val w = wake(callId, sessionId, "1796256900", callee)
        assertNotNull(w)
        assertEquals(1796256900000L, w!!.expiresAt)
    }

    @Test fun pushWakeRejectsUppercaseIdsBecauseIdsAreNotLowercased() {
        assertNull(wake(callId.uppercase(), sessionId, "1796256900", callee))
        assertNull(wake(callId, sessionId.uppercase(), "1796256900", callee))
    }

    @Test fun pushWakeLowercasesCalleeAddressBeforeTheShapeCheck() {
        val w = wake(callId, sessionId, "1796256900", callee.uppercase())
        assertNotNull(w)
        assertEquals(callee, w!!.calleeEoa)
    }

    @Test fun pushWakeRejectsMissingExpiryAndMalformedAddress() {
        assertNull(wake(callId, sessionId, "0", callee))
        assertNull(wake(callId, sessionId, "1796256900", "0x12"))
    }

    @Test fun offerForAnotherAccountOrPastExpiryIsNotAdmitted() {
        val admission = VoiceV4RelayTestFixtures.admission("signature")
        assertNotNull(admission.offerError(offer, "0x" + "1".repeat(40), now))
        assertNotNull(admission.offerError(offer, callee, offer.getLong("expiresAt") + 1))
    }

    @Test fun secondAdmissionOfTheSameOfferIsRefusedAsDuplicate() {
        val dir = Files.createTempDirectory("v4-cold-dedupe").toFile()
        val store = VoiceOfferDedupeStore(File(dir, "dedupe.json")) { now }
        val created = offer.getLong("createdAt")
        val valid = offer.getLong("expiresAt")
        assertEquals(VoiceOfferAdmission.Verdict.Admit,
            store.admitOffer(caller, caller, callId, sessionId, created, valid))
        assertEquals(VoiceOfferAdmission.Verdict.Refuse(VoiceOfferAdmission.Reject.DUPLICATE),
            store.admitOffer(caller, caller, callId, sessionId, created, valid))
    }
}
