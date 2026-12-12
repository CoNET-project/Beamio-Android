package com.beamio.app

import org.json.JSONObject

/** Dedicated r4 command acknowledgements; no V3 bridge result can grant V4 admission. */
internal object VoiceV4BridgeAction {
    fun createOffer(reqId: Any, args: JSONObject, ledger: VoiceV4BridgeLedger,
                    factory: VoiceV4CallerOffer, nowMs: Long,
                    relays: Pair<String, String>): JSONObject {
        val base = BeamioShellChannel.ack("voiceV4CreateOffer", reqId)
        if (args.keys().asSequence().toSet() != setOf("to", "eoa"))
            return base.put("ok", false).put("error", "bad_request")
        val eoa = args.opt("eoa") as? String ?: return base.put("ok", false).put("error", "bad_request")
        val to = args.opt("to") as? String ?: return base.put("ok", false).put("error", "bad_request")
        if (!ledger.runtimeReady(eoa)) return base.put("ok", false).put("error", "runtime_unavailable")
        val id = when (reqId) { is Int -> reqId.toLong(); is Long -> reqId; else -> null }
            ?: return base.put("ok", false).put("error", "bad_request")
        if (!ledger.reserveCreateRequest(id)) return base.put("ok", false).put("error", "duplicate_request")
        // relays = OpenPGP public armors for cv/cV (B6 relayArmor); must be attached before auth/offer sign.
        val created = factory.create(eoa, to, nowMs, relays)
            ?: return base.put("ok", false).put("error", "offer_unavailable")
        return base.put("generation", created.first.generation).put("ok", true)
            .put("result", JSONObject().put("offer", created.second))
    }

    fun decryptInner(reqId: Any, args: JSONObject, ledger: VoiceV4BridgeLedger,
                     decrypt: (String, String) -> JSONObject = VoiceV4Keys.shared::decryptInner): JSONObject {
        val base = BeamioShellChannel.ack("voiceV4DecryptInner", reqId)
        if (args.keys().asSequence().toSet() != setOf("callId", "sessionId", "eoa", "generation", "armor"))
            return base.put("ok", false).put("error", "bad_request")
        val call = ledger.find(args) ?: return base.put("ok", false).put("error", "stale_generation")
        val id = when (reqId) { is Int -> reqId.toLong(); is Long -> reqId; else -> null }
            ?: return base.put("ok", false).put("error", "bad_request")
        if (!ledger.bindRequest(call, id, "voiceV4DecryptInner"))
            return base.put("ok", false).put("error", "duplicate_request")
        val armor = args.opt("armor") as? String
            ?: return checkNotNull(ledger.ack(call, id, error = "bad_request")).put("action", "voiceV4DecryptInner")
        val result = VoiceV4InnerDecrypt.decrypt(ledger, call, armor, decrypt)
        return checkNotNull(ledger.ack(call, id, result = result,
            error = if (result == null) "decrypt_failed" else null)).put("action", "voiceV4DecryptInner")
    }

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
