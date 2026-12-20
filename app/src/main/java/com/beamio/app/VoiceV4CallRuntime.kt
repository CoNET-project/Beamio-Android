package com.beamio.app

import android.util.Log
import network.conet.chat.VoiceV4Wire
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "BeamioVoiceCall"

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
    /** Runs each ready send off the call monitor. Production uses one daemon thread per send; tests inject their own. */
    private val readySender: VoiceV4ReadySender,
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
    /** Ready sends started and not yet settled, across rounds. A round closes when this reaches zero. */
    private var readyOutstanding = 0
    /** Whether any send of the open round was not accepted. Read and reset when the round closes. */
    private var readyRoundFailed = false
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
    /** Fixed enum causes already logged for this call; each cause is written once (guarded by this call's monitor). */
    private val enumLogged = HashSet<String>()
    private fun enumOnce(cause: String) {
        if (!enumLogged.add(cause)) return
        when (cause) {
            "relay_changed" -> Log.i(TAG, "voiceV4 enum call cause=relay_changed")
            "wait_timeout" -> Log.i(TAG, "voiceV4 enum call cause=wait_timeout")
            "ready_sent" -> Log.i(TAG, "voiceV4 enum call cause=ready_sent")
            "ready_rejected" -> Log.i(TAG, "voiceV4 enum call cause=ready_rejected")
            "ready_received" -> Log.i(TAG, "voiceV4 enum call cause=ready_received")
        }
    }
    private val portClosed = AtomicBoolean(false)
    /** Set by [stop] only: queued inbound tasks are dropped once it is set. A terminal does not set it. */
    private val stopped = AtomicBoolean(false)

    fun start(nowMs: Long): Boolean {
        // Setup runs under the monitor; the port calls (relay choice, listen) run outside it, so a port that waits cannot hold
        // hang-up, tick or receive.
        val chooseCaller: Boolean = synchronized(this) {
            if (started || terminalReported.get() || nowMs >= deadlineMs) return false
            started = true
            if (senderRole == 0) {
                // The caller's receive relays are the ones its own offer already announced (cv, cV). The port chooses only when
                // the offer carries no usable pair.
                val voiceArmor = offer.optJSONObject("cv")?.optString("relayArmor").orEmpty()
                val videoArmor = offer.optJSONObject("cV")?.optString("relayArmor").orEmpty()
                if (voiceArmor.isNotEmpty() && videoArmor.isNotEmpty()) {
                    // A key ID that cannot be resolved ends the call here, as a missing relay does on the callee side.
                    ownRelay[ownRoles[0]] = VoiceV4RelayKeyIds.of(voiceArmor)?.takeIf { it.isNotEmpty() } ?: return fail()
                    ownRelay[ownRoles[1]] = VoiceV4RelayKeyIds.of(videoArmor)?.takeIf { it.isNotEmpty() } ?: return fail()
                    false
                } else {
                    true
                }
            } else {
                // Callee own relays: keyIDs derived from accept channel relayArmor (Port/listen use keyID/domain).
                val voiceKey = VoiceV4RelayKeyIds.of(accept.getJSONObject("ev").getString("relayArmor")) ?: return fail()
                val videoKey = VoiceV4RelayKeyIds.of(accept.getJSONObject("eV").getString("relayArmor")) ?: return fail()
                ownRelay[ownRoles[0]] = voiceKey
                ownRelay[ownRoles[1]] = videoKey
                false
            }
        }
        if (chooseCaller) {
            // The caller's receive relays are chosen here and announced in its ready.
            val voice = port.choose(emptySet()) ?: return fail()
            val video = port.choose(setOf(voice)) ?: return fail()
            synchronized(this) {
                ownRelay[ownRoles[0]] = voice
                ownRelay[ownRoles[1]] = video
            }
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
     * Relay handle loss on one own receive listen. The caller never re-chooses: its relays come from its offer, and the call
     * ends. The callee, before its accept has left, chooses a new relay and the host re-signs the accept with it; the choice runs
     * outside the monitor, and the result is applied only if the call has not ended, the accept has not left and this role's
     * relay is unchanged. After the accept, the call ends.
     */
    private fun relayLost(role: String): Boolean {
        val sid = own.getJSONObject(role).getString("sid")
        synchronized(this) {
            if (terminalReported.get()) return false
            if (announced || senderRole == 0) { handleLost(); return false }
        }
        val lostRelay: String
        val tried: Set<String>
        val other: Set<String>
        synchronized(this) {
            if (terminalReported.get()) return false
            if (announced) { handleLost(); return false }
            lostRelay = ownRelay.getValue(role)
            val triedHere = triedRelays.getOrPut(role) { HashSet() }
            triedHere.add(lostRelay)
            tried = HashSet(triedHere)
            other = ownRoles.filter { it != role }.mapNotNull { ownRelay[it] }.toSet()
        }
        val chosen = port.choose(tried + other) ?: run { synchronized(this) { handleLost() }; return false }
        val relays: Map<String, String> = synchronized(this) {
            if (terminalReported.get()) return false
            if (announced) { handleLost(); return false }
            if (ownRelay[role] != lostRelay) return false
            HashMap(ownRelay).also { it[role] = chosen }
        }
        // The host re-signs the accept with the new relay; a refusal ends the call.
        if (!onOwnRelaysChanged(relays)) { synchronized(this) { handleLost() }; return false }
        synchronized(this) {
            // The accept may have left while the host re-signed; then the old relay stays and the call ends.
            if (terminalReported.get()) return false
            if (announced) { handleLost(); return false }
            if (ownRelay[role] != lostRelay) return false
            enumOnce("relay_changed")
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
            if (!state.active && nowMs >= deadlineMs) { enumOnce("wait_timeout"); terminate("connection_lost"); return }
            if (state.active) {
                if (state.connectionLost(nowMs)) terminate("connection_lost")
                return
            }
        }
        attemptReady(nowMs)
    }

    /**
     * Starts the ready sends that are due, then returns at once. It never waits for a send: each send settles itself through
     * [settleReady] on the ready executor, so the caller may be the call monitor (start), the receive path or the tick.
     */
    private fun attemptReady(nowMs: Long) {
        val due = synchronized(this) {
            if (terminalReported.get() || !started || nowMs >= deadlineMs || nowMs < nextReadyAt ||
                state.ownVoiceSid !in listenReady || state.ownVideoSid !in listenReady) return
            if (senderRole == 1 && !callerReadySeen) return
            val built = announcement ?: buildAnnouncement(nowMs)?.also { announcement = it } ?: return
            val frames = peerRoles.indices.mapNotNull { kind ->
                val sid = peer.getJSONObject(peerRoles[kind]).getString("sid")
                // Already sent, or in flight on another round (a tick and a receive may overlap): never sent twice.
                if (sid in readySent || sid in readySending) return@mapNotNull null
                // Relay announce §4, §5.3: the ready goes to the peer's announced receive relay for this kind only.
                val relay = state.peerRelay(kind) ?: return@mapNotNull null
                readySending.add(sid)
                Triple(sid, relay, built.getValue(sid))
            }
            if (frames.isNotEmpty()) {
                announced = true
                readyOutstanding += frames.size
            }
            frames
        }
        due.forEach { (sid, relay, literal) ->
            // Each send settles exactly once, whether the executor runs it, throws, or the task itself fails.
            val settled = AtomicBoolean(false)
            fun settle(accepted: Boolean) { if (settled.compareAndSet(false, true)) settleReady(sid, accepted) }
            val launched = runCatching {
                readySender.execute {
                    // A throwing send counts as not accepted; the sid stays unsent and is retried on a later round.
                    val accepted = !terminalReported.get() &&
                        runCatching { port.sendControl(sid, relay, literal) }.getOrNull() == VoiceV4RelayReply.Accepted
                    settle(accepted)
                }
            }.isSuccess
            if (!launched) settle(false)
        }
    }

    /**
     * One ready send has finished. It registers its own result under the call monitor. When it is the last send of the open
     * round and some send of that round failed, the round backs off once (the call is not active yet).
     */
    private fun settleReady(sid: String, accepted: Boolean) {
        synchronized(this) {
            readySending.remove(sid)
            readyOutstanding -= 1
            if (!accepted) readyRoundFailed = true
            if (!terminalReported.get()) {
                if (!state.active && clock() >= deadlineMs) {
                    terminate("connection_lost")
                } else {
                    enumOnce(if (accepted) "ready_sent" else "ready_rejected")
                    if (accepted) {
                        readySent.add(sid)
                        state.noteOutboundReadyAccepted(sid, clock())
                    }
                    reportActive()
                }
            }
            if (readyOutstanding == 0) {
                if (readyRoundFailed && !state.active && !terminalReported.get()) {
                    nextReadyAt = clock() + readyBackoff
                    readyBackoff = (readyBackoff * 2).coerceAtMost(8_000L)
                }
                readyRoundFailed = false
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
            is VoiceV4ChannelState.Receive.Media -> if (state.active) {
                // A media control uses a sequence number of the channel it came on. On the voice channel the audio order is
                // told, so playout does not wait for a frame that will never come.
                if (received.mediaControl && sid == state.ownVoiceSid) enqueueInbound { port.markAudioControlSeq(received.seq) }
                enqueueInbound { port.media(received.kind, received.payload, received.seq, received.captureMs) }
            }
            is VoiceV4ChannelState.Receive.Ready -> {
                if (sid == state.ownVoiceSid) received.headerSeq?.let { seq -> enqueueInbound { port.markAudioControlSeq(seq) } }
                enumOnce("ready_received")
                if (senderRole == 1 && !callerReadySeen) {
                    callerReadySeen = true
                    // The callee's own ready goes out as soon as the caller's first verified ready has arrived, not on the
                    // next one-second tick. attemptReady only starts the sends, so this returns at once.
                    attemptReady(clock())
                }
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
        // Kind 2 is allowed only for a media caps object or a media control; both travel on the voice channel (role 0).
        val control = kind == 2 && (VoiceV4OpusLink.isCapsFrame(payload) || VoiceV4MediaControl.isFrame(payload))
        val routeKind = if (control) 0 else kind
        val (sid, relay, literal) = synchronized(this) {
            if (terminalReported.get() || !state.active || (kind !in 0..1 && !control)) return null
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
                   inboundWorker: VoiceV4InboundWorker? = null,
                   readySender: VoiceV4ReadySender? = null): VoiceV4CallRuntime? {
            val state = VoiceV4ChannelState.create(offer, accept, localEoa, nowMs, admission, port::isKnown) ?: return null
            if (startedAtMs !in 0..9007199254740991L || startedAtMs > nowMs) return null
            val deadline = minOf(offer.getLong("expiresAt"), startedAtMs + 60_000L)
            if (nowMs >= deadline) return null
            return VoiceV4CallRuntime(JSONObject(offer.toString()), JSONObject(accept.toString()), localEoa,
                state, port, signer, deadline, clock, onOwnListensReady, onHandleLost, onOwnRelaysChanged,
                inboundWorker ?: VoiceV4ThreadInboundWorker(), readySender ?: VoiceV4ThreadReadySender)
        }
    }
}

/** Runs one ready send. [execute] may run the task on another thread or, in tests, on the caller's thread. */
internal fun interface VoiceV4ReadySender {
    fun execute(task: () -> Unit)
}

/** Production ready sender: one daemon thread per send, so no send can hold the call monitor or the receive path. */
internal object VoiceV4ThreadReadySender : VoiceV4ReadySender {
    override fun execute(task: () -> Unit) {
        Thread(task, "voice-v4-ready").apply { isDaemon = true; start() }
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
