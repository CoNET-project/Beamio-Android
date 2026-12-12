package com.beamio.app

import org.json.JSONObject

/**
 * The relay-loss end (F7) frame sent to the peer's main mailbox when this device's relay handle is lost.
 * It is the pre-connect cancel frame: the same nine keys with proto 4, expiresAt taken from the call's offer,
 * and no other key. The SDK admission drops any other shape. The construction is a pure function so the frame
 * that is sent is the frame that is tested.
 */
internal object VoicePeerEndFrame {
    /**
     * The frame's expiresAt: the voice signal lifetime after the frame's own createdAt. Never the offer's expiry:
     * the new SDK checks `nowMs <= expiresAt` on the frame itself, so an offer-expiry frame would be dropped for a
     * call that runs past the offer's lifetime.
     */
    fun expiresAtFor(createdAtMs: Long): Long = createdAtMs + BeamioNativeVoiceSignaling.VOICE_SIGNAL_LIFETIME_MS

    fun build(localEoa: String, peerEoa: String, callId: String, sessionId: String,
              expiresAtMs: Long, nowMs: Long): JSONObject =
        JSONObject()
            .put("type", "voice_end_v1")
            .put("proto", 4)
            .put("callId", callId)
            .put("sessionId", sessionId)
            .put("from", localEoa.trim().lowercase())
            .put("to", peerEoa.trim().lowercase())
            .put("createdAt", nowMs)
            .put("expiresAt", expiresAtMs)
            .put("timestamp", nowMs)
}
