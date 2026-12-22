package com.beamio.app

import network.conet.chat.VoiceV4Wire
import network.conet.chat.VoiceV4RelaySession
import org.json.JSONObject

/** Authenticated four-channel state; transport and UI effects are owned by its caller. */
internal class VoiceV4ChannelState private constructor(
    private val offer: JSONObject,
    private val accept: JSONObject,
    private val localEoa: String,
    private val decoder: VoiceV4RelaySession,
    val ownVoiceSid: String,
    val ownVideoSid: String,
    val peerVoiceSid: String,
    val peerVideoSid: String,
    /** The peer's receive relays as announced (relay announce §5, §6). Seeded from the accept on the caller side. */
    private val peerTable: VoiceV4RelayAnnounce.Table,
    /** Relay announce §3: whether an announced relay is a qualifying node of this device's local table. */
    private val known: (String) -> Boolean,
) {
    /** One verified announcement: the peer's voice and video receive relays under one seq (§6). */
    data class Announce(val seq: Long, val voice: String, val video: String)

    sealed class Receive {
        /** [mediaControl]: an unsigned kind 2 media control (keyframe request, video on or off), already checked for this call. */
        data class Media(val kind: Int, val payload: ByteArray, val seq: Long, val captureMs: Long = 0L,
                         val mediaControl: Boolean = false) : Receive()
        data class Ready(val sid: String, val active: Boolean, val announce: Announce? = null,
                         val headerSeq: Long? = null) : Receive()
        data object PeerEnd : Receive()
        /** A verified announcement that is invalid before connect: the call fails (relay announce §3). */
        data object AnnounceInvalid : Receive()
    }

    private val inboundRole = if (localEoa == offer.getString("from")) 1 else 0
    private val peerEoa = if (inboundRole == 1) accept.getString("from") else offer.getString("from")
    private val channels = mapOf(
        ownVoiceSid to (if (inboundRole == 1) offer.getJSONObject("cv") else accept.getJSONObject("ev")),
        ownVideoSid to (if (inboundRole == 1) offer.getJSONObject("cV") else accept.getJSONObject("eV")),
    )
    private val windows = channels.keys.associateWith { VoiceV4ReceiveWindow() }
    private val controlSeq = HashMap<String, Long>()
    private val ownListening = HashSet<String>()
    private val peerReady = HashSet<String>()
    private val outboundReadyAccepted = HashSet<String>()
    private val hangupGate = VoiceV4HangupGate(offer.getString("callId"), offer.getString("sessionId"),
        peerEoa, inboundRole, channels.keys)
    val link = VoiceV4LinkHealth()
    var active = false
        private set
    var ended = false
        private set

    /** The peer's announced receive relay for kind 0 (voice) or 1 (video); null until one is known. */
    @Synchronized fun peerRelay(kind: Int): String? = when (kind) {
        0 -> peerTable.voice
        1 -> peerTable.video
        else -> null
    }

    /** A listen that dropped gives up its readiness until voice_ready arrives again (before active only). */
    @Synchronized fun dropOwnListen(sid: String) {
        if (!active) ownListening.remove(sid)
    }

    @Synchronized fun markOwnListenReady(sid: String, nowMs: Long): Boolean {
        if (ended || sid !in channels) return false
        ownListening.add(sid)
        maybeActivate(nowMs)
        return true
    }

    @Synchronized fun noteAcceptedUplink(nowMs: Long) = link.noteAcceptedUplink(nowMs)

    /** Only an explicit relay {ok:true} for the peer receiving sid counts. */
    @Synchronized fun noteOutboundReadyAccepted(sid: String, nowMs: Long): Boolean {
        if (ended || sid !in setOf(peerVoiceSid, peerVideoSid)) return false
        outboundReadyAccepted.add(sid)
        maybeActivate(nowMs)
        return true
    }

    @Synchronized fun connectionLost(nowMs: Long): Boolean {
        if (ended || !link.lost(nowMs)) return false
        ended = true
        return true
    }

    /** SSE carries B only. No header window advances until control authentication succeeds. */
    @Synchronized fun receive(sid: String, blob: ByteArray, nowMs: Long): Receive? {
        if (ended) return null
        if (sid !in channels) return null
        val decoded = decoder.decodeRelayBlob(sid, blob) ?: return null
        val header = decoded.header
        if ((header.kind == 0 && sid != ownVoiceSid) || (header.kind == 1 && sid != ownVideoSid)) return null
        if (!windows.getValue(sid).mayAdmit(header.seq)) return null
        val result = if (header.kind == 2) {
            val frame = runCatching { JSONObject(decoded.payload.toString(Charsets.UTF_8)) }.getOrNull() ?: return null
            when (frame.optString("type")) {
                "voice_channel_ready_v3" -> {
                    val announce = verifyReady(frame, sid, nowMs) ?: return null
                    Receive.Ready(sid, false, announce, header.seq)
                }
                // Media caps (section 3A.3): passed up as a kind 2 media frame; the host verifies and answers it.
                // It is a media control, so the voice channel's audio order is told its sequence (no hole to wait for).
                "voice_media_caps_v1" -> Receive.Media(2, decoded.payload, header.seq, header.captureMs, mediaControl = true)
                // Media controls count only while the call is active. A refused one is dropped before the header window moves.
                VoiceV4Bv01.PLI_TYPE, VoiceV4MediaControl.ENABLE_TYPE, VoiceV4MediaControl.DISABLE_TYPE -> {
                    if (!active || !VoiceV4MediaControl.accepts(frame, decoded.payload.size, offer.getString("callId"),
                            offer.getString("sessionId"), peerEoa, nowMs)) return null
                    Receive.Media(2, decoded.payload, header.seq, header.captureMs, mediaControl = true)
                }
                "voice_end_v1" -> {
                    if (!active) return null
                    val signedSeq = integer(frame.opt("seq")) ?: return null
                    if (signedSeq <= (controlSeq[sid] ?: 0L) ||
                        !hangupGate.accept(sid, inboundRole, header.seq, frame, nowMs)) return null
                    Receive.PeerEnd
                }
                else -> return null
            }
        } else Receive.Media(header.kind, decoded.payload, header.seq, header.captureMs)
        if (windows.getValue(sid).admit(header.seq).not()) return null
        if (result is Receive.Ready) {
            // Relay announce §3, §6: a verified announcement is judged against the local table, then adopted or ignored.
            val announce = result.announce ?: return null
            val verdict = if (!known(announce.voice) || !known(announce.video)) VoiceV4RelayAnnounce.Table.Verdict.INVALID
                else peerTable.verdict(announce.seq, announce.voice, announce.video)
            when (verdict) {
                VoiceV4RelayAnnounce.Table.Verdict.INVALID -> return if (active) null else Receive.AnnounceInvalid
                VoiceV4RelayAnnounce.Table.Verdict.ADOPT -> peerTable.adopt(announce.seq, announce.voice, announce.video)
                VoiceV4RelayAnnounce.Table.Verdict.STALE -> Unit
            }
        }
        link.noteAuthenticatedPeerFrame(nowMs)
        when (result) {
            is Receive.Ready -> {
                controlSeq[sid] = integer(JSONObject(decoded.payload.toString(Charsets.UTF_8)).opt("seq"))!!
                peerReady.add(sid)
                maybeActivate(nowMs)
                return result.copy(active = active)
            }
            Receive.PeerEnd -> {
                ended = true
                return result
            }
            else -> return result
        }
    }

    private fun maybeActivate(nowMs: Long) {
        if (!active && ownListening.size == 2 && peerReady.size == 2 && outboundReadyAccepted.size == 2) {
            active = true
            link.activate(nowMs)
        }
    }

    /**
     * Nine-key ready (relay announce §2): the signature covers voiceRelay and videoRelay. Null when the frame is
     * malformed, outside the time window or unauthenticated; such a frame is dropped without state change (§14.3).
     */
    private fun verifyReady(frame: JSONObject, sid: String, nowMs: Long): Announce? {
        return try {
            if (frame.keys().asSequence().toSet() != READY_KEYS ||
                frame.opt("callId") != offer.getString("callId") ||
                frame.opt("sessionId") != offer.getString("sessionId") || frame.opt("from") != peerEoa) return null
            val at = integer(frame.opt("at")) ?: return null
            val seq = integer(frame.opt("seq")) ?: return null
            val voice = frame.opt("voiceRelay") as? String ?: return null
            val video = frame.opt("videoRelay") as? String ?: return null
            if (!VoiceV4RelayAnnounce.idOk(voice) || !VoiceV4RelayAnnounce.idOk(video)) return null
            if (at < 0 || at > MAX_SAFE || seq <= (controlSeq[sid] ?: 0L) || seq > MAX_SAFE ||
                nowMs - at > 60_000L || at - nowMs > 5_000L) return null
            val canonical = VoiceV4RelayAnnounce.readyCanonical(frame.getString("type"), frame.getString("callId"),
                frame.getString("sessionId"), frame.getString("from"), at, seq, voice, video)
            if (VoiceV4Wire.recover(canonical, frame.getString("sig")) != peerEoa) return null
            Announce(seq, voice, video)
        } catch (_: Exception) { null }
    }

    companion object {
        private const val MAX_SAFE = 9007199254740991L
        private val READY_KEYS = setOf("type", "callId", "sessionId", "from", "at", "seq", "voiceRelay", "videoRelay", "sig")
        private fun integer(v: Any?): Long? = when (v) { is Int -> v.toLong(); is Long -> v; else -> null }

        fun create(offer: JSONObject, accept: JSONObject, localEoa: String, nowMs: Long,
                   admission: VoiceV4Admission,
                   known: (String) -> Boolean = VoiceV4RelayAnnounce::idOk): VoiceV4ChannelState? {
            if (localEoa != offer.optString("from") && localEoa != offer.optString("to")) return null
            if (admission.offerError(offer, offer.optString("to"), nowMs) != null ||
                admission.acceptError(offer, accept, offer.optString("from"), nowMs) != null) return null
            val decoder = admission.openRelaySession(offer, accept, localEoa, nowMs) ?: return null
            val caller = localEoa == offer.getString("from")
            val own = if (caller) offer else accept
            val peer = if (caller) accept else offer
            // Caller seeds peer receive relays from accept relayArmor → keyID (ready announces keyIDs; Port uses keyIDs).
            val table = if (caller) {
                val voiceKey = VoiceV4RelayKeyIds.of(accept.getJSONObject("ev").optString("relayArmor"))
                val videoKey = VoiceV4RelayKeyIds.of(accept.getJSONObject("eV").optString("relayArmor"))
                if (voiceKey.isNullOrBlank() || videoKey.isNullOrBlank()) return null
                VoiceV4RelayAnnounce.Table.of(voiceKey, videoKey)
            } else VoiceV4RelayAnnounce.Table.of(null, null)
            return VoiceV4ChannelState(JSONObject(offer.toString()), JSONObject(accept.toString()), localEoa, decoder,
                own.getJSONObject(if (caller) "cv" else "ev").getString("sid"),
                own.getJSONObject(if (caller) "cV" else "eV").getString("sid"),
                peer.getJSONObject(if (caller) "ev" else "cv").getString("sid"),
                peer.getJSONObject(if (caller) "eV" else "cV").getString("sid"),
                table, known)
        }
    }
}
