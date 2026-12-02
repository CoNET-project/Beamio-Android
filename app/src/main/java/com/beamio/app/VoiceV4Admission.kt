package com.beamio.app

import network.conet.chat.VoiceV4Wire as SdkVoiceV4Wire
import org.json.JSONObject

/** The Android SDK is the sole authority for V4 offer and accept authentication. */
internal object VoiceV4Admission {
    fun offerError(offer: JSONObject, localEoa: String, nowMs: Long): String? =
        runCatching { SdkVoiceV4Wire.verifyOffer(offer, localEoa, nowMs) }.getOrElse { "sdk_unavailable" }

    /** The exact retained, verified offer is required; syntax-only acceptShape cannot admit. */
    fun acceptError(offer: JSONObject, accept: JSONObject, localEoa: String, nowMs: Long): String? =
        runCatching { SdkVoiceV4Wire.verifyAccept(offer, accept, localEoa, nowMs) }.getOrElse { "sdk_unavailable" }
}
