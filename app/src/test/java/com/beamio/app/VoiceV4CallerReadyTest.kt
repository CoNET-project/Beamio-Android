package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Ready sends run on a manual executor, so a test decides exactly when each send returns. Nothing here sleeps.
 */
class VoiceV4CallerReadyTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    /** Holds the ready tasks until the test runs them, in submission order. */
    private class ManualReadySender : VoiceV4ReadySender {
        private val tasks = ArrayDeque<() -> Unit>()
        var submitted = 0
        @Synchronized override fun execute(task: () -> Unit) { submitted++; tasks.addLast(task) }
        @Synchronized fun pending(): Int = tasks.size
        @Synchronized fun runOne(): Boolean {
            val next = tasks.removeFirstOrNull() ?: return false
            next()
            return true
        }
        fun runAll() { while (runOne()) Unit }
    }

    /** Listens report ready at once, inside listen; each control send is recorded and accepted. */
    private class ReadyPort : VoiceV4CallRuntime.Port {
        val sendsBySid = ConcurrentHashMap<String, Int>()
        val terminals = ArrayList<String>()
        var active = 0
        override fun choose(exclude: Set<String>): String? = null
        override fun isKnown(relay: String): Boolean = true
        override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                            onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit,
                            onBlob: (ByteArray) -> Unit): Boolean {
            onReady()
            return true
        }
        override fun cancel(sid: String) = Unit
        override fun sendControl(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply {
            sendsBySid.merge(sid, 1, Int::plus)
            return VoiceV4RelayReply.Accepted
        }
        override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply = VoiceV4RelayReply.Accepted
        override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = null
        override fun active() { active++ }
        override fun terminal(cause: String) { terminals.add(cause) }
        override fun close() = Unit
    }

    private fun caller(port: ReadyPort, sender: VoiceV4ReadySender, now: Long, offer: JSONObject, accept: JSONObject): VoiceV4CallRuntime =
        checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), port,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now },
            admission = VoiceV4RelayTestFixtures.admission(), readySender = sender))

    private fun vector(): Pair<JSONObject, JSONObject> {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        return wire.getJSONObject("offer") to wire.getJSONObject("accept")
    }

    private fun peerSids(accept: JSONObject) = listOf(accept.getJSONObject("ev").getString("sid"), accept.getJSONObject("eV").getString("sid"))

    /** A tick that overlaps the first round finds both frames in flight and queues nothing; each peer frame is sent once. */
    @Test fun overlappingReadyRoundsSendEachPeerFrameOnce() {
        val (offer, accept) = vector()
        val now = offer.getLong("createdAt") + 2_000L
        val port = ReadyPort()
        val sender = ManualReadySender()
        val caller = caller(port, sender, now, offer, accept)
        assertTrue(caller.start(now))
        assertEquals("start queues one send per peer frame", 2, sender.pending())
        caller.tick(now + 1_000L)
        assertEquals("a tick during the first round queues nothing", 2, sender.submitted)
        sender.runAll()
        peerSids(accept).forEach { assertEquals(1, port.sendsBySid[it]) }
    }

    /**
     * One send that never returns must not hold the call: start has returned, and a tick past the deadline, a receive and a
     * terminal all complete while that send is still pending. The stuck result, once it arrives, only clears its marker.
     */
    @Test fun stuckReadySendDoesNotBlockStartTickOrTerminal() {
        val (offer, accept) = vector()
        val now = offer.getLong("createdAt") + 2_000L
        val port = ReadyPort()
        val sender = ManualReadySender()
        val caller = caller(port, sender, now, offer, accept)
        val startDone = java.util.concurrent.CompletableFuture.supplyAsync { caller.start(now) }
        assertTrue("start must return while sends are queued", startDone.get(5, TimeUnit.SECONDS))
        assertEquals(2, sender.pending())
        // One send completes, the other stays pending forever in this test.
        assertTrue(sender.runOne())
        val tickDone = java.util.concurrent.CompletableFuture.runAsync { caller.tick(now + 61_000L) }
        tickDone.get(5, TimeUnit.SECONDS)
        assertEquals(listOf("connection_lost"), port.terminals)
        assertFalse("the call is not active without both outbound accepts", port.active > 0)
        // The late result of the stuck send arrives after the terminal: it only settles its own marker, no second terminal.
        sender.runAll()
        assertEquals(listOf("connection_lost"), port.terminals)
    }
}
