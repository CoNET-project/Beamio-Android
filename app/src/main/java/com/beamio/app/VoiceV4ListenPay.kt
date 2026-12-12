package com.beamio.app

import network.conet.chat.VoiceV4Wire
import org.json.JSONObject

/**
 * Local listen pay (r7 / B6 P1′): never on offer/accept; signed by the listener EOA only.
 * First listen: [firstNotAfterSec] = floor(offer.expiresAt/1000).
 * P13 relisten: [resignNotAfterSec] = floor(nowMs/1000) + [RESIGN_VALID_SEC].
 */
internal object VoiceV4ListenPay {
    /** 48h − 300s clock-skew margin (B6 §6 P13). */
    const val RESIGN_VALID_SEC = 172_500L

    fun firstNotAfterSec(offerExpiresAtMs: Long): Long = offerExpiresAtMs / 1_000L

    fun resignNotAfterSec(nowMs: Long): Long = nowMs / 1_000L + RESIGN_VALID_SEC

    fun unsigned(role: String, temp: String, notAfterSec: Long): JSONObject =
        JSONObject()
            .put("role", role)
            .put("temp", temp)
            .put("notAfter", notAfterSec)
            .put("maxBytes", 0L)
            .put("maxSeconds", 0L)

    /**
     * Signs [unsigned] with the listener wallet. Result has no `payer` —
     * [VoiceV4RelayWire.listenCommand] adds it. Null when the signer fails or recovers wrong.
     */
    fun sign(unsigned: JSONObject, listenerEoa: String, signer: (String) -> String?): JSONObject? {
        if (unsigned.has("payer") || unsigned.has("sig")) return null
        val canonical = VoiceV4Wire.payCanonical(unsigned)
        val sig = signer(canonical) ?: return null
        if (VoiceV4Wire.recover(canonical, sig)?.lowercase() != listenerEoa.lowercase()) return null
        return JSONObject(unsigned.toString()).put("sig", sig)
    }

    fun forListen(
        role: String,
        channel: JSONObject,
        offerExpiresAtMs: Long,
        listenerEoa: String,
        signer: (String) -> String?,
        reconnect: Boolean,
        nowMs: Long,
    ): JSONObject? {
        val notAfter = if (reconnect) resignNotAfterSec(nowMs) else firstNotAfterSec(offerExpiresAtMs)
        return sign(unsigned(role, channel.getString("temp"), notAfter), listenerEoa, signer)
    }
}
