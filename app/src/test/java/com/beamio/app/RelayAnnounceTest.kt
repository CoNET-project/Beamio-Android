package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import java.io.File

/**
 * Relay announce, shell side (protocol §5, §6, use cases §2). Source-wiring cases read the production text; runtime cases
 * drive two real [VoiceV4CallRuntime]s through a bus that controls when each own listen reports voice_ready.
 */
class RelayAnnounceTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private fun src(name: String) = File("src/main/java/com/beamio/app/$name").readText()

    private fun vectorOffer(): JSONObject = JSONObject(checkNotNull(javaClass.classLoader
        ?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())


    /** Two-side bus. [syncReady] = true fires each listen's ready inside listen; false lets the test fire it later. */
    private class Bus(private val syncReady: Boolean) {
        val inbound = HashMap<String, (ByteArray) -> Unit>()
        val pendingReady = HashMap<String, () -> Unit>()

        inner class End : VoiceV4CallRuntime.Port {
            var sends = 0
            val terminals = ArrayList<String>()
            val ownSids = ArrayList<String>()
            override fun choose(exclude: Set<String>): String? = listOf("TESTRELAY1", "TESTRELAY2").firstOrNull { it !in exclude }
            override fun isKnown(relay: String): Boolean = relay.startsWith("TESTRELAY") || relay.length == 16
            override fun cancel(sid: String) = Unit
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
            val pay = nextPay(false) ?: return false
                ownSids.add(sid)
                inbound[sid] = onBlob
                if (syncReady) onReady() else pendingReady[sid] = onReady
                return true
            }
            override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply {
                sends++
                val receive = inbound[sid] ?: return VoiceV4RelayReply.TargetMissing
                receive(literal.copyOfRange(36, literal.size))
                return VoiceV4RelayReply.Accepted
            }
            override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit) = { send(sid, relay, it) }
            override fun media(kind: Int, payload: ByteArray) = Unit
            override fun active() = Unit
            override fun terminal(cause: String) { terminals.add(cause) }
            override fun close() { ownSids.forEach(inbound::remove) }
        }

        fun fireReady(sids: List<String>) { sids.forEach { pendingReady.remove(it)?.invoke() } }
    }

    private fun runtime(offer: JSONObject, accept: JSONObject, eoa: String, now: Long, port: VoiceV4CallRuntime.Port,
                        key: String, startedAt: Long = offer.getLong("createdAt")): VoiceV4CallRuntime =
        checkNotNull(VoiceV4CallRuntime.create(offer, accept, eoa, now, startedAt, port,
            { BeamioNativeEthSigner.signEip191(key, it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))

    // Red at the start commit: the accept was emitted before the transport (listen) started.
    @Test fun b6_accept_after_listen() {
        val host = src("VoiceV4HostSession.kt")
        val a = host.indexOf("\"voiceV4ResumeAnswer\" -> platform.work")
        val b = host.indexOf("\"voiceV4AcceptReceived\" -> startTransport(item)")
        assertTrue("resume branch not found", a >= 0 && b > a)
        val resume = host.substring(a, b)
        assertFalse("accept must not be emitted before both own listens are ready", resume.contains("platform.event(event)"))
        assertTrue("accept is held as pending", resume.contains("item.pendingAccept = event"))
        assertTrue("the runtime's both-listens callback emits the pending accept",
            host.contains("onOwnListensReady = { emitPendingAccept(item) }"))
    }

    // Red at the start commit: the callee sent its ready to the caller before the caller's ready had been verified.
    @Test fun b6_callee_waits() {
        val offer = vectorOffer().getJSONObject("offer")
        val accept = vectorOffer().getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val bus = Bus(syncReady = false)
        val callerPort = bus.End()
        val calleePort = bus.End()
        val caller = runtime(offer, accept, offer.getString("from"), now, callerPort, "11".repeat(32), now)
        val callee = runtime(offer, accept, offer.getString("to"), now, calleePort, "22".repeat(32), now)
        assertTrue(caller.start(now))
        assertTrue(callee.start(now))
        bus.fireReady(calleePort.ownSids)
        assertEquals("callee sends no ready before the caller's ready is verified", 0, calleePort.sends)
        bus.fireReady(callerPort.ownSids)
        now += 1_000L
        caller.tick(now)
        callee.tick(now)
        assertTrue("callee sends its ready after the caller's ready arrived", calleePort.sends > 0)
    }

    // Guard: the caller's first ready waits until both of its own listens are ready (relay announce §5.3). Holds at the start commit.
    @Test fun b6_caller_ready_after_listen() {
        val offer = vectorOffer().getJSONObject("offer")
        val accept = vectorOffer().getJSONObject("accept")
        val now = offer.getLong("createdAt") + 2_000L
        val bus = Bus(syncReady = false)
        val callerPort = bus.End()
        val caller = runtime(offer, accept, offer.getString("from"), now, callerPort, "11".repeat(32), now)
        assertTrue(caller.start(now))
        bus.fireReady(listOf(callerPort.ownSids[0]))
        assertEquals("one own listen is not enough", 0, callerPort.sends)
        bus.fireReady(listOf(callerPort.ownSids[1]))
        assertTrue("both own listens ready: the caller's ready goes out", callerPort.sends > 0)
    }

    // Guard: a call that never gets the peer's ready ends at the 60 s start-based deadline and does not reconnect (relay announce §5.5, §7).
    @Test fun b6_deadline_ends_call() {
        val offer = vectorOffer().getJSONObject("offer")
        val accept = vectorOffer().getJSONObject("accept")
        val now = offer.getLong("createdAt") + 2_000L
        val bus = Bus(syncReady = true)
        val calleePort = bus.End()
        val callee = runtime(offer, accept, offer.getString("to"), now, calleePort, "22".repeat(32), offer.getLong("createdAt"))
        assertTrue(callee.start(now))
        callee.tick(offer.getLong("createdAt") + 60_000L)
        assertEquals(listOf("connection_lost"), calleePort.terminals)
    }
}
