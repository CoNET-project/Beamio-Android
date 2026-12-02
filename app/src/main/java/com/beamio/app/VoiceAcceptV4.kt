package com.beamio.app

import org.json.JSONObject

/** Caller-side accept verification against the retained, independently verified V4 offer. */
object VoiceAcceptV4 {
    private val top = setOf("type", "proto", "callId", "sessionId", "from", "to", "createdAt", "expiresAt", "ev", "eV", "cv_pay", "cV_pay", "ev_pay", "eV_pay", "sig")
    private val payKeys = setOf("role", "temp", "notAfter", "maxBytes", "maxSeconds", "sig")
    private val roles = listOf("cv", "cV", "ev", "eV")

    fun payCanonical(temp: String, notAfter: Long, maxBytes: Long, maxSeconds: Long): String =
        listOf("conet.voice.sse.pay.v3", "temp=$temp", "notAfter=$notAfter", "maxBytes=$maxBytes", "maxSeconds=$maxSeconds").joinToString("\n")

    fun payDigest(accept: JSONObject): String = VoiceOfferV4.sha256Hex(roles.joinToString("\n") { role ->
        val p = accept.getJSONObject("${role}_pay")
        "role:$role temp:${p.getString("temp")} notAfter:${p.getLong("notAfter")} maxBytes:${p.getLong("maxBytes")} maxSeconds:${p.getLong("maxSeconds")} sig:${p.getString("sig")}"
    })

    fun canonical(accept: JSONObject, offer: JSONObject): String = listOf(
        "CoNET voice_call_accept_v4",
        "callId:${accept.getString("callId")}",
        "sessionId:${accept.getString("sessionId")}",
        "from:${accept.getString("from")}",
        "to:${accept.getString("to")}",
        "offerSigSha256:${VoiceOfferV4.sha256Hex(offer.getString("sig"))}",
        "chansDigest:${VoiceOfferV4.chansDigest(listOf("ev" to accept.getJSONObject("ev"), "eV" to accept.getJSONObject("eV")))}",
        "payDigest:${payDigest(accept)}",
        "createdAt:${accept.getLong("createdAt")}",
        "expiresAt:${accept.getLong("expiresAt")}",
    ).joinToString("\n")

    /** Returns a diagnostic for local tests only; callers silently discard every failure. */
    fun verify(
        accept: JSONObject, retainedOffer: JSONObject, localEoa: String, nowMs: Long,
        recover: (String, String) -> String?, armorFingerprint: (String) -> String?,
    ): String? {
        if (!VoiceV4Wire.keys(accept, top) || VoiceV4Wire.string(accept, "type") != "voice_call_accept_v1" ||
            VoiceV4Wire.uint(accept, "proto") != 4L) return "shape"
        val callId = VoiceV4Wire.string(accept, "callId") ?: return "id"
        val sessionId = VoiceV4Wire.string(accept, "sessionId") ?: return "id"
        val from = VoiceV4Wire.string(accept, "from") ?: return "address"
        val to = VoiceV4Wire.string(accept, "to") ?: return "address"
        val created = VoiceV4Wire.uint(accept, "createdAt") ?: return "time"
        val expires = VoiceV4Wire.uint(accept, "expiresAt") ?: return "time"
        val sig = VoiceV4Wire.string(accept, "sig") ?: return "sig"
        if (!VoiceV4Wire.id.matches(callId) || !VoiceV4Wire.id.matches(sessionId) ||
            !VoiceV4Wire.address.matches(from) || !VoiceV4Wire.address.matches(to) ||
            !VoiceV4Wire.signature.matches(sig)) return "shape"
        if (callId != retainedOffer.optString("callId") || sessionId != retainedOffer.optString("sessionId") ||
            from != retainedOffer.optString("to") || to != retainedOffer.optString("from") ||
            to != localEoa.lowercase()) return "offer_binding"
        val offerCreated = VoiceV4Wire.uint(retainedOffer, "createdAt") ?: return "offer_invalid"
        if (expires != VoiceV4Wire.uint(retainedOffer, "expiresAt") || created < offerCreated ||
            created > expires || nowMs > expires || created > nowMs + 300_000L) return "time"
        if (VoiceOfferV4.verify(retainedOffer, from, nowMs, recover, armorFingerprint) != null) return "offer_invalid"
        val channels = mutableMapOf<String, JSONObject>()
        for (role in roles) {
            val c = (if (role.startsWith("c")) retainedOffer else accept).optJSONObject(role) ?: return "channel"
            if (!VoiceV4Wire.channel(c)) return "channel"
            channels[role] = c
            if (role.startsWith("e")) {
                if (!VoicePgpAuth.verify(callId, sessionId, role, c.getString("temp"), c.getString("tempPgpFpr"),
                        c.optString("tempPgpArmor", ""), c.getJSONObject("auth"), expires, nowMs, armorFingerprint, recover) ||
                    c.getJSONObject("auth").getString("from") != from) return "auth"
            }
        }
        val sids = channels.values.map { it.getString("sid") }
        if (sids.toSet().size != 4 || sessionId in sids || callId in sids) return "sid"
        for (role in roles) {
            val p = accept.optJSONObject("${role}_pay") ?: return "pay"
            if (!VoiceV4Wire.keys(p, payKeys) || VoiceV4Wire.string(p, "role") != role ||
                VoiceV4Wire.string(p, "temp") != channels.getValue(role).getString("temp")) return "pay"
            val notAfter = VoiceV4Wire.uint(p, "notAfter") ?: return "pay"
            val maxBytes = VoiceV4Wire.uint(p, "maxBytes") ?: return "pay"
            val maxSeconds = VoiceV4Wire.uint(p, "maxSeconds") ?: return "pay"
            val paySig = VoiceV4Wire.string(p, "sig") ?: return "pay"
            // Reject the frozen milliseconds-as-seconds mutation without imposing an
            // undocumented equality between pay lifetime and the offer's expiry.
            if (notAfter < nowMs / 1000L || notAfter >= expires || !VoiceV4Wire.signature.matches(paySig)) return "pay"
            if (recover(payCanonical(p.getString("temp"), notAfter, maxBytes, maxSeconds), paySig)?.lowercase() != from) return "pay_sig"
        }
        val signer = recover(canonical(accept, retainedOffer), sig) ?: return "sig"
        if (signer.lowercase() != from) return "sig"
        return null
    }
}
