package com.beamio.app

import org.json.JSONObject

/** Translate a bound UI unlock into the existing native SDK calls. */
internal object VoiceV4UnlockBridge {
    fun isBound(body: JSONObject): Boolean = body.optString("type") == "nativeIdentityCheck" &&
        (body.has("generation") || body.has("sessionId"))

    fun answer(body: JSONObject, trusted: Boolean, session: VoiceV4HostSession,
               checkIdentity: (String) -> JSONObject): JSONObject {
        val reqId = BridgeReqId.valid(body.opt("reqId"))
        val ack = JSONObject().put("type", "ack").put("reqId", reqId ?: JSONObject.NULL)
        fun fail(code: String) = ack.put("ok", false).put("error", code)
        if (!trusted) return fail("untrusted_source")
        val action = body.optString("type")
        val generation = body.opt("generation") as? String ?: return fail("bad_request")
        if (!VoiceV4Wire.id.matches(generation)) return fail("bad_request")
        ack.put("generation", generation)
        val id = when (reqId) { is Int -> reqId.toLong(); is Long -> reqId; else -> return fail("bad_request") }
        val account = body.opt("eoa") as? String ?: return fail("bad_request")
        body.opt("callId") as? String ?: return fail("bad_request")
        val fields = setOf("type", "reqId", "callId", "sessionId", "eoa", "generation")
        if (body.keys().asSequence().toSet() != fields) return fail("bad_request")
        if (!session.bindUnlock(body, id, action)) return fail("stale_generation")
        try {
            val result = checkIdentity(account)
            if (result.opt("ok") != true) return fail(result.optString("error").ifEmpty { "unlock_unavailable" })
            val sdkResult = JSONObject().put("match", result.opt("match")).put("eoa", account)
            val success = JSONObject(ack.toString()).put("ok", true).put("result", sdkResult)
            if (sdkResult.opt("match") == false && session.unlockPending(body, id)) return success
            return if (session.finishUnlock(body, success)) success else fail("unlock_not_confirmed")
        } finally {
            session.unlockFailed(body, id)
        }
    }
}
