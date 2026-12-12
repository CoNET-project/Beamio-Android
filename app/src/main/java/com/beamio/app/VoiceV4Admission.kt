package com.beamio.app

import org.json.JSONObject
import network.conet.chat.VoiceV4RelaySession

/** The Android SDK is the sole authority for V4 offer and accept authentication. */
internal class VoiceV4Admission(
    private val verifyOffer: (JSONObject, String, Long) -> String?,
    private val verifyAccept: (JSONObject, JSONObject, String, Long) -> String?,
    private val openRelaySession: (JSONObject, JSONObject, String, Long) -> VoiceV4RelaySession?,
    private val verifyReceived: (JSONObject, JSONObject, JSONObject, String, Long) -> String?,
    private val matchesOutgoing: (JSONObject, JSONObject, String, Long) -> Boolean,
    private val matchesIncoming: (JSONObject, JSONObject, String, Long) -> Boolean,
) {
    fun offerError(offer: JSONObject, localEoa: String, nowMs: Long): String? =
        runCatching { verifyOffer(offer, localEoa, nowMs) }.getOrElse { "sdk_unavailable" }

    /** The exact retained, verified offer is required; syntax-only acceptShape cannot admit. */
    fun acceptError(offer: JSONObject, accept: JSONObject, localEoa: String, nowMs: Long): String? =
        runCatching { verifyAccept(offer, accept, localEoa, nowMs) }.getOrElse { "sdk_unavailable" }

    fun openRelaySession(offer: JSONObject, accept: JSONObject, localEoa: String, nowMs: Long): VoiceV4RelaySession? =
        openRelaySession.invoke(offer, accept, localEoa, nowMs)

    fun verifyReceived(offer: JSONObject, bridgeOffer: JSONObject, accept: JSONObject, localEoa: String, nowMs: Long): String? =
        verifyReceived.invoke(offer, bridgeOffer, accept, localEoa, nowMs)

    fun matchesOutgoing(payload: JSONObject, offer: JSONObject, localEoa: String, nowMs: Long): Boolean =
        matchesOutgoing.invoke(payload, offer, localEoa, nowMs)

    fun matchesIncoming(payload: JSONObject, offer: JSONObject, localEoa: String, nowMs: Long): Boolean =
        matchesIncoming.invoke(payload, offer, localEoa, nowMs)
}

/** A1-2: SDK public failure for a non-infrastructure relay key. */
internal const val RELAY_KEY_CHECK_FAILED = "relay_key_check_failed"
