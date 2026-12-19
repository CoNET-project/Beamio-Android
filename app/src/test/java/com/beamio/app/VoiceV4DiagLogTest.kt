package com.beamio.app

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** ACC-VC201-IMPL I3d: a refused callee accept logs one fixed-field line, class name only. */
class VoiceV4DiagLogTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()
    private val vector by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/lifecycle/native-bridge-r4.json"))
        .bufferedReader().readText()) }
    private val now = 1796256001000L
    private val lines = mutableListOf<String>()

    @Before fun capture() {
        VoiceV4DiagLog.sink = { lines.add(it) }
    }

    @After fun release() {
        VoiceV4DiagLog.sink = {}
    }

    @Test fun unauthorizedAcceptLogsExactlyOneClassLine() {
        val offer = vector.getJSONObject("incoming").getJSONObject("payload").getJSONObject("offer")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val api = object : VoiceV4CalleeAccept.Api {
            override fun prepare(sid: String): JSONObject = error("unused")
            override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                                nowMs: Long, notAfter: Long): JSONObject = error("unused")
            override fun forget(sid: String) = Unit
        }
        assertNull(VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, { "sid" }, { _ -> null })
            .build(call, now) { false })
        assertEquals(listOf("voiceV4 accept rejected class=AUTH_INITIAL"), lines)
    }
}
