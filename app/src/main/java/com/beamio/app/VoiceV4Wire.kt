package com.beamio.app

import org.json.JSONObject
import java.util.Base64

/** Closed V4 wire primitives shared by offer and accept. */
internal object VoiceV4Wire {
    val id = Regex("^[0-9a-f]{32}$")
    val address = Regex("^0x[0-9a-f]{40}$")
    val signature = Regex("^0x[0-9a-fA-F]{130}$")
    private const val SAFE_MAX = 9_007_199_254_740_991L
    val channelKeys = setOf("sid", "key", "wk", "temp", "tempPgpFpr", "auth")
    /** Prepared channels may omit [relayArmor]; signed offer/accept channels must carry it (B6). */
    val channelOptional = channelKeys + "tempPgpArmor" + "relayArmor"

    fun keys(o: JSONObject, required: Set<String>, optional: Set<String> = emptySet()): Boolean {
        val actual = o.keys().asSequence().toSet()
        return actual.containsAll(required) && actual.all { it in required || it in optional }
    }

    fun string(o: JSONObject, key: String): String? = (o.opt(key) as? String)
    fun uint(o: JSONObject, key: String): Long? {
        val value = o.opt(key)
        if (value !is Int && value !is Long) return null
        val n = (value as Number).toLong()
        return n.takeIf { it in 0..SAFE_MAX }
    }

    fun base64(s: String): Boolean = runCatching {
        if (s.isEmpty() || s.length % 4 != 0 || !s.matches(Regex("^[A-Za-z0-9+/]+={0,2}$"))) return false
        Base64.getEncoder().encodeToString(Base64.getDecoder().decode(s)) == s
    }.getOrDefault(false)

    fun channel(c: JSONObject): Boolean {
        if (!keys(c, channelKeys, setOf("tempPgpArmor", "relayArmor"))) return false
        if (!id.matches(string(c, "sid") ?: return false)) return false
        if (!base64(string(c, "key") ?: return false) || !base64(string(c, "wk") ?: return false)) return false
        if (!address.matches(string(c, "temp") ?: return false)) return false
        val fpr = string(c, "tempPgpFpr") ?: return false
        if (fpr.isNotEmpty() && !Regex("^[0-9a-f]{40}$").matches(fpr)) return false
        if (c.has("tempPgpArmor") && string(c, "tempPgpArmor") == null) return false
        if (c.has("relayArmor") && string(c, "relayArmor").isNullOrBlank()) return false
        return c.optJSONObject("auth") != null
    }
}
