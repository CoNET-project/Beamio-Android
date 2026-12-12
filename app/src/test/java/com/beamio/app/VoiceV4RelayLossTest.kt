package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Relay handle loss (F7): choose, listen and re-sign only before this side has announced; after that the call ends. */
class VoiceV4RelayLossTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private class Fake(
        private val choices: MutableList<String>,
        private val failListenOn: MutableSet<String> = mutableSetOf(),
    ) : VoiceV4CallRuntime.Port {
        val listened = ArrayList<Pair<String, String>>()
        val relayFailed = HashMap<String, () -> Unit>()
        val chooseCalls = ArrayList<Set<String>>()
        val cancels = ArrayList<String>()
        val terminals = ArrayList<String>()
        var activeCount = 0
        override fun choose(exclude: Set<String>): String? {
            chooseCalls.add(exclude)
            return choices.firstOrNull { it !in exclude }
        }
        override fun isKnown(relay: String) = relay.startsWith("TESTRELAY") || relay.length == 16
        override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                            onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit,
                            onBlob: (ByteArray) -> Unit): Boolean {
            if (nextPay(false) == null) return false
            if (relay in failListenOn) return false
            listened.add(sid to relay)
            relayFailed[sid] = onRelayFailed
            onReady()
            return true
        }
        override fun cancel(sid: String) { cancels.add(sid) }
        override fun send(sid: String, relay: String, literal: ByteArray) = VoiceV4RelayReply.Accepted
        override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = { _ -> }
        override fun media(kind: Int, payload: ByteArray) = Unit
        override fun active() { activeCount++ }
        override fun terminal(cause: String) { terminals.add(cause) }
        override fun close() = Unit
    }

    private val NOW = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        .getJSONObject("offer").getLong("createdAt") + 2_000L

    private fun wire(): Pair<JSONObject, JSONObject> {
        val w = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        return w.getJSONObject("offer") to w.getJSONObject("accept")
    }

    /** Callee own receive keyIDs from fixture accept relayArmor (Port/listen identity). */
    private fun acceptRelayKeyIds(): Pair<String, String> {
        val accept = wire().second
        return checkNotNull(VoiceV4RelayKeyIds.of(accept.getJSONObject("ev").getString("relayArmor"))) to
            checkNotNull(VoiceV4RelayKeyIds.of(accept.getJSONObject("eV").getString("relayArmor")))
    }

    private fun caller(port: Fake, handleLost: () -> Unit = {}): VoiceV4CallRuntime {
        val (offer, accept) = wire()
        return checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), offer.getLong("createdAt") + 2_000L,
            offer.getLong("createdAt"), port, { BeamioNativeEthSigner.signEip191("11".repeat(32), it) },
            { offer.getLong("createdAt") + 2_000L }, onHandleLost = handleLost, admission = VoiceV4RelayTestFixtures.admission()))
    }

    private fun callee(port: Fake, resign: (Map<String, String>) -> Boolean, handleLost: () -> Unit = {},
                       ready: () -> Unit = {}): VoiceV4CallRuntime {
        val (offer, accept) = wire()
        return checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), offer.getLong("createdAt") + 2_000L,
            offer.getLong("createdAt") + 2_000L, port, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) },
            { offer.getLong("createdAt") + 2_000L }, onOwnListensReady = ready, onHandleLost = handleLost,
            onOwnRelaysChanged = resign, admission = VoiceV4RelayTestFixtures.admission()))
    }

    @Test fun callerLossAfterAnnounceEndsConnectionLostOnceWithoutRelayChange() {
        val port = Fake(mutableListOf("TESTRELAY1", "TESTRELAY2"))
        var handleLost = 0
        val rt = caller(port) { handleLost++ }
        assertTrue(rt.start(NOW))
        // Both listens are ready at start, so the ready frames went out and this side has announced its relays.
        port.relayFailed.getValue(port.listened.first().first).invoke()
        assertEquals(listOf("connection_lost"), port.terminals)
        assertEquals(1, handleLost)
        assertEquals(2, port.chooseCalls.size)
        assertEquals(emptyList<String>(), port.cancels)
    }

    @Test fun calleeLossBeforeAcceptReChoosesAndResignsOnce() {
        val (evKey, eVKey) = acceptRelayKeyIds()
        val port = Fake(mutableListOf("TESTRELAY5"), mutableSetOf(evKey))
        val resigned = ArrayList<Map<String, String>>()
        var accepted = 0
        var handleLost = 0
        val rt = callee(port, resign = { resigned.add(it); true }, handleLost = { handleLost++ }, ready = { accepted++ })
        assertTrue(rt.start(NOW))
        assertEquals(1, port.listened.count { it.second == "TESTRELAY5" })
        assertEquals(1, resigned.size)
        assertEquals(mapOf("ev" to "TESTRELAY5", "eV" to eVKey), resigned.single())
        assertEquals(1, accepted)
        assertEquals(emptyList<String>(), port.terminals)
        assertEquals(0, handleLost)
    }

    @Test fun calleeLossAfterAcceptNeverChangesRelay() {
        val port = Fake(mutableListOf("TESTRELAY5"))
        val resigned = ArrayList<Map<String, String>>()
        var handleLost = 0
        val rt = callee(port, resign = { resigned.add(it); true }, handleLost = { handleLost++ })
        assertTrue(rt.start(NOW))
        port.relayFailed.getValue(port.listened.first().first).invoke()
        assertEquals(listOf("connection_lost"), port.terminals)
        assertEquals(1, handleLost)
        assertEquals(emptyList<Map<String, String>>(), resigned)
        assertEquals(0, port.chooseCalls.size)
    }

    @Test fun callerLossBeforeFirstReadyReChoosesItsRelay() {
        val port = Fake(mutableListOf("TESTRELAY1", "TESTRELAY2", "TESTRELAY5"), mutableSetOf("TESTRELAY1"))
        var handleLost = 0
        val rt = caller(port) { handleLost++ }
        assertTrue(rt.start(NOW))
        assertTrue(port.listened.any { it.second == "TESTRELAY5" })
        assertEquals(emptyList<String>(), port.terminals)
        assertEquals(0, handleLost)
    }

    @Test fun noCandidateBeforeAcceptEndsConnectionLostAndNotifiesOnce() {
        val (evKey, eVKey) = acceptRelayKeyIds()
        val port = Fake(mutableListOf(), mutableSetOf(evKey, eVKey))
        var handleLost = 0
        val rt = callee(port, resign = { true }, handleLost = { handleLost++ })
        assertEquals(false, rt.start(NOW))
        assertEquals(listOf("connection_lost"), port.terminals)
        assertEquals(1, handleLost)
    }
}
