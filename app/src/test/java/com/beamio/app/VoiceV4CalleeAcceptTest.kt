package com.beamio.app

import network.conet.chat.VoiceV4AcceptFactory
import network.conet.chat.nativekey.Eip191Signer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceV4CalleeAcceptTest {
    private val vector by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/lifecycle/native-bridge-r4.json"))
        .bufferedReader().readText()) }
    private val now = 1796256001000L

    @Test fun signedAcceptIsRetainedOnceAndOldGenerationCannotReissueIt() {
        val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
        val sample = vector.getJSONObject("acceptReady").getJSONObject("payload").getJSONObject("accept")
        val ledger = VoiceV4BridgeLedger()
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val api = FakeApi(sample)
        val coordinator = VoiceV4CalleeAccept(ledger, api, sids.iterator()::next)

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
        val ledger = VoiceV4BridgeLedger()
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val api = FakeApi(sample, failSid = sids[1])
        assertNull(VoiceV4CalleeAccept(ledger, api, sids.iterator()::next).build(call, now) { true })
        assertEquals(sids.toSet(), api.forgotten.toSet())
        assertEquals(0, api.created)
    }

    private class FakeApi(private val sample: JSONObject, private val failSid: String? = null) : VoiceV4CalleeAccept.Api {
        val forgotten = ArrayList<String>()
        var created = 0
        override fun prepare(sid: String): JSONObject {
            if (sid == failSid) return JSONObject().put("ok", false).put("error", "keygen_failed")
            val role = if (sid == sample.getJSONObject("ev").getString("sid")) "ev" else "eV"
            return JSONObject().put("ok", true).put("channel", JSONObject(sample.getJSONObject(role).toString()).apply {
                remove("auth")
            })
        }
        override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, nowMs: Long,
                            notAfter: Long): JSONObject {
            created++
            return VoiceV4AcceptFactory.create(offer, ev, eV, offer.getString("to"), nowMs,
                notAfter, 0, 0) { Eip191Signer.sign(ByteArray(32) { 0x22 }, it.toByteArray(Charsets.UTF_8)) }
        }
        override fun forget(sid: String) { forgotten.add(sid) }
    }
}
