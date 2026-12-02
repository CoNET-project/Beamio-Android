package com.beamio.app

import org.json.JSONObject

/** Authenticates the established CVC2 end frame before any Telecom or media state changes. */
class VoiceV4HangupGate(
    private val callId: String,
    private val sessionId: String,
    private val peerEoa: String,
    private val peerRole: Int,
    private val inboundSids: Set<String>,
) {
    companion object {
        // Provisional T_sys policy: separate from the 25s link-loss and 300s offer windows.
        // The protocol owner must replace these after device clock/transport measurements (§8.1).
        const val AT_PAST_MS = 60_000L
        const val AT_FUTURE_MS = 5_000L
        private val FIELDS = setOf("type", "callId", "sessionId", "from", "at", "seq", "sig")

        fun canonical(frame: JSONObject): String = VoiceFrameV2.canonicalText(
            frame.getString("type"), frame.getString("callId"), frame.getString("sessionId"),
            frame.getString("from"), frame.getLong("at"), frame.getLong("seq"),
        )
    }
    private val accepted = HashMap<String, Long>()
    private var ended = false

    /** Returns true exactly once for a signed, fresh end from this call's peer and direction. */
    @Synchronized fun accept(sid: String, role: Int, headerSeq: Long, frame: JSONObject, nowMs: Long): Boolean {
        if (ended || sid !in inboundSids || role != peerRole || !VoiceV4Wire.keys(frame, FIELDS)) return false
        if (VoiceV4Wire.string(frame, "type") != "voice_end_v1" ||
            VoiceV4Wire.string(frame, "callId") != callId || VoiceV4Wire.string(frame, "sessionId") != sessionId ||
            VoiceV4Wire.string(frame, "from") != peerEoa) return false
        val at = VoiceV4Wire.uint(frame, "at") ?: return false
        val seq = VoiceV4Wire.uint(frame, "seq") ?: return false
        val sig = VoiceV4Wire.string(frame, "sig") ?: return false
        if (seq == 0L || seq != headerSeq || seq <= (accepted[sid] ?: 0L) ||
            at < nowMs - AT_PAST_MS || at > nowMs + AT_FUTURE_MS || !VoiceV4Wire.signature.matches(sig)) return false
        if (BeamioNativeEthSigner.recoverAddress(canonical(frame), sig)?.lowercase() != peerEoa) return false
        accepted[sid] = seq
        ended = true
        return true
    }
}
