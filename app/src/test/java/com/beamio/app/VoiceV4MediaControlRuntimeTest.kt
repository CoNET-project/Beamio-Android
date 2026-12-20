package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Runs each inbound task on the calling thread, so the delivery order below is the order of the calls. */
private object MediaControlRuntimeInline : VoiceV4InboundWorker {
    override fun execute(task: () -> Unit) = task()
    override fun shutdown() = Unit
}

/** Port for a two-party call in one process: a send is delivered straight to the receiving side's listener. */
private class MediaControlPort(
    private val knownRelays: List<String>,
    private val listeners: HashMap<String, (ByteArray) -> Unit>,
) : VoiceV4CallRuntime.Port {
    /** In call order: "mark:<seq>" for an audio control mark, "media:<kind>:<seq>" for a delivered media frame. */
    val events = ArrayList<String>()
    val mediaKinds = ArrayList<Int>()
    val sentSids = ArrayList<String>()
    val sentRelays = ArrayList<String>()
    val terminals = ArrayList<String>()
    var activeCount = 0

    override fun choose(exclude: Set<String>): String? = knownRelays.firstOrNull { it !in exclude }
    override fun isKnown(relay: String): Boolean = knownRelays.any { it.equals(relay, ignoreCase = true) }
    override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                        onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
        nextPay(false) ?: return false
        listeners[sid] = onBlob
        onReady()
        return true
    }
    override fun cancel(sid: String) = Unit
    override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply {
        sentSids += sid
        sentRelays += relay
        if (!isKnown(relay)) return VoiceV4RelayReply.TargetMissing
        val receive = listeners[sid] ?: return VoiceV4RelayReply.TargetMissing
        assertEquals("CVC2", String(literal.copyOfRange(0, 4)))
        receive(literal.copyOfRange(36, literal.size))
        return VoiceV4RelayReply.Accepted
    }
    override fun endDelivery(sid: String, relay: String): (ByteArray) -> Unit = { send(sid, relay, it) }
    override fun media(kind: Int, payload: ByteArray, seq: Long) {
        mediaKinds += kind
        events += "media:$kind:$seq"
    }
    override fun markAudioControlSeq(seq: Long) {
        events += "mark:$seq"
    }
    override fun active() {
        activeCount++
    }
    override fun terminal(cause: String) {
        terminals += cause
    }
    override fun close() = Unit
}

/**
 * Media controls through the call runtime, on both sides of one call: the caller's prepareMedia routing, the callee's
 * receive order (audio mark before media on the voice channel, media only on the video channel), and the signed end
 * that still follows a control.
 */
class VoiceV4MediaControlRuntimeTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private class Clock(var now: Long)

    private val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
    private val offer = wire.getJSONObject("offer")
    private val accept = wire.getJSONObject("accept")
    private val callerEoa = offer.getString("from")
    private val calleeEoa = offer.getString("to")

    private fun relays(): List<String> = VoiceV4RelayTestFixtures.hostRelays.map { it.domain.uppercase() }

    /** One call with both runtimes built, not started. */
    private inner class Call(val clock: Clock) {
        /** One listener map shared by both ports of this call, as the two-party test's Bus does. */
        private val listeners = HashMap<String, (ByteArray) -> Unit>()
        val callerPort = MediaControlPort(relays(), listeners)
        val calleePort = MediaControlPort(relays(), listeners)
        val caller = checkNotNull(VoiceV4CallRuntime.create(offer, accept, callerEoa, clock.now,
            offer.getLong("createdAt"), callerPort,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { clock.now },
            admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = MediaControlRuntimeInline,
            readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        val callee = checkNotNull(VoiceV4CallRuntime.create(offer, accept, calleeEoa, clock.now,
            clock.now, calleePort,
            { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { clock.now },
            admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = MediaControlRuntimeInline,
            readySender = VoiceV4RelayTestFixtures.inlineReadySender))

        /** Starts both sides and runs one tick each, as the existing two-party test does: both become active. */
        fun activate() {
            assertTrue(caller.start(clock.now))
            assertTrue(callee.start(clock.now))
            clock.now += 1_000L
            caller.tick(clock.now)
            callee.tick(clock.now)
            assertEquals(1, callerPort.activeCount)
            assertEquals(1, calleePort.activeCount)
            clearTraffic()
        }

        /** Drops the sends and events of the start and activation rounds, so each case asserts only its own traffic. */
        fun clearTraffic() {
            for (p in listOf(callerPort, calleePort)) {
                p.sentSids.clear()
                p.sentRelays.clear()
                p.events.clear()
                p.mediaKinds.clear()
            }
        }
    }

    /** A kind 2 control body from the caller, with the call identifiers and the caller's address. */
    private fun control(type: String, at: Long, extra: Map<String, Any> = emptyMap()): ByteArray {
        val o = JSONObject().put("type", type).put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("from", callerEoa).put("at", at)
        for ((k, v) in extra) o.put(k, v)
        return o.toString().toByteArray(Charsets.UTF_8)
    }

    /** The same control sealed on the callee's video channel with the caller's key for it (role 0, the caller's role). */
    private fun controlOnVideoChannel(payload: ByteArray, seq: Long, at: Long): ByteArray {
        val eV = accept.getJSONObject("eV")
        val literal = encodeCvc2OrFail(eV.getString("sid"), eV.getString("key"), eV.getString("wk"), 2, 0, seq, at, seq,
            payload, ByteArray(12) { (seq + it + 1).toByte() })
        return literal.copyOfRange(36, literal.size)
    }

    /** 1a: a control from an active call goes to the peer's voice channel and relay, never to the video channel. */
    @Test fun activeCallControlsGoToThePeerVoiceChannel() {
        val clock = Clock(offer.getLong("createdAt") + 2_000L)
        val c = Call(clock)
        c.activate()
        val ev = accept.getJSONObject("ev")
        val voiceRelay = checkNotNull(VoiceV4RelayKeyIds.of(ev.getString("relayArmor")))
        val eV = accept.getJSONObject("eV")
        val bodies = listOf(
            control("voice_video_pli_v1", clock.now),
            control("voice_video_enable_v1", clock.now, mapOf("v" to 2)),
            control("voice_video_disable_v1", clock.now),
        )
        for (body in bodies) {
            c.callerPort.sentSids.clear()
            c.callerPort.sentRelays.clear()
            val action = checkNotNull(c.caller.prepareMedia(2, body, clock.now))
            assertTrue(action())
            assertEquals("sid of the peer voice channel", listOf(ev.getString("sid")), c.callerPort.sentSids)
            assertTrue("relay of the peer voice channel", c.callerPort.sentRelays.single().equals(voiceRelay, ignoreCase = true))
            assertFalse("never the peer video channel", c.callerPort.sentSids.contains(eV.getString("sid")))
        }
        assertEquals(listOf(2, 2, 2), c.calleePort.mediaKinds)
    }

    /** 1b: an unknown kind 2 type and a body over 1024 bytes are not sent. */
    @Test fun unknownTypeAndOversizeControlsReturnNull() {
        val clock = Clock(offer.getLong("createdAt") + 2_000L)
        val c = Call(clock)
        c.activate()
        c.clearTraffic()
        assertNull(c.caller.prepareMedia(2, control("voice_video_other_v1", clock.now), clock.now))
        val oversize = control("voice_video_pli_v1", clock.now, mapOf("pad" to "x".repeat(1024)))
        assertTrue(oversize.size > 1024)
        assertNull(c.caller.prepareMedia(2, oversize, clock.now))
        assertTrue("no send for either rejected control", c.callerPort.sentSids.isEmpty())
    }

    /** 1c: before the call is active, a picture-loss request is not sent. */
    @Test fun pliBeforeTheCallIsActiveReturnsNull() {
        val clock = Clock(offer.getLong("createdAt") + 2_000L)
        val c = Call(clock)
        assertTrue(c.caller.start(clock.now))
        assertEquals("not active before the first tick", 0, c.callerPort.activeCount)
        // start() itself may send the ready; only sends made by prepareMedia count here.
        c.clearTraffic()
        assertNull(c.caller.prepareMedia(2, control("voice_video_pli_v1", clock.now), clock.now))
        assertTrue("no send for a PLI before activation", c.callerPort.sentSids.isEmpty())
    }

    /** 1d (voice channel): the audio mark for the control's header sequence comes before the media delivery. */
    @Test fun voiceChannelControlMarksTheSequenceBeforeMedia() {
        val clock = Clock(offer.getLong("createdAt") + 2_000L)
        val c = Call(clock)
        c.activate()
        c.calleePort.events.clear()
        val action = checkNotNull(c.caller.prepareMedia(2, control("voice_video_pli_v1", clock.now), clock.now))
        assertTrue(action())
        val seq = c.calleePort.events.first().removePrefix("mark:")
        assertEquals(listOf("mark:$seq", "media:2:$seq"), c.calleePort.events)
    }

    /** 1d (video channel): the same control on the video channel is delivered as media, with no audio mark. */
    @Test fun videoChannelControlIsMediaOnlyAndNeverMarks() {
        val clock = Clock(offer.getLong("createdAt") + 2_000L)
        val c = Call(clock)
        c.activate()
        c.calleePort.events.clear()
        val blob = controlOnVideoChannel(control("voice_video_pli_v1", clock.now), 1000L, clock.now)
        c.callee.onBlob(accept.getJSONObject("eV").getString("sid"), blob, clock.now)
        assertEquals(listOf("media:2:1000"), c.calleePort.events)
    }

    /** 1e: after a control, a normal signed end from the caller is still accepted: the controls do not advance the signed seq. */
    @Test fun signedEndIsStillAcceptedAfterAControl() {
        val clock = Clock(offer.getLong("createdAt") + 2_000L)
        val c = Call(clock)
        c.activate()
        val action = checkNotNull(c.caller.prepareMedia(2, control("voice_video_pli_v1", clock.now), clock.now))
        assertTrue(action())
        assertTrue(c.calleePort.terminals.isEmpty())
        val delivery = checkNotNull(c.caller.takeLocalHangup(clock.now))
        c.caller.stop()
        delivery()
        assertEquals(listOf("authenticated_peer_end"), c.calleePort.terminals)
    }
}
