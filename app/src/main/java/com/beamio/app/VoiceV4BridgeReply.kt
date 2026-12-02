package com.beamio.app

import org.json.JSONObject

/** The page sees the agreed result payload, not a second nested SDK acknowledgement. */
internal object VoiceV4BridgeReply {
    fun result(action: String, sdk: JSONObject): JSONObject? {
        if (sdk.opt("ok") != true) return null
        return when (action) {
            "voiceEphemeralPrepare" -> {
                val channel = sdk.optJSONObject("channel") ?: return null
                JSONObject().put("channel", channel)
            }
            "voiceEphemeralForget" -> JSONObject()
            else -> null
        }
    }
}
