package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val sends = ArrayList<String>()
        /** Sids whose listen opens without reporting ready, so the side has not announced yet. */
        var suppressReady: (String) -> Boolean = { false }
        /** Test hooks: [chooseEntered] counts down when choose starts; choose then waits on [chooseGate]. */
        var chooseEntered: java.util.concurrent.CountDownLatch? = null
        var chooseGate: java.util.concurrent.CountDownLatch? = null
        var activeCount = 0
        override fun choose(exclude: Set<String>): String? {
            chooseCalls.add(exclude)
            chooseEntered?.countDown()
            chooseGate?.await(5, java.util.concurrent.TimeUnit.SECONDS)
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
            if (!suppressReady(sid)) onReady()
            return true
        }
        override fun cancel(sid: String) { cancels.add(sid) }
        override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply {
            sends.add(sid)
            return VoiceV4RelayReply.Accepted
        }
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
            { offer.getLong("createdAt") + 2_000L }, onHandleLost = handleLost, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
    }

    private fun callee(port: Fake, resign: (Map<String, String>) -> Boolean, handleLost: () -> Unit = {},
                       ready: () -> Unit = {}): VoiceV4CallRuntime {
        val (offer, accept) = wire()
        return checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), offer.getLong("createdAt") + 2_000L,
            offer.getLong("createdAt") + 2_000L, port, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) },
            { offer.getLong("createdAt") + 2_000L }, onOwnListensReady = ready, onHandleLost = handleLost,
            onOwnRelaysChanged = resign, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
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
        // The caller's receive relays come from its offer (cv/cV), so no relay is chosen here at all.
        assertEquals(0, port.chooseCalls.size)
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

    /**
     * The caller never re-chooses its offered relay, and it ends before its first ready: the first listen opens without ready,
     * so the side has not announced, and its loss ends the call with no choice and no ready sent.
     */
    @Test fun callerLossBeforeFirstReadyEndsTheCallWithoutReChoosing() {
        val (offer, _) = wire()
        val firstSid = offer.getJSONObject("cv").getString("sid")
        val port = Fake(mutableListOf("TESTRELAY1", "TESTRELAY2", "TESTRELAY5"))
        port.suppressReady = { it == firstSid }
        var handleLost = 0
        val rt = caller(port) { handleLost++ }
        assertTrue(rt.start(NOW))
        assertTrue("no ready is sent before the loss", port.sends.isEmpty())
        port.relayFailed.getValue(firstSid).invoke()
        assertEquals(listOf("connection_lost"), port.terminals)
        assertEquals(1, handleLost)
        assertEquals(0, port.chooseCalls.size)
        assertTrue("no ready is sent by the ended call", port.sends.isEmpty())
        assertFalse(port.listened.any { it.second == "TESTRELAY5" })
    }

    /**
     * A stuck choice must not hold the call: while the callee's choose waits, another thread's tick and terminal return in
     * bounded time. After the choice is released it neither changes the relay nor re-signs the accept, because the call has ended.
     */
    @Test fun calleeStuckChooseDoesNotBlockTickOrTerminal() {
        val (evKey, _) = acceptRelayKeyIds()
        val (offer, _) = wire()
        val evSid = wire().second.getJSONObject("ev").getString("sid")
        val port = Fake(mutableListOf("TESTRELAY5"))
        port.suppressReady = { it == evSid }
        port.chooseEntered = java.util.concurrent.CountDownLatch(1)
        port.chooseGate = java.util.concurrent.CountDownLatch(1)
        val resigned = ArrayList<Map<String, String>>()
        var handleLost = 0
        val rt = callee(port, resign = { resigned.add(it); true }, handleLost = { handleLost++ })
        assertTrue(rt.start(NOW))
        val lossThread = Thread { port.relayFailed.getValue(evSid).invoke() }.apply { isDaemon = true }
        try {
            lossThread.start()
            assertTrue("the callee's choose must start", port.chooseEntered!!.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val tickThread = Thread { rt.tick(offer.getLong("createdAt") + 70_000L) }.apply { isDaemon = true }
            tickThread.start()
            tickThread.join(3_000)
            assertFalse("tick must return while choose is stuck", tickThread.isAlive)
            assertEquals(listOf("connection_lost"), port.terminals)
        } finally {
            port.chooseGate!!.countDown()
        }
        lossThread.join(3_000)
        assertFalse("the loss path must return after release", lossThread.isAlive)
        assertEquals(listOf("connection_lost"), port.terminals)
        // The deadline ended the call, not a handle loss, so the loss path sends no peer end.
        assertEquals(0, handleLost)
        assertEquals(emptyList<Map<String, String>>(), resigned)
        assertFalse("no relay is listened on after the end", port.listened.any { it.second == "TESTRELAY5" })
        assertTrue(port.cancels.isEmpty())
        assertEquals(evKey, port.listened.first().second)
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
