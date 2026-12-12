package com.beamio.app

import network.conet.chat.VoiceV4Wire
import org.json.JSONObject
import java.util.Base64

/** Builds SI's existing v:3 listen from an already SDK-verified V4 accept. */
internal object VoiceV4RelayWire {
    fun listenCanonical(sid: String, wk: String, relayKeyId: String, timestampSec: Long): String =
        listOf("conet.voice.sse.listen.v3", sid, wk, relayKeyId.uppercase(), timestampSec.toString()).joinToString("|")

    fun listenCommand(channel: JSONObject, verifiedPay: JSONObject, payer: String, relayKeyId: String,
                      timestampSec: Long, tempSign: (sid: String, text: String) -> String?): JSONObject? {
      return try {
        val sid = channel.getString("sid")
        val wk = channel.getString("wk")
        val temp = channel.getString("temp")
        if (!Regex("^[0-9a-f]{32}$").matches(sid) ||
            !Regex("^0x[0-9a-f]{40}$").matches(temp) ||
            !Regex("^0x[0-9a-f]{40}$").matches(payer) ||
            relayKeyId.isBlank() || timestampSec !in 0L..9007199254740991L ||
            verifiedPay.optString("temp") != temp || verifiedPay.has("payer")) return null
        if (verifiedPay.optString("role") !in setOf("cv", "cV", "ev", "eV") ||
            VoiceV4Wire.recover(VoiceV4Wire.payCanonical(verifiedPay), verifiedPay.optString("sig")) != payer)
            return null
        val decoded = Base64.getDecoder().decode(wk)
        if (decoded.size != 32 || Base64.getEncoder().encodeToString(decoded) != wk) return null
        val canonical = listenCanonical(sid, wk, relayKeyId, timestampSec)
        val signature = tempSign(sid, canonical) ?: return null
        if (VoiceV4Wire.recover(canonical, signature) != temp) return null
        val pay = JSONObject(verifiedPay.toString()).put("payer", payer)
        JSONObject().put("command", "voice_listen").put("v", 3).put("sessionId", sid)
            .put("wk", wk).put("timestamp", timestampSec).put("temp", temp)
            .put("tempSig", signature).put("pay", pay)
      } catch (_: Exception) { null }
    }
}
