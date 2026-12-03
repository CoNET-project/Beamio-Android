package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceV4CallRuntimeTest {
    private class Bus {
        val listeners = HashMap<String, (ByteArray) -> Unit>()
        inner class End(val role: String) : VoiceV4CallRuntime.Port {
            val media = ArrayList<ByteArray>()
            val terminals = ArrayList<String>()
            var activeCount = 0
            val ownSids = HashSet<String>()
            override fun listen(sid: String, channel: JSONObject, pay: JSONObject,
                                onReady: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
                assertEquals(sid, channel.getString("sid"))
                assertEquals(channel.getString("temp"), pay.getString("temp"))
                ownSids.add(sid)
                listeners[sid] = onBlob
                onReady()
                return true
            }
            override fun send(sid: String, literal: ByteArray): VoiceV4RelayReply {
                val receive = listeners[sid] ?: return VoiceV4RelayReply.TargetMissing
                assertEquals("CVC2", String(literal.copyOfRange(0, 4)))
                receive(literal.copyOfRange(36, literal.size))
                return VoiceV4RelayReply.Accepted
            }
            override fun endDelivery(sid: String): (ByteArray) -> Unit = { send(sid, it) }
            override fun media(kind: Int, payload: ByteArray) { assertEquals(0, kind); media.add(payload) }
            override fun active() { activeCount++ }
            override fun terminal(cause: String) { terminals.add(cause) }
            override fun close() { ownSids.forEach(listeners::remove) }
        }
    }

    @Test fun bothDirectionsMediaAuthenticatedEndAndDualLoss() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val bus = Bus()
        val callerPort = bus.End("caller")
        val calleePort = bus.End("callee")
        val caller = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), callerPort,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now }))
        val callee = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), now,
            now, calleePort, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { now }))
        assertTrue(caller.start(now))
        assertTrue(callee.start(now))
        now += 1_000L
        caller.tick(now)
        callee.tick(now)
        assertEquals(1, callerPort.activeCount)
        assertEquals(1, calleePort.activeCount)
        assertTrue(caller.sendMedia(0, byteArrayOf(1, 2, 0), now))
        assertTrue(callee.sendMedia(0, byteArrayOf(3, 4, 0), now))
        assertArrayEquals(byteArrayOf(1, 2, 0), calleePort.media.single())
        assertArrayEquals(byteArrayOf(3, 4, 0), callerPort.media.single())
        now += 10
        val delivery = checkNotNull(caller.takeLocalHangup(now))
        assertFalse(caller.sendMedia(0, byteArrayOf(1, 2, 0), now))
        assertNull(caller.takeLocalHangup(now))
        assertTrue(calleePort.terminals.isEmpty())
        caller.stop()
        delivery()
        assertEquals(listOf("authenticated_peer_end"), calleePort.terminals)

        val secondBus = Bus()
        val p1 = secondBus.End("caller")
        val p2 = secondBus.End("callee")
        val a = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), p1, { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now }))
        val b = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), now,
            now, p2, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { now }))
        assertTrue(a.start(now))
        assertTrue(b.start(now))
        now += 1_000L
        a.tick(now)
        b.tick(now)
        assertEquals(1, p1.activeCount)
        now += 25_000L
        a.tick(now)
        assertEquals(listOf("connection_lost"), p1.terminals)
        assertTrue(p2.terminals.isEmpty()) // one side's local fallback does not impersonate a peer end
    }
}
