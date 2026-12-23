package com.beamio.app

import network.conet.chat.VoiceV4AcceptFactory
import org.json.JSONObject
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RULING-H46-B1-r3 item 4: the accept waits for the key verdict before it creates the accept. Behaviour through
 * VoiceV4CalleeAccept.build; removing the verdict wiring makes create run before the verdict and this test red.
 */
class H46AcceptVerdictWiringTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()
    private val vector by lazy { org.json.JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/lifecycle/native-bridge-r4.json"))
        .bufferedReader().readText()) }
    private val wire by lazy { org.json.JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        .bufferedReader().readText()) }
    private val now = 1796256001000L

    private inner class RecordingApi(private val sample: JSONObject, private val verdictFlipped: AtomicBoolean) : VoiceV4CalleeAccept.Api {
        var createdBeforeVerdict = false
        var created = 0
        override fun prepare(sid: String): JSONObject {
            val role = if (sid == sample.getJSONObject("ev").getString("sid")) "ev" else "eV"
            return JSONObject().put("ok", true).put("channel", JSONObject(sample.getJSONObject(role).toString()).apply {
                remove("auth"); remove("relay"); remove("relayArmor")
            })
        }
        override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                            nowMs: Long, notAfter: Long): JSONObject {
            created++
            if (!verdictFlipped.get()) createdBeforeVerdict = true
            return JSONObject().put("ok", true).put("accept", JSONObject(sample.toString()))
                .put("offerSigSha256", VoiceV4AcceptFactory.offerSigSha256(offer))
        }
        override fun forget(sid: String) {}
    }

    @Test fun theAcceptIsNotCreatedBeforeTheVerdictArrives() {
        val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val a = wire.getJSONObject("accept")
        val armors = a.getJSONObject("ev").getString("relayArmor") to a.getJSONObject("eV").getString("relayArmor")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val flipped = AtomicBoolean(false)
        Thread { Thread.sleep(300L); flipped.set(true) }.apply { isDaemon = true }.start()
        val api = RecordingApi(sample, flipped)
        val sidIter = sids.iterator()
        val accept = VoiceV4CalleeAccept(
            VoiceV4RelayTestFixtures.admission(), ledger, api, { sidIter.next() }, { armors },
            verdictOf = { _, _ -> if (flipped.get()) "pass_match" else null },
        ).build(call, now) { true }
        assertNotNull(accept)
        assertTrue("the create ran after the verdict arrived", api.created == 1 && !api.createdBeforeVerdict)
    }

    /** Source check only: the production session gives the accept the recorded verdict. Removing that line is red here. */
    @Test fun theProductionAcceptReadsTheColdVerdictRecord() {
        val activity = java.io.File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        val host = activity.substringAfter("private val voiceV4: VoiceV4HostSession by lazy").substringBefore("VoiceV4AnswerIntent(")
        assertTrue(host.contains("verdictOf = { callId, sessionId -> VoiceV4ColdOffer.verdictOf(callId, sessionId) }"))
    }
}
