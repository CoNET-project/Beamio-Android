package com.beamio.app

import org.json.JSONObject

/**
 * The bare-ack check of an unlock result: type ack, the reqId, ok true, `unlocked` true, and the eoa equal on both sides. [event]
 * is the bare ack: on the window channel it is the SDK's answer as returned; on the chat channel it is the `event` field of the
 * SDK's envelope `{action:"chatModuleEvent", event:{...}}` (see [ChatStartKeys.unwrapAck]). A failed ack, a reqId or eoa mismatch,
 * `unlocked` not true, or a blank eoa on either side fails closed.
 *
 * No production caller remains: the passcode unlock release that used it is retired. The helper remains pending a maintenance decision.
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
