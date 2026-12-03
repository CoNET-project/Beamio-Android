package com.beamio.app

import network.conet.chat.VoiceV4Wire
import org.json.JSONObject
import java.security.SecureRandom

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
) {
    interface Port {
        fun listen(sid: String, channel: JSONObject, pay: JSONObject,
                   onReady: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean
        fun send(sid: String, literal: ByteArray): VoiceV4RelayReply
        fun media(kind: Int, payload: ByteArray)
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
    private val nextHeader = HashMap<String, Long>()
    private val nextControl = HashMap<String, Long>()
    private val listenReady = HashSet<String>()
    private val readySent = HashSet<String>()
    private val readySending = HashSet<String>()
    private val readyLiteral = HashMap<String, ByteArray>()
    private var nextReadyAt = 0L
    private var readyBackoff = 1_000L
    private var started = false
    private var activeReported = false
    private var terminalReported = false

    @Synchronized fun start(nowMs: Long): Boolean {
        if (started || terminalReported || nowMs >= deadlineMs) return false
        started = true
        ownRoles.forEach { role ->
            val channel = own.getJSONObject(role)
            val sid = channel.getString("sid")
            if (!port.listen(sid, channel, accept.getJSONObject("${role}_pay"),
                    { onListenReady(sid, clock()) },
                    { blob -> onBlob(sid, blob, clock()) })) {
                terminate("connection_lost")
                return false
            }
        }
        return true
    }

    fun onListenReady(sid: String, nowMs: Long) {
        synchronized(this) {
            if (terminalReported || nowMs >= deadlineMs || !state.markOwnListenReady(sid, nowMs)) return
            listenReady.add(sid)
        }
        attemptReady(nowMs)
    }

    /** Retries the same signed ready bytes through the port until an explicit relay acceptance. */
    fun tick(nowMs: Long) {
        synchronized(this) {
            if (terminalReported) return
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
            if (terminalReported || !started || nowMs >= deadlineMs || nowMs < nextReadyAt ||
                state.ownVoiceSid !in listenReady || state.ownVideoSid !in listenReady) return
            peerRoles.mapNotNull { role ->
                val sid = peer.getJSONObject(role).getString("sid")
                if (sid in readySent || sid in readySending) return@mapNotNull null
                val literal = readyLiteral[sid] ?:
                    (controlLiteral(role, "voice_channel_ready_v3", nowMs)?.also { readyLiteral[sid] = it }
                        ?: return@mapNotNull null)
                readySending.add(sid)
                sid to literal
            }
        }
        frames.forEach { (sid, literal) ->
            val accepted = port.send(sid, literal) == VoiceV4RelayReply.Accepted
            synchronized(this) {
                readySending.remove(sid)
                if (terminalReported) return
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
            if (frames.isNotEmpty() && !state.active &&
                frames.any { (sid, _) -> sid !in readySent }) {
                nextReadyAt = nowMs + readyBackoff
                readyBackoff = (readyBackoff * 2).coerceAtMost(8_000L)
            }
        }
    }

    @Synchronized fun onBlob(sid: String, blob: ByteArray, nowMs: Long) {
        if (terminalReported) return
        if (!state.active && nowMs >= deadlineMs) {
            terminate("connection_lost")
            return
        }
        when (val received = state.receive(sid, blob, nowMs)) {
            is VoiceV4ChannelState.Receive.Media -> if (state.active) port.media(received.kind, received.payload)
            is VoiceV4ChannelState.Receive.Ready -> reportActive()
            VoiceV4ChannelState.Receive.PeerEnd -> terminate("authenticated_peer_end")
            null -> Unit
        }
    }

    fun sendMedia(kind: Int, payload: ByteArray, nowMs: Long): Boolean {
        val (sid, literal) = synchronized(this) {
            if (terminalReported || hangingUp || !state.active || kind !in 0..1) return false
            val role = peerRoles[kind]
            val frame = literal(role, kind, payload, nowMs) ?: return false
            peer.getJSONObject(role).getString("sid") to frame
        }
        if (port.send(sid, literal) != VoiceV4RelayReply.Accepted) return false
        state.noteAcceptedUplink(clock())
        return true
    }

    private var hangingUp = false

    fun hangup(nowMs: Long) {
        val endFrame = synchronized(this) {
            if (terminalReported || hangingUp) return
            hangingUp = true
            val role = peerRoles.first()
            if (state.active) controlLiteral(role, "voice_end_v1", nowMs)?.let {
                peer.getJSONObject(role).getString("sid") to it
            } else null
        }
        if (endFrame != null) port.send(endFrame.first, endFrame.second)
        synchronized(this) { terminate("local_hangup") }
    }

    /** Local disposal, without sending any peer control or fabricating a terminal cause. */
    @Synchronized fun stop() {
        if (terminalReported) return
        terminalReported = true
        port.close()
    }

    private fun controlLiteral(role: String, type: String, nowMs: Long): ByteArray? {
        val sid = peer.getJSONObject(role).getString("sid")
        val seq = (nextControl[sid] ?: 0L) + 1
        val frame = JSONObject().put("type", type).put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("from", localEoa)
            .put("at", nowMs).put("seq", seq)
        val signature = signer(VoiceV4HangupGate.canonical(frame)) ?: return null
        if (VoiceV4Wire.recover(VoiceV4HangupGate.canonical(frame), signature) != localEoa) return null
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
        if (state.active && !activeReported) { activeReported = true; port.active() }
    }

    private fun terminate(cause: String) {
        if (terminalReported) return
        terminalReported = true
        port.terminal(cause)
        port.close()
    }

    companion object {
        fun create(offer: JSONObject, accept: JSONObject, localEoa: String, nowMs: Long, startedAtMs: Long,
                   port: Port, signer: (String) -> String?, clock: () -> Long = System::currentTimeMillis): VoiceV4CallRuntime? {
            val state = VoiceV4ChannelState.create(offer, accept, localEoa, nowMs) ?: return null
            if (startedAtMs !in 0..9007199254740991L || startedAtMs > nowMs) return null
            val deadline = minOf(offer.getLong("expiresAt"), startedAtMs + 60_000L)
            if (nowMs >= deadline) return null
            return VoiceV4CallRuntime(JSONObject(offer.toString()), JSONObject(accept.toString()), localEoa,
                state, port, signer, deadline, clock)
        }
    }
}
