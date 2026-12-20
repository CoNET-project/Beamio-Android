package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import kotlin.concurrent.withLock

/** Runs each inbound task on the calling thread, so the synchronous delivery assertions below hold. */
private object InlineInbound : VoiceV4InboundWorker {
    override fun execute(task: () -> Unit) = task()
    override fun shutdown() = Unit
}

/**
 * Test-side wrapper around the production thread worker. It counts submitted and finished tasks, so a test can wait for
 * the inbound tasks it queued. The wait is bounded: awaitIdle fails the test when the timeout passes.
 */
private class RecordingInboundWorker(private val delegate: VoiceV4InboundWorker) : VoiceV4InboundWorker {
    private val lock = java.util.concurrent.locks.ReentrantLock()
    private val changed = lock.newCondition()
    private var submitted = 0
    private var finished = 0

    override fun execute(task: () -> Unit) {
        lock.withLock { submitted++ }
        try {
            delegate.execute {
                try {
                    task()
                } finally {
                    lock.withLock {
                        finished++
                        changed.signalAll()
                    }
                }
            }
        } catch (e: Throwable) {
            lock.withLock {
                submitted--
                changed.signalAll()
            }
            throw e
        }
    }

    override fun shutdown() = delegate.shutdown()

    /** Returns once every submitted task has finished. Fails the test if that takes longer than [timeoutMs]. */
    fun awaitIdle(timeoutMs: Long = 5_000L) {
        lock.withLock {
            var remainingNs = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (finished < submitted) {
                if (remainingNs <= 0L) fail("inbound tasks did not finish within $timeoutMs ms: finished=$finished submitted=$submitted")
                remainingNs = changed.awaitNanos(remainingNs)
            }
        }
    }
}

class VoiceV4CallRuntimeTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private class Bus {
        val listeners = HashMap<String, (ByteArray) -> Unit>()
        val controlDeliverySids = mutableListOf<String>()
        /** B6: Port identifiers are encryption-subkey keyIDs (infra table domains), not TESTRELAY* stubs. */
        private val knownRelays: List<String> =
            VoiceV4RelayTestFixtures.hostRelays.map { it.domain.uppercase() }
        inner class End(
            val role: String,
            private val audioQueue: VoiceV4AudioReorderQueue? = null,
        ) : VoiceV4CallRuntime.Port {
            val media = ArrayList<ByteArray>()
            val mediaSeqs = ArrayList<Long>()
            val audioControlSeqs = ArrayList<Long>()
            val deferredMedia = ArrayList<Pair<String, ByteArray>>()
            val terminals = ArrayList<String>()
            var activeCount = 0
            val ownSids = HashSet<String>()
            val readyOf = HashMap<String, () -> Unit>()
            val dropOf = HashMap<String, () -> Unit>()
            var sends = 0
            var controlSends = 0
            var mediaSends = 0
            var deferMedia = false
            override fun choose(exclude: Set<String>): String? =
                knownRelays.firstOrNull { it !in exclude }
            override fun isKnown(relay: String): Boolean =
                knownRelays.any { it.equals(relay, ignoreCase = true) }
            override fun cancel(sid: String) = Unit
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
                val pay = nextPay(false) ?: return false
                assertEquals(sid, channel.getString("sid"))
                assertEquals(channel.getString("temp"), pay.getString("temp"))
                ownSids.add(sid)
                readyOf[sid] = onReady
                dropOf[sid] = onDrop
                listeners[sid] = onBlob
                onReady()
                return true
            }
            override fun sendControl(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply {
                sends++
                controlSends++
                if (!isKnown(relay)) return VoiceV4RelayReply.TargetMissing
                val receive = listeners[sid] ?: return VoiceV4RelayReply.TargetMissing
                assertEquals("CVC2", String(literal.copyOfRange(0, 4)))
                receive(literal.copyOfRange(36, literal.size))
                controlDeliverySids += sid
                return VoiceV4RelayReply.Accepted
            }
            override fun sendMedia(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply {
                mediaSends++
                if (deferMedia) {
                    if (!isKnown(relay) || sid !in listeners) return VoiceV4RelayReply.TargetMissing
                    deferredMedia += sid to literal.copyOfRange(36, literal.size)
                    return VoiceV4RelayReply.Accepted
                }
                return sendControl(sid, relay, literal)
            }
            fun deliverDeferredMediaInReverse() {
                deferredMedia.asReversed().toList().forEach { (sid, blob) ->
                    checkNotNull(listeners[sid]) { "deferred media listener disappeared" }(blob)
                }
                deferredMedia.clear()
            }
            override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply =
                sendControl(sid, relay, literal)
            override fun endDelivery(sid: String, relay: String): (ByteArray) -> Unit = { sendControl(sid, relay, it) }
            /** Hook: runs inside port.media, so a test can hold or fail the media callback. */
            var mediaGate: ((Int, ByteArray) -> Unit)? = null
            override fun media(kind: Int, payload: ByteArray, seq: Long) {
                mediaGate?.invoke(kind, payload)
                assertEquals(0, kind)
                media.add(payload.copyOf())
                mediaSeqs.add(seq)
                audioQueue?.accept(seq, payload)
            }
            override fun markAudioControlSeq(seq: Long) {
                audioControlSeqs.add(seq)
                audioQueue?.markNonAudio(seq)
            }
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
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = InlineInbound, readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        val callee = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), now,
            now, calleePort, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = InlineInbound, readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(caller.start(now))
        assertTrue(callee.start(now))
        now += 1_000L
        caller.tick(now)
        callee.tick(now)
        assertEquals(1, callerPort.activeCount)
        assertEquals(1, calleePort.activeCount)
        assertTrue(callerPort.controlSends > 0)
        assertEquals(0, callerPort.mediaSends)
        assertTrue(caller.sendMedia(0, byteArrayOf(1, 2, 0), now))
        assertTrue(callee.sendMedia(0, byteArrayOf(3, 4, 0), now))
        assertTrue(callerPort.mediaSends > 0)
        assertArrayEquals(byteArrayOf(1, 2, 0), calleePort.media.single())
        assertArrayEquals(byteArrayOf(3, 4, 0), callerPort.media.single())
        assertEquals(1, callerPort.mediaSeqs.size)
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
        val secondPeer = secondBus.End("callee")
        val a = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), p1, { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = InlineInbound, readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        val b = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), now,
            now, secondPeer, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = InlineInbound, readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(a.start(now))
        assertTrue(b.start(now))
        now += 1_000L
        a.tick(now)
        b.tick(now)
        assertEquals(1, p1.activeCount)
        now += 25_000L
        a.tick(now)
        assertEquals(listOf("connection_lost"), p1.terminals)
        assertTrue(secondPeer.terminals.isEmpty()) // one side's local fallback does not impersonate a peer end
    }

    @Test fun a1_c3_controlFramesBypassMediaPool() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val port = Bus().End("caller")
        val caller = checkNotNull(VoiceV4CallRuntime.create(
            offer, accept, offer.getString("from"), now, offer.getLong("createdAt"), port,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now },
            admission = VoiceV4RelayTestFixtures.admission(),
            inboundWorker = InlineInbound,
         readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(caller.start(now))
        now += 1_000L
        caller.tick(now)
        assertTrue(port.controlSends > 0)
        assertEquals(0, port.mediaSends)
        caller.stop()
    }

    @Test fun a2_v4RuntimePassesMediaSeqThroughReorderQueueAndMarksOnlyVoiceReady() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val releasedSeqs = mutableListOf<Long>()
        val releasedPayloads = mutableListOf<ByteArray>()
        val audioQueue = VoiceV4AudioReorderQueue(
            onReleased = { frames ->
                releasedSeqs += frames.map { it.first }
                releasedPayloads += frames.map { it.second.copyOf() }
            },
            clockMs = { 100L },
        )
        val bus = Bus()
        val callerPort = bus.End("caller")
        val calleePort = bus.End("callee", audioQueue)
        val caller = checkNotNull(VoiceV4CallRuntime.create(
            offer, accept, offer.getString("from"), now, offer.getLong("createdAt"), callerPort,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now },
            admission = VoiceV4RelayTestFixtures.admission(),
            inboundWorker = InlineInbound,
         readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        val callee = checkNotNull(VoiceV4CallRuntime.create(
            offer, accept, offer.getString("to"), now, now, calleePort,
            { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { now },
            admission = VoiceV4RelayTestFixtures.admission(),
            inboundWorker = InlineInbound,
         readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(caller.start(now))
        assertTrue(callee.start(now))
        now += 1_000L
        caller.tick(now)
        callee.tick(now)
        assertEquals(1, callerPort.activeCount)
        assertEquals(1, calleePort.activeCount)

        val ownVoiceSid = accept.getJSONObject("ev").getString("sid")
        val ownVideoSid = accept.getJSONObject("eV").getString("sid")
        assertEquals(1, bus.controlDeliverySids.count { it == ownVoiceSid })
        assertEquals(1, bus.controlDeliverySids.count { it == ownVideoSid })
        assertTrue(caller.sendMedia(0, byteArrayOf(1), now))
        assertEquals(listOf(1L), releasedSeqs)
        assertEquals(listOf(1), releasedPayloads.map { it.single().toInt() })

        callerPort.deferMedia = true
        assertTrue(caller.sendMedia(0, byteArrayOf(2), now))
        assertTrue(caller.sendMedia(0, byteArrayOf(3), now))
        callerPort.deliverDeferredMediaInReverse()

        assertEquals("VoiceV4CallRuntime must pass each authenticated header seq unchanged with its payload",
            listOf(1L, 3L, 2L), calleePort.mediaSeqs)
        assertEquals(listOf(1, 3, 2), calleePort.media.map { it.single().toInt() })
        assertTrue("audio seq values must be nonzero", calleePort.mediaSeqs.all { it > 0L })
        assertEquals("the real reorder queue must release audio strictly in increasing seq order",
            listOf(1L, 2L, 3L), releasedSeqs)
        assertTrue(releasedSeqs.zipWithNext().all { (left, right) -> left < right })
        assertEquals(listOf(1, 2, 3), releasedPayloads.map { it.single().toInt() })

        // Reserve the next authenticated header slot for a new Ready, leaving the audio queue at a real control hole.
        callerPort.deferMedia = true
        assertTrue(caller.sendMedia(0, byteArrayOf(4), now)) // consumes header seq 4 but is not delivered
        val readySeq = 2L
        val voiceRelay = VoiceV4RelayTestFixtures.hostRelays[0].domain.uppercase()
        val videoRelay = VoiceV4RelayTestFixtures.hostRelays[1].domain.uppercase()
        val readyCanonical = VoiceV4RelayAnnounce.readyCanonical("voice_channel_ready_v3", offer.getString("callId"),
            offer.getString("sessionId"), offer.getString("from"), now, readySeq, voiceRelay, videoRelay)
        val readyFrame = JSONObject().put("type", "voice_channel_ready_v3").put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("from", offer.getString("from")).put("at", now)
            .put("seq", readySeq).put("voiceRelay", voiceRelay).put("videoRelay", videoRelay)
            .put("sig", BeamioNativeEthSigner.signEip191("11".repeat(32), readyCanonical))
        val voiceChannel = accept.getJSONObject("ev")
        val readyLiteral = checkNotNull(VoiceV4Cvc2Sender.tryEncode(ownVoiceSid, voiceChannel.getString("key"),
            voiceChannel.getString("wk"), 2, 0, 4L, now, 4L, readyFrame.toString().toByteArray(), ByteArray(12) { it.toByte() }))
        checkNotNull(bus.listeners[ownVoiceSid])(readyLiteral.copyOfRange(36, readyLiteral.size))
        callerPort.deferMedia = false
        assertTrue(caller.sendMedia(0, byteArrayOf(5), now)) // seq 5 must pass the seq 4 control immediately
        assertEquals("audio after an authenticated voice control marker must not wait for the 640 ms gap timeout",
            listOf(1L, 2L, 3L, 5L), releasedSeqs)
        assertEquals(listOf(1, 2, 3, 5), releasedPayloads.map { it.single().toInt() })
        assertEquals("the authenticated ownVoiceSid control seq must be marked, but ownVideoSid must not",
            listOf(0L, 4L), calleePort.audioControlSeqs)
        caller.stop()
        callee.stop()
    }

    /**
     * The 60-second connect window binds only before the call is active (B6 page: the window and its start do not
     * change; an active call is not limited by it). An active call past the window is not ended by the window.
     */
    @Test fun activeCallReListensAndSendsReadyAfterTheConnectWindow() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val bus = Bus()
        val callerPort = bus.End("caller")
        val calleePort = bus.End("callee")
        val caller = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), callerPort,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = InlineInbound, readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        val callee = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), now,
            now, calleePort, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = InlineInbound, readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(caller.start(now))
        assertTrue(callee.start(now))
        now += 1_000L
        caller.tick(now)
        callee.tick(now)
        assertEquals(1, callerPort.activeCount)
        assertEquals(1, calleePort.activeCount)
        // Cross the 60-second window measured from the offer (still before the offer expires), keeping the media
        // link alive in 5-second steps so that only the connect window is being crossed.
        val end = offer.getLong("createdAt") + 120_000L
        assertTrue(end < offer.getLong("expiresAt"))
        while (now < end) {
            now += 5_000L
            assertTrue(caller.sendMedia(0, byteArrayOf(1, 2, 0), now))
            assertTrue(callee.sendMedia(0, byteArrayOf(3, 4, 0), now))
            caller.tick(now)
            callee.tick(now)
        }
        assertTrue(now > offer.getLong("createdAt") + 60_000L)
        assertEquals(emptyList<String>(), callerPort.terminals)
        assertEquals(emptyList<String>(), calleePort.terminals)
        // A relay listen of the active call drops and is opened again past the window: the call still stands.
        val sid = callerPort.ownSids.first()
        callerPort.dropOf.getValue(sid).invoke()
        callerPort.readyOf.getValue(sid).invoke()
        assertEquals(emptyList<String>(), callerPort.terminals)
        assertEquals(emptyList<String>(), calleePort.terminals)
    }

    private class ActivePair(val caller: VoiceV4CallRuntime, val callee: VoiceV4CallRuntime,
                             val callerPort: Bus.End, val calleePort: Bus.End, val now: Long,
                             val calleeWorker: RecordingInboundWorker)

    /** A caller and a callee of the shared wire vector, both active, on one bus. */
    private fun activePair(): ActivePair {
        val wire = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val bus = Bus()
        val calleeWorker = RecordingInboundWorker(VoiceV4ThreadInboundWorker())
        val callerPort = bus.End("caller")
        val calleePort = bus.End("callee")
        val caller = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), callerPort,
            { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        val callee = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), now,
            now, calleePort, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), inboundWorker = calleeWorker, readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(caller.start(now))
        assertTrue(callee.start(now))
        now += 1_000L
        caller.tick(now)
        callee.tick(now)
        assertEquals(1, callerPort.activeCount)
        assertEquals(1, calleePort.activeCount)
        return ActivePair(caller, callee, callerPort, calleePort, now, calleeWorker)
    }

    /** The inbound media callback must not hold the call monitor, so the uplink is never stalled by decode. */
    @Test fun f3_blockedInboundMediaCallbackDoesNotHoldPrepareMedia() {
        val p = activePair()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        p.calleePort.mediaGate = { _, _ -> entered.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            Thread { p.caller.sendMedia(0, byteArrayOf(1, 2, 0), p.now) }.apply { isDaemon = true }.start()
            assertTrue("the callee media callback must be entered", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            var prepared: (() -> Boolean)? = null
            val preparer = Thread { prepared = p.callee.prepareMedia(0, byteArrayOf(3, 4, 0), p.now) }
            preparer.isDaemon = true
            preparer.start()
            preparer.join(1_000)
            assertFalse("prepareMedia must return while a media callback is blocked", preparer.isAlive)
            assertNotNull(prepared)
        } finally {
            release.countDown()
        }
    }

    /** Inbound media is delivered in arrival order by the one receive worker. */
    @Test fun f3_inboundMediaKeepsArrivalOrder() {
        val p = activePair()
        for (i in 1..20) assertTrue(p.caller.sendMedia(0, byteArrayOf(i.toByte(), 2, 0), p.now))
        p.calleeWorker.awaitIdle()
        assertEquals((1..20).toList(), p.calleePort.media.map { it.first().toInt() })
    }

    /** Frames still queued when the call stops are not delivered. */
    @Test fun f3_framesQueuedBehindBlockedMediaAreNotDeliveredAfterStop() {
        val p = activePair()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        p.calleePort.mediaGate = { _, _ -> entered.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS) }
        val sender = Thread {
            for (i in 1..3) p.caller.sendMedia(0, byteArrayOf(i.toByte(), 2, 0), p.now)
        }
        sender.isDaemon = true
        try {
            sender.start()
            assertTrue("the first frame must be in flight", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            p.callee.stop()
        } finally {
            release.countDown()
        }
        sender.join(5_000)
        p.calleeWorker.awaitIdle()
        assertEquals("only the frame already in flight may land after stop", 1, p.calleePort.media.size)
    }

    /** A throwing media callback must not reach the sender, and must not stop the frames after it. */
    @Test fun f3_throwingMediaCallbackDoesNotReachTheSenderOrStallTheQueue() {
        val p = activePair()
        val thrown = java.util.concurrent.atomic.AtomicBoolean(false)
        p.calleePort.mediaGate = { _, _ -> if (thrown.compareAndSet(false, true)) error("injected media failure") }
        val first = runCatching { p.caller.sendMedia(0, byteArrayOf(1, 2, 0), p.now) }
        assertTrue("a throwing media callback must not reach the sender", first.isSuccess)
        assertTrue(p.caller.sendMedia(0, byteArrayOf(2, 2, 0), p.now))
        p.calleeWorker.awaitIdle()
        assertEquals(listOf(2), p.calleePort.media.map { it.first().toInt() })
    }
}
