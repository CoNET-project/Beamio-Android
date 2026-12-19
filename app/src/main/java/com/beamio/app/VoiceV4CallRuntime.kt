package com.beamio.app

import network.conet.chat.VoiceV4Wire
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/** One verified V4 call. All callbacks are tied to its four immutable channel ids. */
internal class VoiceV4CallRuntime private constructor(
    private val offer: JSONObject,
    private val accept: JSONObject,
    private val localEoa: String,
    private val state: VoiceV4ChannelState,
    private val port: Port,
    private val signer: (String) -> String?,
    private val deadlineMs: Long,
    private val clock: () -> Long,
    /** Fired once, when both of this device's own listens have seen voice_ready (relay announce §5.2). */
    private val onOwnListensReady: () -> Unit = {},
    /** F7: this device's receive relay handle is lost; the host sends the peer the mailbox voice_end_v1 once. */
    private val onHandleLost: () -> Unit = {},
    /** Callee, before its accept is sent: the own receive relays by role after one re-choice. False ends the call. */
    private val onOwnRelaysChanged: (Map<String, String>) -> Boolean = { true },
    /** One inbound worker per call: inbound media and audio-control marks run here, in arrival order, off the call monitor. */
    private val inboundWorker: VoiceV4InboundWorker,
) : VoiceV4MediaSender {
    interface Port {
        /** A qualifying relay id for one of this device's receive channels, not in [exclude]. Null when none qualifies. */
        fun choose(exclude: Set<String>): String?
        /** Relay announce §3: a qualifying node of the local table. The port may refresh the table once before answering no. */
        fun isKnown(relay: String): Boolean
        /**
         * One receive listen pinned to [relay]. [nextPay] supplies a locally signed pay for each attempt:
         * first open uses offer expiry; F1 reconnect (`reconnect=true`) uses P13 resign (+172500s).
         * False when that relay cannot be used now.
         */
        fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (reconnect: Boolean) -> JSONObject?,
                   onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit,
                   onBlob: (ByteArray) -> Unit): Boolean
        /** Stops the listen of [sid] without touching its keys, so the same sid can listen again later. */
        fun cancel(sid: String)
        /** Sends one literal to the announced [relay] only. */
        fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply
        fun sendControl(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply = send(sid, relay, literal)
        fun sendMedia(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply = send(sid, relay, literal)
        /** Snapshot of the announced [relay] for [sid]. The returned sender works after close. */
        fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)?
        fun media(kind: Int, payload: ByteArray) = Unit
        fun media(kind: Int, payload: ByteArray, seq: Long) = media(kind, payload)
        fun media(kind: Int, payload: ByteArray, seq: Long, captureMs: Long) = media(kind, payload, seq)
        fun markAudioControlSeq(seq: Long) = Unit
        fun active()
        fun terminal(cause: String)
        fun close()
    }

    private val random = SecureRandom()
    private val peer = if (localEoa == offer.getString("from")) accept else offer
    private val own = if (localEoa == offer.getString("from")) offer else accept
    private val senderRole = if (localEoa == offer.getString("from")) 0 else 1
    private val ownRoles = if (senderRole == 0) listOf("cv", "cV") else listOf("ev", "eV")
    private val peerRoles = if (senderRole == 0) listOf("ev", "eV") else listOf("cv", "cV")
    /** This device's receive relays by own role. The caller chooses them; the callee takes them from its accept. */
    private val ownRelay = HashMap<String, String>()
    private val nextHeader = HashMap<String, Long>()
    private val nextControl = HashMap<String, Long>()
    private val listenReady = HashSet<String>()
    private val readySent = HashSet<String>()
    private val readySending = HashSet<String>()
    /** One announcement = two frames with the same seq (relay announce §6). Built once, retried as the same bytes. */
    private var announcement: Map<String, ByteArray>? = null
    private var nextReadyAt = 0L
    private var readyBackoff = 1_000L
    private var started = false
    private var activeReported = false
    private var ownListensNotified = false
    /** Relay announce §5.4: the callee sends its own ready only after the caller's first verified ready has arrived. */
    private var callerReadySeen = false
    /** F7: this side has announced its receive relays (callee: accept emitted; caller: first ready attempted). Handles are fixed after. */
    private var announced = false
    /** Relays this side has already failed on, by own role, before announcing; they are never chosen again. */
    private val triedRelays = HashMap<String, HashSet<String>>()
    /** Generation of each own listen by sid; callbacks of a replaced listen are ignored. */
    private val listenGen = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val terminalReported = AtomicBoolean(false)
    private val portClosed = AtomicBoolean(false)
    /** Set by [stop] only: queued inbound tasks are dropped once it is set. A terminal does not set it. */
    private val stopped = AtomicBoolean(false)

    @Synchronized fun start(nowMs: Long): Boolean {
        if (started || terminalReported.get() || nowMs >= deadlineMs) return false
        started = true
        if (senderRole == 0) {
            // Relay announce §5.1: the caller's receive relays are chosen here and announced in its ready.
            val voice = port.choose(emptySet()) ?: return fail()
            val video = port.choose(setOf(voice)) ?: return fail()
            ownRelay[ownRoles[0]] = voice
            ownRelay[ownRoles[1]] = video
        } else {
            // Callee own relays: keyIDs derived from accept channel relayArmor (Port/listen use keyID/domain).
            val voiceKey = VoiceV4RelayKeyIds.of(accept.getJSONObject("ev").getString("relayArmor")) ?: return fail()
            val videoKey = VoiceV4RelayKeyIds.of(accept.getJSONObject("eV").getString("relayArmor")) ?: return fail()
            ownRelay[ownRoles[0]] = voiceKey
            ownRelay[ownRoles[1]] = videoKey
        }
        for (role in ownRoles) if (!openListen(role)) return fail()
        return true
    }

    private fun fail(): Boolean {
        terminate("connection_lost")
        return false
    }

    /** Opens the own listen of [role] on its current relay. A relay that cannot be used goes to [relayLost] (F7). */
    private fun openListen(role: String): Boolean {
        val channel = own.getJSONObject(role)
        val sid = channel.getString("sid")
        val gen = (listenGen[sid] ?: 0) + 1
        listenGen[sid] = gen
        // r7/B6: pay is never read from accept; the listener EOA self-signs locally (item 3 / P13).
        val opened = port.listen(sid, ownRelay.getValue(role), channel,
            { reconnect ->
                VoiceV4ListenPay.forListen(
                    role, channel, offer.getLong("expiresAt"), localEoa, signer, reconnect, clock())
            },
            { onListenReady(sid, clock()) },
            { if (listenGen[sid] == gen) onListenDropped(sid) },
            { if (listenGen[sid] == gen) relayLost(role) },
            { blob -> onBlob(sid, blob, clock()) })
        return opened || relayLost(role)
    }

    /**
     * F7 relay handle loss on one own receive listen. Before this side has announced its relays, the relay is re-chosen;
     * the callee's accept is re-signed by the host first (relay announce §5.2). After that, or with no candidate, the call
     * ends as connection_lost and the peer's mailbox is told once. Returns true when the listen reopened.
     */
    private fun relayLost(role: String): Boolean {
        val sid = own.getJSONObject(role).getString("sid")
        val chosen: String
        val relays: Map<String, String>
        synchronized(this) {
            if (terminalReported.get()) return false
            if (announced) { handleLost(); return false }
            val tried = triedRelays.getOrPut(role) { HashSet() }
            tried.add(ownRelay.getValue(role))
            val other = ownRoles.filter { it != role }.mapNotNull { ownRelay[it] }
            chosen = port.choose(tried + other) ?: run { handleLost(); return false }
            relays = HashMap(ownRelay).also { it[role] = chosen }
        }
        // Callee: the host re-signs the accept with the new relay; a refusal ends the call.
        if (senderRole == 1 && !onOwnRelaysChanged(relays)) {
            synchronized(this) { handleLost() }
            return false
        }
        synchronized(this) {
            if (terminalReported.get()) return false
            // The accept may have left while the host re-signed; then the old relay stays and the call ends.
            if (announced) { handleLost(); return false }
            ownRelay[role] = chosen
            listenReady.remove(sid)
            state.dropOwnListen(sid)
        }
        port.cancel(sid)
        return openListen(role)
    }

    /** The call ends as connection_lost; the host sends the peer's mailbox voice_end_v1 once, off this thread. */
    private fun handleLost() {
        if (terminalReported.compareAndSet(false, true)) {
            runCatching { onHandleLost() }
            port.terminal("connection_lost")
        }
    }

    fun onListenReady(sid: String, nowMs: Long) {
        val bothNow = synchronized(this) {
            if (terminalReported.get() || nowMs >= deadlineMs || !state.markOwnListenReady(sid, nowMs)) return
            listenReady.add(sid)
            val both = !ownListensNotified && state.ownVoiceSid in listenReady && state.ownVideoSid in listenReady
            if (both) ownListensNotified = true
            if (both && senderRole == 1) announced = true
            both
        }
        if (bothNow) onOwnListensReady()
        attemptReady(nowMs)
    }

    /** Relay announce §6: a dropped own listen loses its readiness until voice_ready arrives on it again. */
    private fun onListenDropped(sid: String) {
        synchronized(this) {
            if (terminalReported.get()) return
            listenReady.remove(sid)
            state.dropOwnListen(sid)
        }
    }

    /** Retries the same signed announcement through the port until an explicit relay acceptance. */
    fun tick(nowMs: Long) {
        synchronized(this) {
            if (terminalReported.get()) return
            if (!state.active && nowMs >= deadlineMs) { terminate("connection_lost"); return }
            if (state.active) {
                if (state.connectionLost(nowMs)) terminate("connection_lost")
                return
            }
        }
        attemptReady(nowMs)
    }

    private fun attemptReady(nowMs: Long) {
        val frames = synchronized(this) {
            if (terminalReported.get() || !started || nowMs >= deadlineMs || nowMs < nextReadyAt ||
                state.ownVoiceSid !in listenReady || state.ownVideoSid !in listenReady) return
            if (senderRole == 1 && !callerReadySeen) return
            val built = announcement ?: buildAnnouncement(nowMs)?.also { announcement = it } ?: return
            peerRoles.indices.mapNotNull { kind ->
                val sid = peer.getJSONObject(peerRoles[kind]).getString("sid")
                if (sid in readySent || sid in readySending) return@mapNotNull null
                // Relay announce §4, §5.3: the ready goes to the peer's announced receive relay for this kind only.
                val relay = state.peerRelay(kind) ?: return@mapNotNull null
                readySending.add(sid)
                Triple(sid, relay, built.getValue(sid))
            }
        }
        synchronized(this) { if (frames.isNotEmpty()) announced = true }
        frames.forEach { (sid, relay, literal) ->
            if (terminalReported.get()) return
            val accepted = port.sendControl(sid, relay, literal) == VoiceV4RelayReply.Accepted
            synchronized(this) {
                readySending.remove(sid)
                if (terminalReported.get()) return
                if (!state.active && clock() >= deadlineMs) {
                    terminate("connection_lost")
                    return
                }
                if (accepted) {
                    readySent.add(sid)
                    state.noteOutboundReadyAccepted(sid, clock())
                }
                reportActive()
            }
        }
        synchronized(this) {
            if (frames.isNotEmpty() && !state.active && frames.any { (sid, _, _) -> sid !in readySent }) {
                nextReadyAt = nowMs + readyBackoff
                readyBackoff = (readyBackoff * 2).coerceAtMost(8_000L)
            }
        }
    }

    /**
     * Relay announce §2, §6: one ready per peer channel, both with the same seq and the same voiceRelay and videoRelay
     * (this device's own receive relays). Returns the literal per peer sid, or null on a signing failure.
     */
    private fun buildAnnouncement(nowMs: Long): Map<String, ByteArray>? {
        val sids = peerRoles.map { peer.getJSONObject(it).getString("sid") }
        val seq = (sids.maxOfOrNull { nextControl[it] ?: 0L } ?: 0L) + 1
        val voiceRelay = ownRelay[ownRoles[0]] ?: return null
        val videoRelay = ownRelay[ownRoles[1]] ?: return null
        val canonical = VoiceV4RelayAnnounce.readyCanonical("voice_channel_ready_v3", offer.getString("callId"),
            offer.getString("sessionId"), localEoa, nowMs, seq, voiceRelay, videoRelay)
        val signature = signer(canonical) ?: return null
        if (VoiceV4Wire.recover(canonical, signature) != localEoa) return null
        val built = LinkedHashMap<String, ByteArray>()
        for (kind in peerRoles.indices) {
            val frame = JSONObject().put("type", "voice_channel_ready_v3").put("callId", offer.getString("callId"))
                .put("sessionId", offer.getString("sessionId")).put("from", localEoa).put("at", nowMs).put("seq", seq)
                .put("voiceRelay", voiceRelay).put("videoRelay", videoRelay).put("sig", signature)
            built[sids[kind]] = literal(peerRoles[kind], 2, frame.toString().toByteArray(Charsets.UTF_8), nowMs) ?: return null
        }
        sids.forEach { nextControl[it] = seq }
        return built
    }

    @Synchronized fun onBlob(sid: String, blob: ByteArray, nowMs: Long) {
        if (terminalReported.get()) return
        if (!state.active && nowMs >= deadlineMs) {
            terminate("connection_lost")
            return
        }
        when (val received = state.receive(sid, blob, nowMs)) {
            is VoiceV4ChannelState.Receive.Media -> if (state.active) enqueueInbound {
                port.media(received.kind, received.payload, received.seq, received.captureMs)
            }
            is VoiceV4ChannelState.Receive.Ready -> {
                if (sid == state.ownVoiceSid) received.headerSeq?.let { seq -> enqueueInbound { port.markAudioControlSeq(seq) } }
                if (senderRole == 1) callerReadySeen = true
                reportActive()
            }
            VoiceV4ChannelState.Receive.PeerEnd -> terminate("authenticated_peer_end")
            // Relay announce §3: an invalid announcement before connect fails the call.
            VoiceV4ChannelState.Receive.AnnounceInvalid -> terminate("connection_lost")
            null -> Unit
        }
    }

    /** Send at [nowMs]: the header captureMs is the send time (BPCM, caps, video and control frames). */
    fun sendMedia(kind: Int, payload: ByteArray, nowMs: Long): Boolean = sendMedia(kind, payload, nowMs, nowMs)

    override fun sendMedia(kind: Int, payload: ByteArray, nowMs: Long, captureMs: Long): Boolean =
        prepareMedia(kind, payload, captureMs)?.invoke() ?: false

    /**
     * R1: the sequence number is taken and the literal framed here, on the caller's thread, so the caller's order is the
     * wire order. The returned action does the seal-and-send and may run on any thread. Null when nothing can be sent.
     */
    override fun prepareMedia(kind: Int, payload: ByteArray, captureMs: Long): (() -> Boolean)? {
        // Kind 2 is allowed only for a media caps object; it travels on the voice channel (role 0).
        val caps = kind == 2 && VoiceV4OpusLink.isCapsFrame(payload)
        val routeKind = if (caps) 0 else kind
        val (sid, relay, literal) = synchronized(this) {
            if (terminalReported.get() || !state.active || (kind !in 0..1 && !caps)) return null
            val relay = state.peerRelay(routeKind) ?: return null
            val frame = literal(peerRoles[routeKind], kind, payload, captureMs) ?: return null
            Triple(peer.getJSONObject(peerRoles[routeKind]).getString("sid"), relay, frame)
        }
        return {
            if (terminalReported.get() || port.sendMedia(sid, relay, literal) != VoiceV4RelayReply.Accepted ||
                terminalReported.get()) {
                false
            } else {
                state.noteAcceptedUplink(clock())
                true
            }
        }
    }

    /** Claim local terminal before touching a signer or the network. The host runs delivery after teardown. */
    fun takeLocalHangup(nowMs: Long): (() -> Unit)? {
        if (!terminalReported.compareAndSet(false, true)) return null
        val role = peerRoles.first()
        val send = state.peerRelay(0)?.let { port.endDelivery(peer.getJSONObject(role).getString("sid"), it) }
        return {
            if (send != null) {
                val frame = synchronized(this) { controlLiteral(role, "voice_end_v1", nowMs) }
                if (frame != null) send(frame)
            }
        }
    }

    /** Local disposal, without sending any peer control or fabricating a terminal cause. */
    fun stop() {
        stopped.set(true)
        terminalReported.set(true)
        releaseInbound()
        if (portClosed.compareAndSet(false, true)) port.close()
    }

    /**
     * Queues one inbound task on the call's worker. A task that is still queued when [stop] runs is dropped; a throwing
     * task is contained, so the worker keeps going with the next one.
     */
    private fun enqueueInbound(task: () -> Unit) {
        runCatching {
            inboundWorker.execute {
                if (!stopped.get()) runCatching(task)
            }
        }
    }

    /** No further inbound tasks are accepted; the worker thread exits once the queued tasks have run. */
    private fun releaseInbound() {
        runCatching { inboundWorker.shutdown() }
    }

    private fun controlLiteral(role: String, type: String, nowMs: Long): ByteArray? {
        val sid = peer.getJSONObject(role).getString("sid")
        val seq = (nextControl[sid] ?: 0L) + 1
        val frame = JSONObject().put("type", type).put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("from", localEoa)
            .put("at", nowMs).put("seq", seq)
        val canonical = VoiceV4HangupGate.canonical(frame)
        val signature = signer(canonical) ?: return null
        if (VoiceV4Wire.recover(canonical, signature) != localEoa) return null
        frame.put("sig", signature)
        val literal = literal(role, 2, frame.toString().toByteArray(Charsets.UTF_8), nowMs) ?: return null
        nextControl[sid] = seq
        return literal
    }

    private fun literal(role: String, kind: Int, payload: ByteArray, nowMs: Long): ByteArray? {
        val channel = peer.getJSONObject(role)
        val sid = channel.getString("sid")
        val seq = nextHeader[sid] ?: 0L
        if (seq >= 0xffff_ffffL) { terminate("connection_lost"); return null }
        val nonce = ByteArray(12).also(random::nextBytes)
        val literal = VoiceV4Cvc2Sender.tryEncode(sid, channel.getString("key"), channel.getString("wk"),
            kind, senderRole, seq, nowMs, seq, payload, nonce) ?: return null
        nextHeader[sid] = seq + 1
        return literal
    }

    private fun reportActive() {
        if (!terminalReported.get() && state.active && !activeReported) { activeReported = true; port.active() }
    }

    private fun terminate(cause: String) {
        if (terminalReported.compareAndSet(false, true)) port.terminal(cause)
    }

    companion object {
        fun create(offer: JSONObject, accept: JSONObject, localEoa: String, nowMs: Long, startedAtMs: Long,
                   port: Port, signer: (String) -> String?, clock: () -> Long = System::currentTimeMillis,
                   onOwnListensReady: () -> Unit = {},
                   onHandleLost: () -> Unit = {},
                   onOwnRelaysChanged: (Map<String, String>) -> Boolean = { true },
                   admission: VoiceV4Admission,
                   inboundWorker: VoiceV4InboundWorker? = null): VoiceV4CallRuntime? {
            val state = VoiceV4ChannelState.create(offer, accept, localEoa, nowMs, admission, port::isKnown) ?: return null
            if (startedAtMs !in 0..9007199254740991L || startedAtMs > nowMs) return null
            val deadline = minOf(offer.getLong("expiresAt"), startedAtMs + 60_000L)
            if (nowMs >= deadline) return null
            return VoiceV4CallRuntime(JSONObject(offer.toString()), JSONObject(accept.toString()), localEoa,
                state, port, signer, deadline, clock, onOwnListensReady, onHandleLost, onOwnRelaysChanged,
                inboundWorker ?: VoiceV4ThreadInboundWorker())
        }
    }
}

/** The inbound worker of one call. Tasks run one at a time, in submission order. The queue is unbounded: nothing is dropped for size. */
internal interface VoiceV4InboundWorker {
    fun execute(task: () -> Unit)
    /** Accepts no further tasks. Tasks already queued still run. */
    fun shutdown()
}

/** Production worker: one daemon thread that exits when idle, so a call that is never stopped leaves no thread behind. */
internal class VoiceV4ThreadInboundWorker : VoiceV4InboundWorker {
    private val executor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 1L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(),
    ) { task -> Thread(task, "voice-v4-rx-media").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

    override fun execute(task: () -> Unit) {
        executor.execute { task() }
    }

    override fun shutdown() {
        executor.shutdown()
    }
}
