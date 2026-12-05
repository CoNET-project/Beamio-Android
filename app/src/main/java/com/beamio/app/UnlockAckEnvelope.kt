package com.beamio.app

import org.json.JSONObject

/**
 * The passcodeUnlock success ack that releases an incoming call's single authorize (v114 §133.5). [event] is the bare ack:
 * on the window channel it is the SDK's answer as returned; on the chat channel it is the `event` field of the SDK's
 * envelope `{action:"chatModuleEvent", event:{...}}` (see [ChatStartKeys.unwrapAck]). A failed ack, a reqId or eoa mismatch,
 * `unlocked` not true, or a blank eoa on either side never releases the unlock (fail closed).
 */
internal object UnlockAckEnvelope {
    fun isUnlockBareOk(event: JSONObject, expectedReqId: String?, unlockEoa: String): Boolean {
        if (expectedReqId.isNullOrBlank() || unlockEoa.isBlank()) return false
        if (event.optString("type") != "ack" || event.optString("reqId") != expectedReqId) return false
        if (!event.optBoolean("ok", false)) return false
        val result = event.optJSONObject("result") ?: return false
        val resultEoa = result.optString("eoa").trim().lowercase()
        return result.optBoolean("unlocked", false) && resultEoa.isNotEmpty() && resultEoa == unlockEoa
    }

    /**
     * The one release decision for both channels: passcodeUnlock, a non-blank callId, and [isUnlockBareOk]. The window channel
     * and the chat channel both ask this before the flow is told; the flow then authorizes once, since it clears the call's
     * entry on the first release.
     */
    fun releases(command: String, ack: JSONObject, expectedReqId: String?, unlockCallId: String, unlockEoa: String): Boolean =
        command == "passcodeUnlock" && unlockCallId.isNotBlank() && isUnlockBareOk(ack, expectedReqId, unlockEoa)
}
