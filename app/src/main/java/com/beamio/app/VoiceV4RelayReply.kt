package com.beamio.app

import org.json.JSONObject

/** An HTTP 2xx response is not a delivery receipt unless SI explicitly returns ok:true. */
internal sealed class VoiceV4RelayReply {
    data object Accepted : VoiceV4RelayReply()
    data object TargetMissing : VoiceV4RelayReply()
    /** session_conflict: the relay still holds the old socket; retryable, not a build failure (F2). */
    data object SessionConflict : VoiceV4RelayReply()
    /** pool_full: retryable on the same relay through another entry (F2). */
    data object PoolFull : VoiceV4RelayReply()
    /** voice_temp_reused: an explicit refusal of the temp key; the call fails at once, with no retry. */
    data object TempReused : VoiceV4RelayReply()
    data object Unknown : VoiceV4RelayReply()

    companion object {
        fun parse(status: Int, body: String): VoiceV4RelayReply {
            if (status !in 200..299) return Unknown
            val result = runCatching { JSONObject(body) }.getOrNull() ?: return Unknown
            return when {
                result.opt("ok") == true -> Accepted
                result.opt("ok") == false && result.optString("error") == "target_voice_session_not_found" -> TargetMissing
                result.opt("ok") == false && result.optString("error") == "session_conflict" -> SessionConflict
                result.opt("ok") == false && result.optString("error") == "pool_full" -> PoolFull
                result.opt("ok") == false && result.optString("error") == "voice_temp_reused" -> TempReused
                else -> Unknown
            }
        }
    }
}
