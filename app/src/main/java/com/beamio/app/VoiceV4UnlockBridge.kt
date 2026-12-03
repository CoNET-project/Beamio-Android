package com.beamio.app

import org.json.JSONObject

/** Translate a bound UI unlock into the existing native SDK calls. */
internal object VoiceV4UnlockBridge {
    fun isBound(body: JSONObject): Boolean = body.optString("type") in setOf("passcodeUnlock", "nativeIdentityCheck") &&
        (body.has("generation") || body.has("sessionId"))

    fun answer(body: JSONObject, trusted: Boolean, session: VoiceV4HostSession,
               unlock: (String, String, String) -> JSONObject,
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
        val callId = body.opt("callId") as? String ?: return fail("bad_request")
        val fields = setOf("type", "reqId", "callId", "sessionId", "eoa", "generation")
        val needsPasscode = action == "passcodeUnlock"
        val allowed = if (needsPasscode) fields + "passcode" else fields
        if (body.keys().asSequence().toSet() != allowed) return fail("bad_request")
        val passcode = if (needsPasscode) body.opt("passcode") as? String ?: return fail("bad_request") else null
        if (!session.bindUnlock(body, id, action)) return fail("stale_generation")
        try {
            val result = if (passcode != null) unlock(account, passcode, callId) else checkIdentity(account)
            if (result.opt("ok") != true) return fail(result.optString("error").ifEmpty { "unlock_unavailable" })
            val sdkResult = if (needsPasscode) result.optJSONObject("result") else
                JSONObject().put("match", result.opt("match")).put("eoa", account)
            if (sdkResult == null) return fail("unlock_unavailable")
            val success = JSONObject(ack.toString()).put("ok", true).put("result", sdkResult)
            if (!needsPasscode && sdkResult.opt("match") == false && session.unlockPending(body, id)) return success
            return if (session.finishUnlock(body, success)) success else fail("unlock_not_confirmed")
        } finally {
            session.unlockFailed(body, id)
        }
    }
}
