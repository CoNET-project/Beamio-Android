package com.beamio.app

import org.json.JSONObject

/** The verified offer and original OS answer intent are the only sources of a V4 unlock request. */
internal class VoiceV4AnswerIntent(
    private val ledger: VoiceV4BridgeLedger,
    private val bind: (String, String) -> Boolean,
    private val authorize: (String, String) -> String,
    private val unbind: (String) -> Unit,
) {
    private data class Waiting(
        val call: VoiceV4BridgeLedger.Call,
        val offer: JSONObject,
        val deadlineMs: Long,
        var shown: Boolean = false,
        var unlockReqId: Long? = null,
        var unlockKind: String? = null,
        var unlockAck: Boolean = false,
        var resumed: Boolean = false,
        var nativeClaim: Boolean = false,
    )
    private val waiting = HashMap<VoiceV4BridgeLedger.Call, Waiting>()

    private companion object {
        /** The one V4 unlock command. Its ack carries `result.match`. */
        const val NATIVE_IDENTITY_CHECK = "nativeIdentityCheck"
    }

    /** A pushed id or URL cannot populate this ledger; the caller passes a fully verified offer. */
    @Synchronized fun retainVerifiedOffer(eoa: String, offer: JSONObject, nowMs: Long): VoiceV4BridgeLedger.Call? {
        val call = ledger.openCallee(eoa, offer, nowMs) ?: return null
        waiting.keys.filter { it.eoa == eoa && it.callId == call.callId && it.sessionId == call.sessionId }
            .forEach { end(it) }
        return call
    }

    /** Called only by Telecom/notification's answer action, never by the page or a push payload. */
    @Synchronized fun answer(call: VoiceV4BridgeLedger.Call, nowMs: Long): JSONObject? {
        val offer = ledger.retainedOffer(call) ?: return null
        if (waiting.containsKey(call)) return null
        if (offer.optString("to") != call.eoa) return null
        val deadline = minOf(offer.getLong("expiresAt"), offer.getLong("createdAt") + 60_000L)
        if (nowMs >= deadline || !bind(call.callId, call.eoa)) return null
        waiting[call] = Waiting(call, offer, deadline)
        return request(call, nowMs)
    }

    /** Re-delivery to the current trusted WebView keeps the same generation and deadline. */
    @Synchronized fun request(call: VoiceV4BridgeLedger.Call, nowMs: Long): JSONObject? {
        val item = waiting[call] ?: return null
        val remaining = item.deadlineMs - nowMs
        if (remaining !in 1..9007199254740991L || ledger.retainedOffer(call)?.toString() != item.offer.toString()) return null
        return JSONObject().put("callId", call.callId).put("sessionId", call.sessionId)
            .put("eoa", call.eoa).put("generation", call.generation)
            .put("remainingMs", remaining).put("phase", if (item.shown) "input" else "load")
    }

    @Synchronized fun shown(args: JSONObject, nowMs: Long): Boolean {
        val call = ledger.find(args) ?: return false
        val item = waiting[call] ?: return false
        if (item.shown || request(call, nowMs) == null) return false
        item.shown = true
        return true
    }

    /** Bind exactly one V4 unlock request (nativeIdentityCheck) to the waiting generation before forwarding it to the SDK. */
    @Synchronized fun bindUnlock(args: JSONObject, reqId: Long, nowMs: Long, kind: String = NATIVE_IDENTITY_CHECK): Boolean {
        val call = ledger.find(args) ?: return false
        val item = waiting[call] ?: return false
        if (kind != NATIVE_IDENTITY_CHECK) return false
        if (item.unlockReqId != null || item.unlockAck || request(call, nowMs) == null ||
            !ledger.bindRequest(call, reqId, kind)) return false
        item.unlockReqId = reqId
        item.unlockKind = kind
        return true
    }

    @Synchronized fun unlockFailed(args: JSONObject, reqId: Long) {
        val item = ledger.find(args)?.let(waiting::get) ?: return
        if (item.unlockReqId == reqId) {
            item.unlockReqId = null
            item.unlockKind = null
        }
    }

    /** Only the matching SDK success ACK can release this waiting generation. */
    @Synchronized fun unlockAcknowledged(args: JSONObject, ack: JSONObject, nowMs: Long): Boolean {
        val call = ledger.find(args) ?: return false
        val item = waiting[call] ?: return false
        val result = ack.optJSONObject("result") ?: return false
        if (item.unlockKind != NATIVE_IDENTITY_CHECK) return false
        if (request(call, nowMs) == null || item.unlockReqId == null ||
            ack.opt("type") != "ack" || ack.opt("reqId")?.toString() != item.unlockReqId.toString() ||
            ack.opt("generation") != call.generation || ack.opt("ok") != true ||
            result.opt("match") != true || result.opt("eoa") != call.eoa) return false
        item.unlockAck = true
        item.unlockReqId = null
        item.unlockKind = null
        return true
    }

    /** A resumed page intent still requires the original answer, current account and SDK authorization. */
    @Synchronized fun resume(args: JSONObject, nowMs: Long): VoiceV4BridgeLedger.Call? {
        val call = ledger.find(args) ?: return null
        val item = waiting[call] ?: return null
        if (!item.unlockAck || item.resumed || request(call, nowMs) == null ||
            authorize(call.callId, call.eoa) != "allow") return null
        item.resumed = true
        return call
    }

    /**
     * H43: the user's registered answer is taken over natively (app not visible or device locked). The same SDK
     * authorization as [resume], with no page step and no passcode reading. One side only: once taken, the page's
     * resume is refused, and once the page has resumed, this is refused.
     */
    @Synchronized fun claimNative(call: VoiceV4BridgeLedger.Call, nowMs: Long): Boolean {
        val item = waiting[call] ?: return false
        if (item.resumed || request(call, nowMs) == null || authorize(call.callId, call.eoa) != "allow") return false
        item.resumed = true
        item.nativeClaim = true
        return true
    }

    /** No accept could be built natively: the page path gets the registered answer back. Only undoes [claimNative]. */
    @Synchronized fun releaseNative(call: VoiceV4BridgeLedger.Call) {
        val item = waiting[call] ?: return
        if (!item.nativeClaim) return
        item.nativeClaim = false
        item.resumed = false
    }

    @Synchronized fun authorized(call: VoiceV4BridgeLedger.Call): Boolean = waiting[call]?.resumed == true &&
        ledger.retainedOffer(call) != null

    @Synchronized fun unlockPending(args: JSONObject, reqId: Long, nowMs: Long): Boolean {
        val call = ledger.find(args) ?: return false
        return waiting[call]?.unlockReqId == reqId && request(call, nowMs) != null
    }

    @Synchronized fun end(call: VoiceV4BridgeLedger.Call) {
        if (waiting.remove(call) != null) unbind(call.callId)
    }
}
