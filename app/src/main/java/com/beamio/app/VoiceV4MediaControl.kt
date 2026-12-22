package com.beamio.app

import org.json.JSONObject

/**
 * The unsigned kind 2 media controls of an active call: keyframe request, video on, video off. They are authenticated by the
 * sealed channel and carry no signature. The field rules mirror the SDK's internal `MediaControl`. A media control never
 * touches the signed control sequence, never makes a call active, never changes a relay and never ends a call.
 */
internal object VoiceV4MediaControl {
    const val ENABLE_TYPE = "voice_video_enable_v1"
    const val DISABLE_TYPE = "voice_video_disable_v1"
    const val MAX_BYTES = 1024
    private const val PAST_MS = 60_000L
    private const val FUTURE_MS = 5_000L
    private val HEX32 = Regex("^[0-9a-f]{32}$")

    /** True for exactly the three media control types; every other type (media caps included) is not one of them. */
    fun isType(type: String?): Boolean = type == VoiceV4Bv01.PLI_TYPE || type == ENABLE_TYPE || type == DISABLE_TYPE

    /** Send side: true when a kind 2 payload is a media control of acceptable size. */
    fun isFrame(payload: ByteArray): Boolean {
        if (payload.size > MAX_BYTES || payload.isEmpty() || payload[0] != '{'.code.toByte()) return false
        val obj = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull() ?: return false
        return isType(obj.opt("type") as? String)
    }

    /** Receive side: judges one control of [bytes] bytes against this call. [nowMs] is the local wall clock. */
    fun accepts(frame: JSONObject, bytes: Int, callId: String, sessionId: String, peerEoa: String, nowMs: Long): Boolean {
        val type = frame.opt("type") as? String
        if (bytes > MAX_BYTES || !isType(type)) return false
        val call = frame.opt("callId") as? String ?: return false
        val session = frame.opt("sessionId") as? String ?: return false
        if (!HEX32.matches(call) || call != callId || !HEX32.matches(session) || session != sessionId) return false
        val from = frame.opt("from") as? String ?: return false
        if (!from.equals(peerEoa, ignoreCase = true)) return false
        val at = integer(frame.opt("at")) ?: return false
        if (at < nowMs - PAST_MS || at > nowMs + FUTURE_MS) return false
        return type != ENABLE_TYPE || integer(frame.opt("v")) in VIDEO_VERSIONS
    }

    /** This device's keyframe request: the same five fields the SDK receiver sends. */
    fun pli(callId: String, sessionId: String, from: String, atMs: Long): JSONObject =
        JSONObject().put("type", VoiceV4Bv01.PLI_TYPE).put("callId", callId).put("sessionId", sessionId)
            .put("from", from).put("at", atMs)

    /** This device's "camera on": the six fields the SDK builds; [v] is 3 for BV01 and 2 for the older video line. */
    fun enable(callId: String, sessionId: String, from: String, atMs: Long, v: Int): JSONObject =
        disable(callId, sessionId, from, atMs).put("type", ENABLE_TYPE).put("v", v)

    /** This device's "camera off". */
    fun disable(callId: String, sessionId: String, from: String, atMs: Long): JSONObject =
        JSONObject().put("type", DISABLE_TYPE).put("callId", callId).put("sessionId", sessionId)
            .put("from", from).put("at", atMs)

    private val VIDEO_VERSIONS = setOf<Long?>(2L, 3L)
    private fun integer(v: Any?): Long? = when (v) { is Int -> v.toLong(); is Long -> v; else -> null }
}
