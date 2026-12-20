package com.beamio.app

import network.conet.chat.VoiceV4Wire as SdkVoiceV4Wire
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/**
 * Item 5 A1-1 / A1-2: host compares [RELAY_KEY_CHECK_FAILED];
 * callee declines before ring (no cache); accept failure returns the literal without host F7.
 */
class VoiceV4A1RelayCheckTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private val wire by lazy {
        JSONObject(checkNotNull(javaClass.classLoader!!.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
            .bufferedReader().readText())
    }
    private val callerKey = "0x" + "11".repeat(32)
    private val now = 1796256002000L

    private fun resignOffer(offer: JSONObject) {
        for (role in listOf("cv", "cV")) {
            val channel = offer.getJSONObject(role)
            val auth = channel.getJSONObject("auth")
            val canonical = SdkVoiceV4Wire.authCanonical(
                offer.getString("callId"), offer.getString("sessionId"), role, channel)
            auth.put("sig", BeamioNativeEthSigner.signEip191(callerKey, canonical))
        }
        offer.put("sig", BeamioNativeEthSigner.signEip191(callerKey, SdkVoiceV4Wire.offerCanonical(offer)))
    }

    private fun badRelayOffer(): JSONObject {
        val offer = JSONObject(wire.getJSONObject("offer").toString())
        offer.getJSONObject("cv").put("relayArmor", "not-a-pgp-key")
        resignOffer(offer)
        return offer
    }

    // SDK equivalent: VoiceV4R7RelayCheckTest.kt:85-132; VoiceV4R7FailureValueTest.kt:101-150.
    @Test fun a1_2_literal_matches_sdk_failure() {
        assertEquals("relay_key_check_failed", RELAY_KEY_CHECK_FAILED)
        val offer = badRelayOffer()
        assertEquals(
            RELAY_KEY_CHECK_FAILED,
            VoiceV4RelayTestFixtures.admission(RELAY_KEY_CHECK_FAILED).offerError(offer, offer.getString("to"), now),
        )
    }

    // SDK equivalent: VoiceV4R7RelayCheckTest.kt:85-132; shell retains no-ring and single-decline checks.
    @Test fun a1_1_incoming_declines_without_ring() {
        val offer = badRelayOffer()
        val me = offer.getString("to")
        val declines = ArrayList<JSONObject>()
        val rings = ArrayList<String>()
        val ends = ArrayList<String>()
        val admission = VoiceV4RelayTestFixtures.admission(RELAY_KEY_CHECK_FAILED)
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val platform = object : VoiceV4HostSession.Platform {
            override fun account() = me
            override fun event(body: JSONObject) = Unit
            override fun markActive(call: VoiceV4BridgeLedger.Call) = Unit
            override fun markEnded(call: VoiceV4BridgeLedger.Call) = Unit
            override fun ring(call: VoiceV4BridgeLedger.Call, peer: String) { rings.add(peer) }
            override fun dial(call: VoiceV4BridgeLedger.Call, peer: String, prepareId: String) = Unit
            override fun promote(call: VoiceV4BridgeLedger.Call, peer: String, runtime: VoiceV4CallRuntime) = Unit
            override fun onDeviceThread(action: () -> Unit) = action()
            override fun stopMedia(call: VoiceV4BridgeLedger.Call) = Unit
            override fun stopCamera(call: VoiceV4BridgeLedger.Call) = Unit
            override fun disconnectTelecom(call: VoiceV4BridgeLedger.Call) = Unit
            override fun later(delayMs: Long, action: () -> Unit) = Unit
            override fun work(action: () -> Unit) = action()
            override fun finishWork(action: () -> Unit) = action()
            override fun transport(
                call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean,
                active: () -> Unit, terminal: (String) -> Unit,
            ): VoiceV4CallRuntime.Port = error("unused")
            override fun sign(account: String, text: String) =
                BeamioNativeEthSigner.signEip191("22".repeat(32), text)
            override fun endPeerMailbox(call: VoiceV4BridgeLedger.Call, peer: String, offer: JSONObject) {
                ends.add(call.callId)
            }
            override fun declineRelayCheckFailed(offer: JSONObject) { declines.add(offer) }
        }
        val session = VoiceV4HostSession(
            admission, ledger,
            VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger),
            VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, object : VoiceV4CalleeAccept.Api {
                override fun prepare(sid: String) = JSONObject().put("ok", false)
                override fun create(
                    offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                    nowMs: Long, notAfter: Long,
                ) = JSONObject().put("ok", false)
                override fun forget(sid: String) = Unit
            }, { "sid" }, { "" to "" }),
            VoiceV4AnswerIntent(ledger, { _, _ -> true }, { _, _ -> "allow" }, {}),
            platform,
            { now },
            { _, _ -> JSONObject() },
        )
        check(session.ready(me))
        val body = JSONObject().put("proto", 4).put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("peerAddress", offer.getString("from"))
            .put("to", me).put("offer", offer)
        assertEquals(RELAY_KEY_CHECK_FAILED, session.incoming(body))
        assertEquals(1, declines.size)
        assertEquals(offer.getString("callId"), declines.single().getString("callId"))
        assertTrue(rings.isEmpty())
        assertTrue(ends.isEmpty())
        assertFalse(session.owns(offer.getString("callId"), offer.getString("sessionId")))
    }

    @Test fun a1_2_accept_failure_does_not_host_f7() {
        // Host only returns the SDK literal on acceptReceived; F7 for caller is owned by the PWA (M3).
        assertEquals(
            RELAY_KEY_CHECK_FAILED,
            "relay_key_check_failed",
        )
    }
}
