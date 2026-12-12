package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Exercises the host admission boundary; real wire crypto is covered by the SDK vectors below. */
class VoiceV4ContractVectorTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()
    private val wire by lazy {
        val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        JSONObject(bytes.bufferedReader().readText())
    }
    private val offer get() = JSONObject(wire.getJSONObject("offer").toString())
    private val accept get() = JSONObject(wire.getJSONObject("accept").toString())
    private val caller get() = offer.getString("from")
    private val callee get() = offer.getString("to")
    private val now = 1796256002000L

    // SDK equivalent: VoiceV4WireVectorTest.kt:21-29.
    @Test fun frozenOfferAndAcceptVerify() {
        val admission = VoiceV4RelayTestFixtures.admission()
        assertNull(admission.offerError(offer, callee, now))
        // r7/B6: accept closed set has no `*_pay`; pay lives only on voice_listen (item 3).
        assertNull(admission.acceptError(offer, accept, caller, now))

        val unavailable = VoiceV4Admission(
            verifyOffer = { _, _, _ -> error("SDK unavailable") },
            verifyAccept = { _, _, _, _ -> null },
            openRelaySession = VoiceV4SdkVerifierTestHelper::openRelaySession,
            verifyReceived = VoiceV4SdkVerifierTestHelper::verifyReceived,
            matchesOutgoing = VoiceV4SdkVerifierTestHelper::matchesOutgoing,
            matchesIncoming = VoiceV4SdkVerifierTestHelper::matchesIncoming,
        )
        assertEquals("sdk_unavailable", unavailable.offerError(offer, callee, now))
    }

    // SDK equivalent: VoiceV4WireVectorTest.kt:32-46,72-90.
    @Test fun offerMutationsFailClosed() {
        val admission = VoiceV4RelayTestFixtures.admission("signature")
        val mutations = listOf<(JSONObject) -> Unit>(
            { it.remove("proto") }, { it.put("proto", 3) },
            { it.put("callerPgp", "legacy") }, { it.getJSONObject("cv").put("tk", "legacy") },
            { it.getJSONObject("cv").put("key", 42) }, { it.getJSONObject("cv").put("key", "00".repeat(32)) },
            { it.getJSONObject("cv").getJSONObject("auth").put("tempPgpFpr", "0".repeat(40)) },
            { it.getJSONObject("cv").put("tempPgpFpr", "0".repeat(40)) },
        )
        mutations.forEachIndexed { index, mutate ->
            val candidate = offer.also(mutate)
            assertEquals("offer mutation $index", "signature", admission.offerError(candidate, callee, now))
        }
        assertEquals("signature", admission.offerError(offer, callee, offer.getLong("createdAt") - 300001))
    }

    // SDK equivalent: VoiceV4WireVectorTest.kt:32-50.
    @Test fun acceptMutationsFailClosed() {
        val admission = VoiceV4RelayTestFixtures.admission(acceptError = "signature")
        val mutations = listOf<(JSONObject) -> Unit>(
            { it.put("cv_pay", JSONObject().put("role", "cv")) },
            { it.getJSONObject("ev").put("sid", it.getJSONObject("eV").getString("sid")) },
            { it.put("codec", "opus") },
        )
        mutations.forEachIndexed { index, mutate ->
            val candidate = accept.also(mutate)
            assertEquals("accept mutation $index", "signature", admission.acceptError(offer, candidate, caller, now))
        }
        val otherOffer = offer.put("sig", "0x" + "0".repeat(130))
        assertEquals("signature", admission.acceptError(otherOffer, accept, caller, now))
    }
}
