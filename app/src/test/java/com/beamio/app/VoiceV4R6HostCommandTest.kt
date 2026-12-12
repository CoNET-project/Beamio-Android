package com.beamio.app

import network.conet.chat.nativekey.Eip191Signer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

class VoiceV4R6HostCommandTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private val now = 1796256001000L
    private val wire by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        .bufferedReader().readText()) }
    private val pgp by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/ephemeral/pgp-cross-language.json"))
        .bufferedReader().readText()) }

    private fun offerRelays(sample: JSONObject): Pair<String, String> =
        sample.getJSONObject("cv").getString("relayArmor") to sample.getJSONObject("cV").getString("relayArmor")

    @Test fun hostSignsWholeOfferAndRetainsOnlyThisCallsPreparedSids() {
        val sample = wire.getJSONObject("offer")
        val account = sample.getString("from")
        val peer = sample.getString("to")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission()).apply { setRuntimeReady(account, true) }
        val ids = listOf("a".repeat(32), "b".repeat(32), "c".repeat(32), "d".repeat(32))
        val api = FakeOfferApi(sample)
        val built = checkNotNull(VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger, api, ids.iterator()::next)
            .create(account, peer, now, offerRelays(sample)))
        assertEquals(ids[0], built.second.getString("callId"))
        assertEquals(ids[1], built.second.getString("sessionId"))
        assertEquals(ids[2], built.second.getJSONObject("cv").getString("sid"))
        assertNull(VoiceV4RelayTestFixtures.admission().offerError(built.second, peer, now))
        assertEquals(built.second.getString("sig"), ledger.retainedOffer(built.first)?.getString("sig"))
        assertTrue(api.forgotten.isEmpty())
    }

    @Test fun failedOfferForgetsBothLocalSidsAndNeverOpensLedger() {
        val sample = wire.getJSONObject("offer")
        val account = sample.getString("from")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission()).apply { setRuntimeReady(account, true) }
        val ids = listOf("a".repeat(32), "b".repeat(32), "c".repeat(32), "d".repeat(32))
        val api = FakeOfferApi(sample, failSign = true)
        assertNull(VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger, api, ids.iterator()::next)
            .create(account, sample.getString("to"), now, offerRelays(sample)))
        assertEquals(ids.drop(2).toSet(), api.forgotten.toSet())
    }

    @Test fun encryptedRecipientSelectsExactlyOneRetainedCallerSid() {
        val offer = JSONObject(wire.getJSONObject("offer").toString())
        val cases = pgp.getJSONArray("cases")
        for (i in 0..1) {
            val row = cases.getJSONObject(i)
            offer.getJSONObject(row.getString("role")).put("tempPgpArmor", row.getString("publicKey"))
            offer.getJSONObject(row.getString("role")).put("tempPgpFpr", row.getString("fingerprint"))
        }
        assertEquals(offer.getJSONObject("cv").getString("sid"),
            VoiceV4InnerDecrypt.selectSid(offer, cases.getJSONObject(0).getString("armor")))
        assertEquals(offer.getJSONObject("cV").getString("sid"),
            VoiceV4InnerDecrypt.selectSid(offer, cases.getJSONObject(1).getString("armor")))
        assertNull(VoiceV4InnerDecrypt.selectSid(offer, "bad armor"))
    }

    @Test fun r5ProtectedAcceptFixtureSelectsItsDeclaredOriginalCallerSid() {
        val vector = JSONObject(checkNotNull(javaClass.classLoader
            ?.getResourceAsStream("voice-v4/vectors/lifecycle/native-bridge-r5.json"))
            .bufferedReader().readText())
        val offer = vector.getJSONObject("caller").getJSONObject("ack").getJSONObject("result").getJSONObject("offer")
        val protected = vector.getJSONObject("decrypt")
        val armor = protected.getJSONObject("payload").getString("armor")
        assertEquals(protected.getString("selectedSid"), VoiceV4InnerDecrypt.selectSid(offer, armor))
    }

    private class FakeOfferApi(private val sample: JSONObject, private val failSign: Boolean = false) : VoiceV4CallerOffer.Api {
        val forgotten = ArrayList<String>()
        private var prepared = 0
        private var signed = 0
        override fun prepare(sid: String): JSONObject {
            val role = if (prepared++ == 0) "cv" else "cV"
            return JSONObject().put("ok", true).put("channel", JSONObject(sample.getJSONObject(role).toString())
                .put("sid", sid).apply { remove("auth") })
        }
        override fun sign(eoa: String, canonical: String): String? = if (failSign && ++signed == 3) null
            else Eip191Signer.sign(ByteArray(32) { 0x11 }, canonical.toByteArray(Charsets.UTF_8))
        override fun forget(sid: String) { forgotten.add(sid) }
    }
}
