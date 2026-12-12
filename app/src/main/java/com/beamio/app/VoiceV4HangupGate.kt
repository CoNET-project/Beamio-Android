package com.beamio.app

import network.conet.chat.VoiceV4EndFrameGate
import org.json.JSONObject

/** Binds an authenticated SDK end action to this call's receiving channel. */
class VoiceV4HangupGate(
    callId: String,
    sessionId: String,
    peerEoa: String,
    private val peerRole: Int,
    private val inboundSids: Set<String>,
) {
    companion object {
        const val AT_PAST_MS = VoiceV4EndFrameGate.MAX_PAST_MS
        const val AT_FUTURE_MS = VoiceV4EndFrameGate.MAX_FUTURE_MS
        fun canonical(frame: JSONObject): String = VoiceV4EndFrameGate.canonical(frame)
    }

    private val sdkGate = VoiceV4EndFrameGate(callId, sessionId, peerEoa, peerRole)

    /** True once only; caller must immediately end media, Telecom and page, then Forget local sid. */
    @Synchronized fun accept(sid: String, role: Int, headerSeq: Long, frame: JSONObject, nowMs: Long): Boolean {
        if (sid !in inboundSids || role != peerRole || headerSeq !in 0L..0xffff_fffeL) return false
        // CVC2 header seq and signed control seq are independent r2 counters.
        return sdkGate.admit(frame, role, nowMs)
    }
}
