package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

class VoiceV4BridgeActionTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()
    private val wire by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json")).bufferedReader().readText()) }
    private val now = 1796256002000L

    // SDK equivalent: VoiceV4WireVectorTest.kt:21-29,32-50.
    @Test fun acceptCommandEchoesGenerationOnlyAfterOriginalOfferAndSdkVerification() {
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val caller = offer.getString("from")
        ledger.setRuntimeReady(caller, true)
        val call = checkNotNull(ledger.openCaller(caller, offer, now))
        val args = JSONObject().put("eoa", caller).put("callId", call.callId)
            .put("sessionId", call.sessionId).put("generation", call.generation)
            .put("offer", offer).put("accept", accept)
        val reply = VoiceV4BridgeAction.answer("voiceV4AcceptReceived", 11L, args, ledger, now)
        assertEquals(true, reply.getBoolean("ok"))
        assertEquals(call.generation, reply.getString("generation"))
        assertEquals("verified_accept", reply.getJSONObject("result").getString("phase"))
        assertEquals("replayed_accept", VoiceV4BridgeAction.answer("voiceV4AcceptReceived", 12L, args, ledger, now)
            .getString("error"))
        args.put("generation", "0".repeat(32))
        assertEquals("stale_generation", VoiceV4BridgeAction.answer("voiceV4AcceptReceived", 13L, args, ledger, now)
            .getString("error"))
    }

    @Test fun hangupCannotAcquireAFalsePositiveOrAFalseDuplicateFromTheSdkRequestGate() {
        val offer = wire.getJSONObject("offer")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val caller = offer.getString("from")
        ledger.setRuntimeReady(caller, true)
        val call = checkNotNull(ledger.openCaller(caller, offer, now))
        val args = JSONObject().put("eoa", caller).put("callId", call.callId)
            .put("sessionId", call.sessionId).put("generation", call.generation)
        val first = VoiceV4BridgeAction.answer("voiceV4Hangup", 21L, args, ledger, now)
        assertEquals(false, first.getBoolean("ok"))
        assertEquals("runtime_unavailable", first.getString("error"))
        assertEquals(call.generation, first.getString("generation"))
        assertEquals("runtime_unavailable",
            VoiceV4BridgeAction.answer("voiceV4Hangup", 21L, args, ledger, now).getString("error"))
    }
}
