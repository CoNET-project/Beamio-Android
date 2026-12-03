package com.beamio.app

import org.json.JSONObject

/** An HTTP 2xx response is not a delivery receipt unless SI explicitly returns ok:true. */
internal sealed class VoiceV4RelayReply {
    data object Accepted : VoiceV4RelayReply()
    data object TargetMissing : VoiceV4RelayReply()
    data object Unknown : VoiceV4RelayReply()

    companion object {
        fun parse(status: Int, body: String): VoiceV4RelayReply {
            if (status !in 200..299) return Unknown
            val result = runCatching { JSONObject(body) }.getOrNull() ?: return Unknown
            return when {
                result.opt("ok") == true -> Accepted
                result.opt("ok") == false && result.optString("error") == "target_voice_session_not_found" -> TargetMissing
                else -> Unknown
            }
        }
    }
}
