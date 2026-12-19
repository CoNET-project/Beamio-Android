package com.beamio.app

import network.conet.chat.VoiceV4AcceptFactory
import network.conet.chat.nativekey.Eip191Signer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

class VoiceV4CalleeAcceptTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()
    private val vector by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/lifecycle/native-bridge-r4.json"))
        .bufferedReader().readText()) }
    private val now = 1796256001000L
    private val wire by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        .bufferedReader().readText()) }
    /** Fixed receiving nodes for ev/eV as OpenPGP public armors (B6 relayArmor). */
    private val acceptArmors: Pair<String, String> by lazy {
        val a = wire.getJSONObject("accept")
        a.getJSONObject("ev").getString("relayArmor") to a.getJSONObject("eV").getString("relayArmor")
    }
    private val relays: (JSONObject) -> Pair<String, String>? = { acceptArmors }

    @Test fun signedAcceptIsRetainedOnceAndOldGenerationCannotReissueIt() {
        val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val rejectedApi = FakeApi(sample)
        assertNull(VoiceV4CalleeAccept(
            VoiceV4RelayTestFixtures.admission(acceptError = "signature"), ledger, rejectedApi, sids.iterator()::next, relays,
        ).build(call, now) { true })
        assertEquals(1, rejectedApi.created)
        assertEquals(sids.toSet(), rejectedApi.forgotten.toSet())

        val api = FakeApi(sample)
        val coordinator = VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next, relays)

        assertNull(coordinator.build(call, now) { false })
        val first = checkNotNull(coordinator.build(call, now) { true })
        assertEquals("voiceV4AcceptReady", first.getString("action"))
        assertEquals(call.generation, first.getString("generation"))
        assertEquals(1, api.created)
        assertEquals(first.getJSONObject("accept").getString("sig"),
            checkNotNull(coordinator.build(call, now) { true }).getJSONObject("accept").getString("sig"))
        assertEquals(1, api.created)
        ledger.invalidateRuntime()
        assertNull(coordinator.build(call, now) { true })
        coordinator.end(call)
        assertEquals(sids.toSet(), api.forgotten.toSet())
    }

    @Test fun failedSecondPrepareForgetsOnlyThisAttempt() {
        val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val api = FakeApi(sample, failSid = sids[1])
        assertNull(VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next, relays).build(call, now) { true })
        assertEquals(sids.toSet(), api.forgotten.toSet())
        assertEquals(0, api.created)
    }

    /** B6 §5.2: the chosen receiving nodes for ev (voice) and eV (video) are the pair the accept call receives.
     *  The accept-layer relay fields are asserted in the SDK test suite, not in this file. */
    @Test fun acceptCarriesTheChosenReceivingNodes() {
        val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val api = FakeApi(sample)
        checkNotNull(VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next, relays).build(call, now) { true })
        assertEquals(listOf(acceptArmors), api.relayPairs)
    }

    /**
     * SDK gate (negative control): without a passing caller key judgement the SDK refuses to create an accept, whatever
     * relay armors are given. The shell has no public way to record a verdict, so the positive signing cases cannot pass here.
     */
    // SDK equivalent: VoiceV4AcceptKeyGateTest.kt:10-62.
    @Test fun sdkRefusesAcceptWithoutPassingKeyJudgement() {
        VoiceV4RelayTestFixtures.install()
        try {
            val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
            val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
            val ev = JSONObject(sample.getJSONObject("ev").toString()).apply { remove("auth") }
            val eV = JSONObject(sample.getJSONObject("eV").toString()).apply { remove("auth") }
            val result = VoiceV4AcceptFactory.create(offer, ev, eV, acceptArmors.first, acceptArmors.second,
                offer.getString("to"), now, offer.getLong("expiresAt") / 1000L, 0, 0) {
                Eip191Signer.sign(ByteArray(32) { 0x22 }, it.toByteArray(Charsets.UTF_8))
            }
            assertEquals(false, result.opt("ok"))
            assertEquals("not_approved", result.optString("error"))
        } finally {
            VoiceV4RelayTestFixtures.clear()
        }
    }

    /** B6 §3: when no node may be used (both mailboxes excluded, or the caller's route unreadable), nothing is created or announced. */
    @Test fun noUsableNodeMeansNoCreateAndNoAccept() {
        val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val api = FakeApi(sample)
        val coordinator = VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next, { null })
        assertNull(coordinator.build(call, now) { true })
        // S4 order: the relay table is taken first, so no channel is generated and nothing needs forgetting.
        assertEquals(0, api.prepared)
        assertEquals(0, api.created)
        assertEquals("channel", coordinator.lastFailureClass)
        assertEquals(emptySet<String>(), api.forgotten.toSet())
    }

    /** Builds a callee accept for the vector's incoming offer, with a usable relay pair. Returns the pieces the cases need. */
    private fun acceptRig(api: FakeApi): Triple<VoiceV4CalleeAccept, VoiceV4BridgeLedger.Call, List<String>> {
        val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val coordinator = VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next,
            { _ -> "RELAYA" to "RELAYB" })
        return Triple(coordinator, call, sids)
    }

    /** Create fails after both keys exist: both generated keys are forgotten and no accept is announced. */
    @Test fun createFailureAfterBothKeysForgetsBoth() {
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val api = FakeApi(sample)
        api.failCreate = true
        val (coordinator, call, sids) = acceptRig(api)
        assertNull(coordinator.build(call, now) { true })
        assertEquals(2, api.prepared)
        assertEquals(sids.toSet(), api.forgotten.toSet())
        assertEquals("channel", coordinator.lastFailureClass)
    }

    /** The second key fails: the first key generated for this attempt is forgotten as well. */
    @Test fun secondKeyFailureForgetsTheFirstKey() {
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val api = FakeApi(sample, failSid = sids[1])
        val (coordinator, call, _) = acceptRig(api)
        assertNull(coordinator.build(call, now) { true })
        assertEquals(0, api.created)
        assertTrue(api.forgotten.contains(sids[0]))
    }

    private inner class FakeApi(private val sample: JSONObject, private val failSid: String? = null) : VoiceV4CalleeAccept.Api {
        val forgotten = ArrayList<String>()
        val relayPairs = ArrayList<Pair<String, String>>()
        var created = 0
        var prepared = 0
        var failCreate = false
        override fun prepare(sid: String): JSONObject {
            prepared++
            if (sid == failSid) return JSONObject().put("ok", false).put("error", "keygen_failed")
            val role = if (sid == sample.getJSONObject("ev").getString("sid")) "ev" else "eV"
            return JSONObject().put("ok", true).put("channel", JSONObject(sample.getJSONObject(role).toString()).apply {
                remove("auth")
                remove("relay")
                remove("relayArmor")
            })
        }
        override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                            nowMs: Long, notAfter: Long): JSONObject {
            created++
            relayPairs.add(evRelay to eVRelay)
            if (failCreate) return JSONObject().put("ok", false).put("error", "channel")
            // Replays the accept vector; offerSigSha256 must match VoiceV4AcceptFactory (not a stale r4 field).
            return JSONObject().put("ok", true).put("accept", JSONObject(sample.toString()))
                .put("offerSigSha256", VoiceV4AcceptFactory.offerSigSha256(offer))
        }
        override fun forget(sid: String) { forgotten.add(sid) }
    }
}
