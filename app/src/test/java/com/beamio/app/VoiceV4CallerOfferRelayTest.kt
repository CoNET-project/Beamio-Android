package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/**
 * The caller opens its two receive listens on the relays its own offer already announced (channels cv and cV).
 * A relay chosen afresh by the port must not replace them.
 */
class VoiceV4CallerOfferRelayTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    /** Records the relay of every listen and answers [choose] with a relay the offer never announced. */
    private class RecordingPort(private val pick: String) : VoiceV4CallRuntime.Port {
        val listenRelays = HashMap<String, String>()
        val onRelayFailedBySid = HashMap<String, () -> Unit>()
        val terminals = ArrayList<String>()
        var chooseCalls = 0
        override fun choose(exclude: Set<String>): String? {
            chooseCalls++
            return pick
        }
        override fun isKnown(relay: String): Boolean = true
        override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                            onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit,
                            onBlob: (ByteArray) -> Unit): Boolean {
            listenRelays[sid] = relay
            onRelayFailedBySid[sid] = onRelayFailed
            return true
        }
        override fun cancel(sid: String) = Unit
        override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply = VoiceV4RelayReply.Accepted
        override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = null
        override fun active() = Unit
        override fun terminal(cause: String) { terminals.add(cause) }
        override fun close() = Unit
    }

    @Test fun callerListensOnTheRelaysItsOfferAnnounced() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val now = offer.getLong("createdAt") + 2_000L
        val cvKey = checkNotNull(VoiceV4RelayKeyIds.of(offer.getJSONObject("cv").getString("relayArmor")))
        val cVKey = checkNotNull(VoiceV4RelayKeyIds.of(offer.getJSONObject("cV").getString("relayArmor")))
        val port = RecordingPort(pick = "NOT-ANNOUNCED-RELAY")
        val caller = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), port,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now },
            admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(caller.start(now))
        assertEquals(cvKey, port.listenRelays[offer.getJSONObject("cv").getString("sid")])
        assertEquals(cVKey, port.listenRelays[offer.getJSONObject("cV").getString("sid")])
        assertEquals(0, port.chooseCalls)
    }

    /**
     * A caller whose offered receive relay fails does not re-choose it, because a ready naming another
     * key ID would not match the signed offer. The call ends as connection_lost.
     */
    @Test fun callerDoesNotReChooseItsOfferedRelayAfterAFailure() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val now = offer.getLong("createdAt") + 2_000L
        val cvSid = offer.getJSONObject("cv").getString("sid")
        val port = RecordingPort(pick = "NOT-ANNOUNCED-RELAY")
        val caller = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), port,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now },
            admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(caller.start(now))
        val listensBefore = port.listenRelays.size
        port.onRelayFailedBySid.getValue(cvSid).invoke()
        assertEquals(listensBefore, port.listenRelays.size)
        assertFalse(port.listenRelays.containsValue("NOT-ANNOUNCED-RELAY"))
        assertEquals(listOf("connection_lost"), port.terminals)
    }
}
