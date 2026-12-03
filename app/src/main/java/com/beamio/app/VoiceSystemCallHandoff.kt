package com.beamio.app

import org.json.JSONObject

/** Fail-closed boundary between a PWA system-call request and the native call UI. */
internal object VoiceSystemCallHandoff {
    fun v4DialError(body: JSONObject, localEoa: String, nowMs: Long): String? {
        val offer = body.optJSONObject("offer") ?: return "missing_offer"
        if (offer.optString("from") != localEoa ||
            offer.optString("to") != body.optString("peerAddress") ||
            offer.optString("callId") != body.optString("callId") ||
            offer.optString("sessionId") != body.optString("sessionId")) return "binding_mismatch"
        return VoiceV4Admission.offerError(offer, offer.optString("to"), nowMs)
    }

    /** A legacy label with no legacy keys must never be promoted to Telecom RINGING. */
    fun hasV3CallerMaterial(body: JSONObject): Boolean {
        if (body.optInt("proto", 0) != 3) return false
        fun publicArmor(field: String): Boolean = runCatching {
            String(java.util.Base64.getDecoder().decode(body.getString(field)), Charsets.UTF_8)
                .contains("BEGIN PGP PUBLIC KEY BLOCK")
        }.getOrDefault(false)
        return publicArmor("callerPgp") && publicArmor("callerRoute")
    }
}
