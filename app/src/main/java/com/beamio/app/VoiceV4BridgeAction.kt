package com.beamio.app

import org.json.JSONObject

/** Dedicated r4 command acknowledgements; no V3 bridge result can grant V4 admission. */
internal object VoiceV4BridgeAction {
    fun answer(action: String, reqId: Any, args: JSONObject, ledger: VoiceV4BridgeLedger,
               nowMs: Long): JSONObject {
        val base = BeamioShellChannel.ack(action, reqId)
        val generation = args.opt("generation") as? String
        if (generation != null && Regex("^[0-9a-f]{32}$").matches(generation)) base.put("generation", generation)
        val id = when (reqId) { is Int -> reqId.toLong(); is Long -> reqId; else -> null }
        if (id == null || id !in 1L..9007199254740991L) return base.put("ok", false).put("error", "bad_request")
        val call = ledger.find(args) ?: return base.put("ok", false).put("error", "stale_generation")
        // The SDK generation gate binds only unlock/resume/accept requests. Hangup will
        // need the runtime's terminal-once gate; until then it has no successful path.
        if (action == "voiceV4Hangup") return base.put("ok", false).put("error", "runtime_unavailable")
        if (!ledger.bindRequest(call, id, action)) return base.put("ok", false).put("error", "duplicate_request")
        val error = when (action) {
            "voiceV4AcceptReceived" -> {
                val offer = args.optJSONObject("offer")
                val accept = args.optJSONObject("accept")
                if (offer == null || accept == null) "bad_request"
                else ledger.acceptReceived(call, offer, accept, nowMs)
            }
            // These transitions require the Telecom answer and four-channel runtime, not just a bridge message.
            "voiceV4ResumeAnswer" -> "runtime_unavailable"
            else -> "unknown_command"
        }
        return if (error == null) {
            checkNotNull(ledger.ack(call, id, JSONObject().put("phase", "verified_accept"))).put("action", action)
        } else {
            checkNotNull(ledger.ack(call, id, error = error)).put("action", action)
        }
    }
}
