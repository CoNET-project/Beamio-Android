package com.beamio.app

import org.json.JSONObject
import java.security.MessageDigest

/**
 * Offer v4 verification (v108 §108.2–108.4, §108.7; v122 §141). Pure: injected recover and armor fingerprint.
 * Public v1 / v3 messages are not handled here (v137 §157: refused by schema).
 */
object VoiceOfferV4 {
    const val TYPE = "voice_call_offer_v1"
    const val PROTO = 4
    private val TOP_KEYS = setOf("type", "proto", "callId", "sessionId", "from", "to", "codec", "createdAt", "expiresAt", "timestamp", "cv", "cV", "sig")
    private val CHANNEL_KEYS = setOf("sid", "key", "wk", "temp", "tempPgpFpr", "tempPgpArmor", "auth")
    /** V4 §1: call and channel identifiers are independent 128-bit locators. */
    private val CALL_ID = VoiceV4Wire.id
    private val SESSION_ID = VoiceV4Wire.id
    const val CODEC = "opus"

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** §108.3: one line per channel (role, sid, key, wk, temp, tempPgpFpr, armorSha256), joined by \n, no trailing newline. */
    fun chansDigest(channels: List<Pair<String, JSONObject>>): String {
        val text = channels.joinToString("\n") { (role, c) ->
            val armor = c.optString("tempPgpArmor", "")
            val armorSha = if (armor.isEmpty()) "" else sha256Hex(armor)
            "role:$role sid:${c.optString("sid")} key:${c.optString("key")} wk:${c.optString("wk")} " +
                "temp:${c.optString("temp")} tempPgpFpr:${c.optString("tempPgpFpr")} armorSha256:$armorSha"
        }
        return sha256Hex(text)
    }

    /** §108.4 canonical (timestamp is createdAt). */
    fun canonicalOffer(callId: String, sessionId: String, from: String, to: String, createdAt: Long, expiresAt: Long, codec: String, chansDigest: String): String =
        listOf(
            "CoNET voice_call_offer_v4",
            "callId:$callId",
            "sessionId:$sessionId",
            "from:${from.lowercase()}",
            "to:${to.lowercase()}",
            "createdAt:$createdAt",
            "expiresAt:$expiresAt",
            "timestamp:$createdAt",
            "codec:$codec",
            "chansDigest:$chansDigest",
        ).joinToString("\n")

    /** True when the offer has exactly the v4 keys (unknown keys are refused). */
    fun keysOk(offer: JSONObject): Boolean = offer.keys().asSequence().toSet() == TOP_KEYS

    /**
     * Full receiver check. Returns the failure reason, or null when the offer is valid.
     * Any failure refuses the whole offer silently (§108.7 step 1).
     */
    fun verify(
        offer: JSONObject,
        localEoa: String,
        nowMs: Long,
        recover: (String, String) -> String?,
        armorFingerprint: (String) -> String?,
    ): String? {
        if (VoiceV4Wire.string(offer, "type") != TYPE || VoiceV4Wire.uint(offer, "proto") != PROTO.toLong()) return "shape"
        if (!keysOk(offer)) return "unknown_key"
        val callId = VoiceV4Wire.string(offer, "callId") ?: return "call_id"
        val sessionId = VoiceV4Wire.string(offer, "sessionId") ?: return "session_id"
        val from = VoiceV4Wire.string(offer, "from") ?: return "from"
        val to = VoiceV4Wire.string(offer, "to") ?: return "to"
        val createdAt = VoiceV4Wire.uint(offer, "createdAt") ?: return "time"
        val expiresAt = VoiceV4Wire.uint(offer, "expiresAt") ?: return "time"
        val codec = VoiceV4Wire.string(offer, "codec") ?: return "codec"
        val sig = VoiceV4Wire.string(offer, "sig") ?: return "missing"
        if (!CALL_ID.matches(callId)) return "call_id"
        if (!SESSION_ID.matches(sessionId)) return "session_id"
        if (!VoiceV4Wire.address.matches(from) || !VoiceV4Wire.address.matches(to)) return "address"
        if (codec.isBlank()) return "codec"
        if (!VoiceV4Wire.signature.matches(sig)) return "missing"
        if (expiresAt < createdAt) return "time"
        if (VoiceV4Wire.uint(offer, "timestamp") != createdAt) return "timestamp"
        if (to != localEoa.trim().lowercase()) return "not_for_local"
        if (nowMs > expiresAt) return "expired"
        if (createdAt > nowMs + 300_000L) return "future"
        val cv = offer.optJSONObject("cv") ?: return "channel"
        val cV = offer.optJSONObject("cV") ?: return "channel"
        if (!channelKeysOk(cv) || !channelKeysOk(cV)) return "channel_unknown_key"
        if (cv.getString("sid") == cV.getString("sid") || cv.getString("sid") == sessionId || cV.getString("sid") == sessionId) return "channel_sid"
        val digest = chansDigest(listOf("cv" to cv, "cV" to cV))
        val text = canonicalOffer(callId, sessionId, from, to, createdAt, expiresAt, codec, digest)
        val signer = recover(text, sig) ?: return "sig"
        if (!signer.equals(from, ignoreCase = true)) return "sig_signer"
        for ((role, c) in listOf("cv" to cv, "cV" to cV)) {
            val ok = VoicePgpAuth.verify(
                callId, sessionId, role, c.optString("temp"), c.optString("tempPgpFpr"), c.optString("tempPgpArmor", ""),
                c.optJSONObject("auth") ?: return "auth", expiresAt, nowMs, armorFingerprint, recover,
            )
            if (!ok || c.getJSONObject("auth").getString("from") != from) return "channel_auth:$role"
        }
        return null
    }

    private fun channelKeysOk(c: JSONObject): Boolean = VoiceV4Wire.channel(c)
}
