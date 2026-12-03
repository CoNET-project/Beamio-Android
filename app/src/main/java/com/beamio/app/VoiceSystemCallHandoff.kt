package com.beamio.app

import org.json.JSONObject
import network.conet.chat.VoiceV4NativePayload

/** Fail-closed boundary between a PWA system-call request and the native call UI. */
internal object VoiceSystemCallHandoff {
    private fun exactInteger(value: Any?, expected: Long): Boolean =
        value is Number && value.toString() == expected.toString()

    fun isV4Outgoing(body: JSONObject): Boolean =
        body.optInt("dialerProto", 0) == 4 || body.optJSONObject("offer")?.optInt("proto", 0) == 4

    fun isV4Incoming(body: JSONObject): Boolean =
        body.optInt("proto", 0) == 4 || body.optJSONObject("offer")?.optInt("proto", 0) == 4

    fun v4DialError(body: JSONObject, localEoa: String, nowMs: Long): String? {
        val offer = body.optJSONObject("offer") ?: return "missing_offer"
        if (!exactInteger(body.opt("dialerProto"), 4L) ||
            listOf("prepareId", "dialId").any { body.opt(it) !is String || body.optString(it).isBlank() } ||
            body.opt("displayName") !is String ||
            !exactInteger(body.opt("offerCreatedAt"), offer.optLong("createdAt"))) return "missing_handoff_field"
        if (offer.optString("from") != localEoa ||
            offer.optString("to") != body.optString("peerAddress") ||
            offer.optString("callId") != body.optString("callId") ||
            offer.optString("sessionId") != body.optString("sessionId") ||
            offer.optLong("createdAt") != body.optLong("offerCreatedAt")) return "binding_mismatch"
        VoiceV4Admission.offerError(offer, offer.optString("to"), nowMs)?.let { return it }
        return if (VoiceV4NativePayload.matchesOutgoing(body, offer, localEoa, nowMs)) null else "sdk_payload_mismatch"
    }

    fun v4IncomingError(body: JSONObject, localEoa: String, nowMs: Long): String? {
        val offer = body.optJSONObject("offer") ?: return "missing_offer"
        if (!exactInteger(body.opt("proto"), 4L) ||
            offer.optString("to") != localEoa || body.optString("to") != localEoa ||
            offer.optString("from") != body.optString("peerAddress") ||
            offer.optString("callId") != body.optString("callId") ||
            offer.optString("sessionId") != body.optString("sessionId")) return "binding_mismatch"
        val allowed = setOf("proto", "callId", "sessionId", "peerAddress", "to", "offer",
            "displayName", "claimedTag", "claimedAddress", "identityWarning")
        if (body.keys().asSequence().any { it !in allowed }) return "binding_mismatch"
        VoiceV4Admission.offerError(offer, localEoa, nowMs)?.let { return it }
        // UI-only caller labels are not authentication inputs to the SDK's six-field r4 bridge.
        val signedPayload = JSONObject().put("proto", 4).put("callId", body.opt("callId"))
            .put("sessionId", body.opt("sessionId")).put("peerAddress", body.opt("peerAddress"))
            .put("to", body.opt("to")).put("offer", offer)
        return if (VoiceV4NativePayload.matchesIncoming(signedPayload, offer, localEoa, nowMs)) null else "sdk_payload_mismatch"
    }

    /** A legacy label with no legacy keys must never be promoted to Telecom RINGING. */
    fun hasV3CallerMaterial(body: JSONObject): Boolean {
        if (body.optInt("proto", 0) != 3 || isV4Incoming(body)) return false
        fun publicArmor(field: String): Boolean = runCatching {
            String(java.util.Base64.getDecoder().decode(body.getString(field)), Charsets.UTF_8)
                .contains("BEGIN PGP PUBLIC KEY BLOCK")
        }.getOrDefault(false)
        return publicArmor("callerPgp") && publicArmor("callerRoute")
    }
}
