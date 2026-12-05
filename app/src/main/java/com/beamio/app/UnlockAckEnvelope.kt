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
}
