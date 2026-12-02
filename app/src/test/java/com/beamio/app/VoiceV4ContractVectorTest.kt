package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import network.conet.chat.VoiceV4Wire as SdkVoiceV4Wire

/** Executes the frozen, cross-language wire mutations through the SDK authority. */
class VoiceV4ContractVectorTest {
    private val wire by lazy {
        val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        JSONObject(bytes.bufferedReader().readText())
    }
    private val offer get() = JSONObject(wire.getJSONObject("offer").toString())
    private val accept get() = JSONObject(wire.getJSONObject("accept").toString())
    private val caller get() = offer.getString("from")
    private val callee get() = offer.getString("to")
    private val now = 1796256002000L

    @Test fun frozenOfferAndAcceptVerify() {
        assertNull(VoiceV4Admission.offerError(offer, callee, now))
        val pay = accept.getJSONObject("cv_pay")
        assertEquals(callee, SdkVoiceV4Wire.recover(SdkVoiceV4Wire.payCanonical(pay), pay.getString("sig")))
        assertNull(VoiceV4Admission.acceptError(offer, accept, caller, now))
    }

    @Test fun offerMutationsFailClosed() {
        val mutations = listOf<(JSONObject) -> Unit>(
            { it.remove("proto") }, { it.put("proto", 3) },
            { it.put("callerPgp", "legacy") }, { it.getJSONObject("cv").put("tk", "legacy") },
            { it.getJSONObject("cv").put("key", 42) }, { it.getJSONObject("cv").put("key", "00".repeat(32)) },
            { it.getJSONObject("cv").getJSONObject("auth").put("tempPgpFpr", "0".repeat(40)) },
            { it.getJSONObject("cv").put("tempPgpFpr", "0".repeat(40)) },
        )
        mutations.forEachIndexed { index, mutate ->
            val candidate = offer.also(mutate)
            assertNotNull("offer mutation $index", VoiceV4Admission.offerError(candidate, callee, now))
        }
        assertNotNull(VoiceV4Admission.offerError(offer, callee, offer.getLong("createdAt") - 300001))
    }

    @Test fun acceptPayMutationsFailClosed() {
        val mutations = listOf<(JSONObject) -> Unit>(
            { it.getJSONObject("cv_pay").put("payer", callee) },
            { it.getJSONObject("cv_pay").put("notAfter", it.getLong("expiresAt")) },
            { it.getJSONObject("cv_pay").put("maxBytes", 1) },
            { it.getJSONObject("ev").put("sid", it.getJSONObject("eV").getString("sid")) },
            { it.put("codec", "opus") },
        )
        mutations.forEachIndexed { index, mutate ->
            val candidate = accept.also(mutate)
            assertNotNull("accept mutation $index", VoiceV4Admission.acceptError(offer, candidate, caller, now))
        }
        val otherOffer = offer.put("sig", "0x" + "0".repeat(130))
        assertNotNull(VoiceV4Admission.acceptError(otherOffer, accept, caller, now))
    }
}
