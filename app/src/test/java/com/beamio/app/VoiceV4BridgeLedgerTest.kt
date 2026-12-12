package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

class VoiceV4BridgeLedgerTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()
    private val wire by lazy { JSONObject(checkNotNull(
        javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json")
    ).bufferedReader().readText()) }
    private val offer get() = JSONObject(wire.getJSONObject("offer").toString())
    private val accept get() = JSONObject(wire.getJSONObject("accept").toString())
    private val now = 1796256002000L

    @Test fun callerRequiresRuntimeAndOriginalOfferBeforeAccept() {
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val original = offer
        val caller = original.getString("from")
        assertNull(ledger.openCaller(caller, original, now))
        ledger.setRuntimeReady(caller, true)
        val call = checkNotNull(ledger.openCaller(caller, original, now))
        assertEquals(32, call.generation.length)
        ledger.setRuntimeReady(caller, false)
        assertEquals("runtime_unavailable", ledger.acceptReceived(call, original, accept, now + 1))
        ledger.setRuntimeReady(caller, true)
        assertEquals("stale_generation", ledger.acceptReceived(call, original, accept, now + 1))
        val reopened = checkNotNull(ledger.openCaller(caller, original, now + 1))
        assertNotEquals(call.generation, reopened.generation)
        assertNull(ledger.acceptReceived(reopened, original, accept, now + 1))
        assertEquals("replayed_accept", ledger.acceptReceived(reopened, original, accept, now + 1))
    }

    @Test fun callerRejectsAlteredOfferAndOtherGeneration() {
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val original = offer
        val caller = original.getString("from")
        ledger.setRuntimeReady(caller, true)
        val call = checkNotNull(ledger.openCaller(caller, original, now))
        val changed = offer.put("codec", "changed")
        assertEquals("offer_mismatch", ledger.acceptReceived(call, changed, accept, now + 1))
        val other = call.copy(generation = "0".repeat(32))
        assertEquals("stale_generation", ledger.acceptReceived(other, original, accept, now + 1))
        assertNull(ledger.acceptReceived(call, original, accept, now + 1))
    }

    @Test fun terminalIsOnceAndReloadInvalidatesOldGeneration() {
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val original = offer
        val caller = original.getString("from")
        ledger.setRuntimeReady(caller, true)
        val call = checkNotNull(ledger.openCaller(caller, original, now))
        assertTrue(ledger.terminal(call, "authenticated_peer_end"))
        assertFalse(ledger.terminal(call, "authenticated_peer_end"))
        ledger.invalidateRuntime()
        assertFalse(ledger.terminal(call, "local_hangup"))
        assertNull(ledger.openCaller(caller, original, now))
    }

    @Test fun acknowledgementsEchoOnlyTheLiveGeneration() {
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val original = offer
        val caller = original.getString("from")
        ledger.setRuntimeReady(caller, true)
        val call = checkNotNull(ledger.openCaller(caller, original, now))
        val args = JSONObject().put("eoa", caller).put("callId", call.callId)
            .put("sessionId", call.sessionId).put("generation", call.generation)
        assertTrue(ledger.matches(call, args))
        assertTrue(ledger.bindRequest(call, 11L, "voiceV4AcceptReceived"))
        val ack = checkNotNull(ledger.ack(call, 11L, JSONObject().put("phase", "verified_accept")))
        assertEquals(call.generation, ack.getString("generation"))
        assertTrue(ledger.acceptAck(call, ack, "voiceV4AcceptReceived"))
        assertFalse(ledger.acceptAck(call, ack, "voiceV4AcceptReceived"))
        ledger.invalidateRuntime()
        ledger.setRuntimeReady(caller, true)
        val newCall = checkNotNull(ledger.openCaller(caller, original, now))
        assertNotEquals(call.generation, newCall.generation)
        assertFalse(ledger.matches(newCall, args))
        assertFalse(ledger.acceptAck(newCall, ack, "voiceV4AcceptReceived"))
    }

    @Test fun r6HostRequestsAreUniqueWithinTheCurrentWebViewGeneration() {
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val original = offer
        val caller = original.getString("from")
        ledger.setRuntimeReady(caller, true)
        assertTrue(ledger.reserveCreateRequest(301L))
        assertFalse(ledger.reserveCreateRequest(301L))
        val call = checkNotNull(ledger.openCaller(caller, original, now))
        assertTrue(ledger.bindRequest(call, 302L, "voiceV4DecryptInner"))
        assertFalse(ledger.bindRequest(call, 302L, "voiceV4DecryptInner"))
        assertFalse(ledger.bindRequest(call, 302L, "voiceV4AcceptReceived"))
        assertEquals(call.generation, checkNotNull(ledger.ack(call, 302L,
            JSONObject().put("plaintext", "test"))).getString("generation"))
        ledger.invalidateRuntime()
        assertFalse(ledger.bindRequest(call, 303L, "voiceV4DecryptInner"))
        ledger.setRuntimeReady(caller, true)
        assertTrue(ledger.reserveCreateRequest(301L))
    }
}
