package com.beamio.app

import org.json.JSONObject

/**
 * The passcodeUnlock success ack that releases an incoming call's single authorize (v114 §133.5). [emitted] is the SDK's
 * envelope `{action:"chatModuleEvent", event:{...}}`, which is what the shell's callback receives; the ack is its `event`
 * field. A top-level ack, an envelope without `event`, a failed ack, a reqId or eoa mismatch, or `unlocked` not true never
 * releases the unlock. [unlockEoa] is the page's eoa, already trimmed and lowercased by the caller.
 */
internal object UnlockAckEnvelope {
    fun isUnlockOk(emitted: JSONObject, expectedReqId: String?, unlockEoa: String): Boolean {
        if (expectedReqId.isNullOrBlank()) return false
        val event = emitted.optJSONObject("event") ?: return false
        if (event.optString("type") != "ack" || event.optString("reqId") != expectedReqId) return false
        if (!event.optBoolean("ok", false)) return false
        val result = event.optJSONObject("result") ?: return false
        return result.optBoolean("unlocked", false) &&
            result.optString("eoa").trim().lowercase() == unlockEoa
    }
}
