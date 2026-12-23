package com.beamio.app

import android.util.Log
import org.json.JSONObject

private const val TAG = "BeamioVoiceCall"

/** Diagnostic lines of the V4 host: fixed fields only (site, cause, class names). Default is a no-op; MainActivity sets the sink. */
internal object VoiceV4DiagLog {
    @Volatile var sink: (String) -> Unit = {}
    fun line(text: String) = sink(text)
}

/** The chat observer hands a raw chat line to the V4 host session. Null until the session exists. */
internal object VoiceV4PeerDecline {
    @Volatile var handler: ((line: String, from: String) -> Boolean)? = null
    fun deliver(line: String, from: String): Boolean = handler?.invoke(line, from) ?: false
}

/**
 * A pre-connect outgoing call ends once on the callee's
 * verified refusal. The inner layer is opened only with this call's own temporary keys (cv or cV), and only before connect.
 */
internal object VoiceV4OutgoingRefusal {
    enum class Action(val webAction: String) { CALL_REJECTED("callRejected"), CALL_BUSY("callBusy"), CALL_TIMED_OUT("callTimedOut") }

    private const val FRESH_WINDOW_MS = 15L * 60_000L
    private const val FUTURE_TOLERANCE_MS = 5L * 60_000L

    /**
     * Returns the action when the line is a verified refusal of this call, else null. [lineFrom] is the chat sender.
     * Checks, in order: not active; this device is the caller of the offer; the outer envelope is signed by the sender;
     * the inner layer opens (plaintext JSON, or a PGP message to this call's cv/cV keys); the inner is a protocol 4 refusal
     * whose callId and sessionId are this call's; the sender and the inner from are the callee; the inner to is this device.
     */
    fun decide(line: String, lineFrom: String, offer: JSONObject, callId: String, sessionId: String, local: String,
               active: Boolean, api: (String, String) -> JSONObject,
               nowMs: Long = System.currentTimeMillis()): Action? {
        if (active) return null
        if (offer.optString("from").lowercase() != local.lowercase()) return null
        val env = VoiceSignalTrust.envelopeOf(line) ?: return null
        if (env.from.lowercase() != lineFrom.lowercase()) return null
        val inner = openInner(offer, env.text, api) ?: return null
        val innerFrom = inner.optString("from")
        if (innerFrom.isEmpty() || !VoiceOfferWire.outerEnvelopeOk(env.text, env.signMessage, env.from, innerFrom)) return null
        if (!fresh(inner, nowMs)) return null
        return admit(inner, lineFrom, offer, callId, sessionId, local)
    }

    /**
     * Freshness of the inner refusal, the same rule as the caller side of iOS: `expiresAt` must not have passed when it is
     * present and above zero; otherwise `timestamp`, or `createdAt`, must lie within 15 minutes behind and 5 minutes ahead.
     * Values below 1e11 are seconds. A message with no usable time is not fresh.
     */
    internal fun fresh(inner: JSONObject, nowMs: Long): Boolean {
        fun millis(key: String): Long? {
            val raw = inner.opt(key)
            val v = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.toDoubleOrNull()
                else -> null
            } ?: return null
            if (!v.isFinite() || v <= 0.0) return null
            return if (v < 100_000_000_000.0) (v * 1000).toLong() else v.toLong()
        }
        millis("expiresAt")?.let { return nowMs <= it }
        val at = millis("timestamp") ?: millis("createdAt") ?: return false
        return nowMs - at <= FRESH_WINDOW_MS && nowMs - at >= -FUTURE_TOLERANCE_MS
    }

    /** Plaintext JSON, or a PGP message opened with the one of this call's cv/cV sids that matches its recipient key. */
    internal fun openInner(offer: JSONObject, text: String, api: (String, String) -> JSONObject): JSONObject? {
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) return runCatching { JSONObject(trimmed) }.getOrNull()
        if (!text.contains("BEGIN PGP MESSAGE")) return null
        val sid = VoiceV4InnerDecrypt.selectSid(offer, text) ?: return null
        val result = api(sid, text)
        if (result.opt("ok") != true) return null
        val plaintext = result.opt("plaintext") as? String ?: return null
        return runCatching { JSONObject(plaintext) }.getOrNull()
    }

    /** The admission rule: plain data in, action out, so it can be tested without a call. */
    internal fun admit(inner: JSONObject, lineFrom: String, offer: JSONObject, callId: String, sessionId: String,
                       local: String): Action? {
        // A decline may omit the protocol key; when the key is present it must be the integer 4 (no strings, fractions or booleans).
        val protoOk = (inner.opt("proto") as? Int) == 4 ||
            (inner.optString("type") == "voice_call_reject_v1" && !inner.has("proto"))
        if (!protoOk) return null
        val reason = inner.optString("reason")
        val action = when (inner.optString("type")) {
            "voice_call_reject_v1" -> when (reason) {
                "declined" -> Action.CALL_REJECTED
                "busy" -> Action.CALL_BUSY
                else -> return null
            }
            "voice_call_timeout_v1" -> if (reason == "timeout") Action.CALL_TIMED_OUT else return null
            else -> return null
        }
        if (inner.optString("callId") != callId || inner.optString("sessionId") != sessionId) return null
        val peer = offer.optString("to").lowercase()
        if (lineFrom.lowercase() != peer || inner.optString("from").lowercase() != peer) return null
        if (inner.optString("to").lowercase() != local.lowercase()) return null
        return action
    }
}

/** Owns the single V4 call of a trusted WebView. Telecom and the bridge enter the same ledger. */
internal class VoiceV4HostSession(
    private val admission: VoiceV4Admission,
    private val ledger: VoiceV4BridgeLedger,
    private val caller: VoiceV4CallerOffer,
    private val callee: VoiceV4CalleeAccept,
    private val answer: VoiceV4AnswerIntent,
    private val platform: Platform,
    private val clock: () -> Long = System::currentTimeMillis,
    private val decryptInner: (String, String) -> JSONObject = VoiceV4Keys.shared::decryptInner,
    /** Caller cv/cV picks as OpenPGP public armors (B6). Null → offer_unavailable. */
    private val callerRelays: (callerEoa: String, calleeEoa: String) -> Pair<String, String>? = { _, _ -> null },
) {
    interface Platform {
        fun account(): String?
        fun event(body: JSONObject)
        /** Protocol 5A marks in the chat SDK: active once media is authenticated, ended on every terminal path. */
        fun markActive(call: VoiceV4BridgeLedger.Call) = Unit
        fun markEnded(call: VoiceV4BridgeLedger.Call) = Unit
        fun ring(call: VoiceV4BridgeLedger.Call, peer: String)
        fun dial(call: VoiceV4BridgeLedger.Call, peer: String, prepareId: String)
        fun promote(call: VoiceV4BridgeLedger.Call, peer: String, runtime: VoiceV4CallRuntime)
        fun onDeviceThread(action: () -> Unit)
        fun stopMedia(call: VoiceV4BridgeLedger.Call)
        fun stopCamera(call: VoiceV4BridgeLedger.Call)
        fun disconnectTelecom(call: VoiceV4BridgeLedger.Call)
        fun later(delayMs: Long, action: () -> Unit)
        fun work(action: () -> Unit)
        fun finishWork(action: () -> Unit)
        /** [listenerEoa] is the local account that signs this side's listen pay; [calleeTransport] is accept.from == local. */
        fun transport(call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean,
                      active: () -> Unit, terminal: (String) -> Unit): VoiceV4CallRuntime.Port
        fun sign(account: String, text: String): String?
        /** F7: tells the peer's mailbox the relay handle was lost (voice_end_v1, best effort, once). Blocking; runs on work. */
        fun endPeerMailbox(call: VoiceV4BridgeLedger.Call, peer: String, offer: JSONObject) {}
        /**
         * A1-1: host-judged declined before ring when SDK returns [RELAY_KEY_CHECK_FAILED].
         * Sends I-6 preconnect reject (declined) once; does not ring or cache.
         */
        fun declineRelayCheckFailed(offer: JSONObject) {}
        /** The native accept could not be built as not approved, and the build's retry found nothing: an explicit end, no page fallback. */
        fun answerNotApproved(call: VoiceV4BridgeLedger.Call) {}
        /** The incoming offer is verified and ringing. The callee may pre-select its relays now (no accept, no mic, no camera). */
        fun prewarmRelays(offer: JSONObject) {}
        /** The callee of this outgoing call declined, was busy, or timed out; the page is told with [action] (callRejected, callBusy or callTimedOut). */
        fun peerDeclined(call: VoiceV4BridgeLedger.Call, action: String) {}
        /**
         * F3 / S1-b: a registered answer ended before the page took it over (the page-takeover wait ran out, or the call's
         * own deadline came first). The host session has already ended the call; this only announces the failure.
         */
        fun answerUnadopted(call: VoiceV4BridgeLedger.Call) {}
        /** H43: true when the app is not visible or the device is locked, so the page cannot be waited for. */
        fun answerNativelyAllowed(): Boolean = false
        /**
         * H43: posts the accept built natively to the caller, encrypted to the offer's cv key, at most once per call.
         * Must not block; [stillValid] is read before every attempt and [done] reports whether the post succeeded.
         */
        fun sendAccept(call: VoiceV4BridgeLedger.Call, offer: JSONObject, accept: JSONObject,
                       stillValid: () -> Boolean, done: (Boolean) -> Unit) = done(false)
    }

    companion object {
        /** iOS 134: unlock requests are re-sent at these offsets after registration (1, 3, 6, 10 s). */
        private val UNLOCK_REPLAY_AT_MS = longArrayOf(1_000L, 3_000L, 6_000L, 10_000L)
        /** H43 R1: how long a cancel after a local end waits for the caller's own end line. */
        private const val CALLER_END_GRACE_MS = 1_000L
    }

    private class Running(val call: VoiceV4BridgeLedger.Call, val deadline: Long, val caller: String) {
        @Volatile var systemStarted = false
        @Volatile var active = false
        /** Set once the answer is registered with the answer intent; the page-takeover wait starts here. */
        @Volatile var registered = false
        /** Set when the page resumes the registered answer (the takeover); the wait then changes nothing. */
        @Volatile var pageTookOver = false
        @Volatile var runtime: VoiceV4CallRuntime? = null
        var systemEnd: SystemEnd? = null
        var verifiedAccept: JSONObject? = null
        /** The callee's voiceV4AcceptReady, held until both own listens are ready (relay announce §5.2). */
        var pendingAccept: JSONObject? = null
        var constructing = false
        /** H43: native took this answer over; native alone sends its accept. */
        @Volatile var nativeAnswer = false
        /** H43: no accept could be built natively once; the page path keeps this call. */
        var nativeFailed = false
        /** H43 R1: the native accept was handed to the sender; the page then sends no pre-connect cancel. */
        @Volatile var nativeAcceptOut = false
        /** H43 R1: the caller's own verified voice_end_v1 was seen, so none is sent back. */
        var callerEnded = false
    }

    private class SystemEnd(val delivery: () -> Unit) {
        var stopped = false
    }

    @Volatile private var current: Running? = null
    /** H43 R1: the ended call whose cancel is still waiting out [CALLER_END_GRACE_MS]. */
    private var heldCancel: Running? = null
    /** S6: each milestone literal is logged at most once per call; the marks of a call are removed when it finishes. */
    private val enumSeen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun seenOnce(item: Running, mark: String): Boolean = enumSeen.add(item.call.callId + "|" + mark)
    @Volatile private var terminalCall: VoiceV4BridgeLedger.Call? = null
    private var readyAccount: String? = null

    @Synchronized fun ready(account: String): Boolean {
        if (platform.account() != account || !VoiceV4Wire.address.matches(account)) {
            Log.i(TAG, "voiceV4 enum runtime state=skip_no_account")
            return false
        }
        if (readyAccount != account) {
            if (readyAccount != null) Log.i(TAG, "voiceV4 enum runtime state=cleared_by_account_change")
            dropRuntime()
            ledger.setRuntimeReady(account, true)
            readyAccount = account
            Log.i(TAG, "voiceV4 enum runtime state=ready_set")
        }
        platform.event(JSONObject().put("action", "voiceV4NativeReady").put("eoa", account).put("ready", true))
        replayUnlock()
        return true
    }

    @Synchronized fun invalidate() {
        if (readyAccount != null) Log.i(TAG, "voiceV4 enum runtime state=cleared_by_invalidate")
        dropRuntime()
    }

    private fun dropRuntime() {
        current?.let { finish(it, "connection_lost", "invalidate", false) }
        readyAccount = null
        ledger.invalidateRuntime()
        caller.invalidate()
    }

    fun owns(callId: String, sessionId: String): Boolean = identity(callId, sessionId) != null

    /** The call the single V4 slot holds, read by the shell busy function on any thread ([BeamioNativeBusy]). */
    fun busyCall(): VoiceV4BridgeLedger.Call? = current?.call

    fun hasTerminated(callId: String, sessionId: String): Boolean =
        terminalCall?.matchesSystemPair(callId, sessionId) == true

    fun isActive(callId: String, sessionId: String): Boolean =
        owns(callId, sessionId) && current?.active == true

    fun identity(callId: String, sessionId: String): VoiceV4BridgeLedger.Call? =
        current?.call?.takeIf { it.matchesSystemPair(callId, sessionId) }

    private fun VoiceV4BridgeLedger.Call.matchesSystemPair(callId: String, sessionId: String): Boolean =
        this.sessionId == sessionId && (this.callId == callId || this.sessionId == callId)

    fun outgoingSession(callId: String): String? = current?.call?.takeIf { it.callId == callId &&
        ledger.retainedOffer(it)?.optString("from") == it.eoa }?.sessionId

    @Synchronized fun requestSystemHangup(call: VoiceV4BridgeLedger.Call, dispatch: (JSONObject) -> Unit): Boolean {
        val item = current?.takeIf { it.call == call && it.active && it.systemEnd == null } ?: return false
        if (!live(item)) {
            finish(item, "connection_lost", "system_hangup_not_live", false)
            return false
        }
        val at = clock()
        val ending = SystemEnd(item.runtime?.takeLocalHangup(at) ?: return false)
        item.systemEnd = ending
        stopLocal(call) {
            synchronized(this) {
                ending.stopped = true
                if (current === item) {
                    platform.later(2_000L) {
                        synchronized(this) { finish(item, "local_hangup", "system_hangup_ending", delivery = ending.delivery) }
                    }
                    dispatch(NativeCallHangupEvent.forVoiceV4(call, at))
                }
            }
        }
        return true
    }

    fun createOffer(reqId: Any, args: JSONObject): JSONObject {
        val ack = BeamioShellChannel.ack("voiceV4CreateOffer", reqId)
        Log.i(TAG, "voiceV4 enum createOffer stage=entry")
        if (current != null || args.opt("eoa") != platform.account()) return offerRuntimeUnavailable(ack)
        val eoa = args.opt("eoa") as? String ?: return offerBadRequest(ack)
        val to = args.opt("to") as? String ?: return offerBadRequest(ack)
        val relays = callerRelays(eoa, to) ?: return offerUnavailable(ack)
        val signed = VoiceV4BridgeAction.createOffer(reqId, args, ledger, caller, clock(), relays)
        if (signed.opt("ok") != true) {
            when (signed.optString("error")) {
                "runtime_unavailable" -> Log.i(TAG, "voiceV4 enum createOffer result=runtime_unavailable")
                "bad_request" -> Log.i(TAG, "voiceV4 enum createOffer result=bad_request")
                "offer_unavailable" -> Log.i(TAG, "voiceV4 enum createOffer result=offer_unavailable")
                "duplicate_request" -> Log.i(TAG, "voiceV4 enum createOffer result=duplicate_request")
                "stale_generation" -> Log.i(TAG, "voiceV4 enum createOffer result=stale_generation")
                else -> Log.i(TAG, "voiceV4 enum createOffer result=other")
            }
            return signed
        }
        val offer = signed.getJSONObject("result").getJSONObject("offer")
        val identity = JSONObject().put("callId", offer.getString("callId")).put("sessionId", offer.getString("sessionId"))
            .put("eoa", offer.getString("from")).put("generation", signed.getString("generation"))
        val call = ledger.find(identity) ?: return offerStaleGeneration(ack)
        synchronized(this) {
            if (current != null || platform.account() != call.eoa || ledger.retainedOffer(call) == null) {
                ledger.terminal(call, "local_hangup")
                platform.markEnded(call)
                caller.end(call)
                return offerRuntimeUnavailable(ack)
            }
            retain(call, offer)
        }
        Log.i(TAG, "voiceV4 enum createOffer result=ok")
        return signed
    }

    private fun offerRuntimeUnavailable(ack: JSONObject): JSONObject {
        Log.i(TAG, "voiceV4 enum createOffer result=runtime_unavailable")
        return refused(ack, "runtime_unavailable")
    }

    private fun offerBadRequest(ack: JSONObject): JSONObject {
        Log.i(TAG, "voiceV4 enum createOffer result=bad_request")
        return refused(ack, "bad_request")
    }

    private fun offerUnavailable(ack: JSONObject): JSONObject {
        Log.i(TAG, "voiceV4 enum createOffer result=offer_unavailable")
        return refused(ack, "offer_unavailable")
    }

    private fun offerStaleGeneration(ack: JSONObject): JSONObject {
        Log.i(TAG, "voiceV4 enum createOffer result=stale_generation")
        return refused(ack, "stale_generation")
    }

    @Synchronized fun dial(args: JSONObject): String? {
        val item = current ?: run { Log.i(TAG, "voiceV4 enum dial result=stale_generation"); return "stale_generation" }
        val offer = ledger.retainedOffer(item.call) ?: run { Log.i(TAG, "voiceV4 enum dial result=stale_generation"); return "stale_generation" }
        if (!live(item) || offer.optString("from") != item.call.eoa ||
            !offer.similarTo(args.optJSONObject("offer"))) {
            Log.i(TAG, "voiceV4 enum dial result=stale_generation")
            return "stale_generation"
        }
        VoiceSystemCallHandoff.v4DialError(args, item.call.eoa, clock(), admission)?.let {
            Log.i(TAG, "voiceV4 enum dial result=handoff_refused")
            releaseFailedDial(item)
            return it
        }
        Log.i(TAG, "voiceV4 enum dial result=ok")
        if (!item.systemStarted) {
            item.systemStarted = true
            platform.dial(item.call, offer.getString("to"), args.getString("prepareId"))
        }
        startTransport(item)
        return null
    }

    /**
     * G2: the dial handoff of this held outgoing call was refused before the system dialer started, so the call ends once
     * through the existing local end. An incoming call (its dial never starts), an active call, and a dial already started
     * are left alone, and no other call is touched.
     */
    private fun releaseFailedDial(item: Running) {
        if (current !== item || item.active || item.systemStarted) return
        finish(item, "local_hangup", "release_failed_dial")
    }

    @Synchronized fun incoming(args: JSONObject): String? {
        val account = readyAccount?.takeIf { it == platform.account() } ?: return "runtime_unavailable"
        // Handoff verify runs first; A1-1 must decline before returning the SDK failure literal.
        VoiceSystemCallHandoff.v4IncomingError(args, account, clock(), admission)?.let { err ->
            if (err == RELAY_KEY_CHECK_FAILED) {
                platform.declineRelayCheckFailed(args.getJSONObject("offer"))
            }
            return err
        }
        val offer = args.getJSONObject("offer")
        if (clock() >= offer.getLong("createdAt") + 60_000L) return "expired_offer"
        current?.let {
            return if (owns(args.getString("callId"), args.getString("sessionId")) &&
                offer.similarTo(ledger.retainedOffer(it.call))) null else "busy"
        }
        val call = answer.retainVerifiedOffer(account, offer, clock()) ?: return "invalid_offer"
        retain(call, offer).systemStarted = true
        platform.ring(call, offer.getString("from"))
        platform.prewarmRelays(offer)
        return null
    }

    /**
     * A verified refusal from the callee of this outgoing call, before it is active. The line is opened and admitted by
     * [VoiceV4OutgoingRefusal]; a match ends the call once through the existing V4 end. The page is told callRejected for a
     * declined refusal, callBusy for a busy one, or callTimedOut for a timeout. Returns false when nothing matched.
     */
    @Synchronized fun peerRefusedLine(line: String, from: String,
                                      api: (String, String) -> JSONObject = VoiceV4Keys.shared::decryptInner): Boolean {
        noteCallerEnd(line, from)
        val item = current ?: return false
        val offer = ledger.retainedOffer(item.call) ?: return false
        val action = VoiceV4OutgoingRefusal.decide(line, from, offer, item.call.callId, item.call.sessionId, item.call.eoa,
            item.active, api) ?: return false
        platform.peerDeclined(item.call, action.webAction)
        finish(item, "authenticated_peer_end", "peer_refused", notify = false)
        return true
    }

    /**
     * H43 R1: every chat line reaches [peerRefusedLine]. The caller's verified voice_end_v1 for a natively answered call
     * that is not active marks it, so no cancel goes back. Nothing is ended here; the shell's own peer-end path does that.
     */
    private fun noteCallerEnd(line: String, from: String) {
        for (item in listOfNotNull(current, heldCancel)) {
            if (item.active || !item.nativeAnswer || item.caller != from.trim().lowercase()) continue
            val inner = VoiceSignalTrust.verifiedInner(line, from) ?: return
            if (inner.optString("type") == "voice_end_v1" && inner.optString("callId") == item.call.callId &&
                inner.optString("sessionId") == item.call.sessionId) item.callerEnded = true
        }
    }

    private fun retain(call: VoiceV4BridgeLedger.Call, offer: JSONObject): Running {
        val item = Running(call, minOf(offer.getLong("expiresAt"), offer.getLong("createdAt") + 60_000L),
            offer.optString("from").lowercase())
        current = item
        platform.later((item.deadline - clock()).coerceAtLeast(0)) {
            synchronized(this) {
                if (current === item && !item.active) endUnadopted(item)
            }
        }
        return item
    }

    /**
     * Ends a call the page has not taken over, with connection_lost. A registered answer that was never taken over is
     * reported once through [Platform.answerUnadopted] (F3, S1-b). A call that is already active is left alone.
     */
    private fun endUnadopted(item: Running) {
        if (current !== item || item.active) return
        finish(item, AnswerFailure.WAIT_EXPIRED.cause, "end_unadopted")
        if (current !== item && item.registered && !item.pageTookOver) platform.answerUnadopted(item.call)
    }

    /**
     * S3 (iOS 134): a registered answer has no separate page-takeover wait. Only the call's own deadline (at most 60 s from
     * the offer) ends an answer the page never takes over.
     */
    @Synchronized fun systemAnswer(callId: String, sessionId: String): Boolean {
        val item = current?.takeIf { owns(callId, sessionId) } ?: return false
        if (!live(item)) {
            finish(item, "connection_lost", "system_answer_not_live", false)
            return false
        }
        if (answer.answer(item.call, clock()) == null) {
            if (answer.request(item.call, clock()) == null) finish(item, "connection_lost", "system_answer_request_failed")
            return false
        }
        item.registered = true
        if (seenOnce(item, "registered")) Log.i(TAG, "voiceV4 enum systemAnswer result=registered")
        replayUnlock()
        scheduleUnlockReplays(item)
        return true
    }

    @Synchronized fun replayUnlock() {
        val item = current ?: return
        if (!live(item) || answer.authorized(item.call)) return
        if (item.registered && takeNatively(item)) return
        if (seenOnce(item, "unlockReplay")) Log.i(TAG, "voiceV4 enum unlock result=replayed")
        answer.request(item.call, clock())?.let { platform.event(it.put("action", "incomingCallUnlockRequest")) }
    }

    /**
     * H43: the user answered while the app is not visible or the device is locked. When the SDK allows this call and the
     * accept can actually be built, native answers it without the page. Anything less leaves the page path untouched:
     * no hang-up and no accept. The application passcode is not read. True when native holds the answer.
     */
    private fun takeNatively(item: Running): Boolean {
        if (item.nativeFailed || !platform.answerNativelyAllowed() || !answer.claimNative(item.call, clock())) return false
        item.nativeAnswer = true
        Log.i(TAG, "voiceV4 enum nativeAnswer state=claimed")
        platform.work {
            var rejected: String? = null
            val event = callee.build(item.call, clock(), onRejected = { rejected = it }) {
                current === item && live(item) && answer.authorized(item.call)
            }
            synchronized(this) {
                if (current !== item) {
                    VoiceV4CalleeRelays.CallOwnBasis.clear(item.call.callId)
                    return@synchronized
                }
                if (!live(item)) {
                    finish(item, "connection_lost", "native_answer")
                    return@synchronized
                }
                if (event == null) {
                    item.nativeAnswer = false
                    item.nativeFailed = true
                    answer.releaseNative(item.call)
                    if (NativeAnswerFailure.endsExplicitly(rejected)) {
                        Log.i(TAG, "voiceV4 enum nativeAnswer state=not_approved_end")
                        platform.answerNotApproved(item.call)
                        return@synchronized
                    }
                    Log.i(TAG, "voiceV4 enum nativeAnswer state=page_fallback")
                    replayUnlock()
                    return@synchronized
                }
                item.verifiedAccept = event.getJSONObject("accept")
                item.pendingAccept = event
                startTransport(item)
            }
        }
        return true
    }

    /** S3: unlock requests are re-sent at 1, 3, 6 and 10 s after registration, as iOS 134 does; nothing after that. */
    private fun scheduleUnlockReplays(item: Running) {
        for (delayMs in UNLOCK_REPLAY_AT_MS) {
            platform.later(delayMs) {
                synchronized(this) {
                    if (current === item && live(item) && !answer.authorized(item.call)) replayUnlock()
                }
            }
        }
    }

    fun shown(args: JSONObject): Boolean =
        platform.account() == args.opt("eoa") && answer.shown(args, clock())
    fun bindUnlock(args: JSONObject, reqId: Long, kind: String): Boolean =
        platform.account() == args.opt("eoa") && answer.bindUnlock(args, reqId, clock(), kind)
    fun finishUnlock(args: JSONObject, ack: JSONObject): Boolean =
        platform.account() == args.opt("eoa") && answer.unlockAcknowledged(args, ack, clock())
    fun unlockPending(args: JSONObject, reqId: Long): Boolean =
        platform.account() == args.opt("eoa") && answer.unlockPending(args, reqId, clock())
    fun unlockFailed(args: JSONObject, reqId: Long) = answer.unlockFailed(args, reqId)

    fun decrypt(reqId: Any, args: JSONObject): JSONObject {
        if (args.opt("eoa") != platform.account()) return refused(BeamioShellChannel.ack("voiceV4DecryptInner", reqId), "stale_generation")
        return VoiceV4BridgeAction.decryptInner(reqId, args, ledger, decryptInner)
    }

    @Synchronized fun command(action: String, reqId: Any, args: JSONObject): JSONObject {
        val ack = BeamioShellChannel.ack(action, reqId)
        val item = current ?: return refused(ack, "stale_generation")
        if (!live(item) || ledger.find(args) != item.call) return refused(ack, "stale_generation")
        if (item.systemEnd != null && action != "voiceV4Hangup") return refused(ack, "stale_generation")
        val keys = args.keys().asSequence().toSet()
        val identity = setOf("eoa", "callId", "sessionId", "generation")
        if (keys != if (action == "voiceV4AcceptReceived") identity + setOf("offer", "accept") else identity)
            return refused(ack, "bad_request")
        val id = when (reqId) { is Int -> reqId.toLong(); is Long -> reqId; else -> return refused(ack, "bad_request") }
        ack.put("generation", item.call.generation)
        if (!ledger.bindRequest(item.call, id, action)) return refused(ack, "duplicate_request")
        return when (action) {
            "voiceV4ResumeAnswer" -> {
                if (seenOnce(item, "resumeEntry")) Log.i(TAG, "voiceV4 enum resumeAnswer stage=entry")
                if (answer.resume(args, clock()) != item.call) refused(ack, "answer_not_authorized")
                else {
                    if (seenOnce(item, "resumeAuthorized")) Log.i(TAG, "voiceV4 enum resumeAnswer result=authorized")
                    // F3: the page took the registered answer over; the page-takeover wait is cancelled.
                    item.pageTookOver = true
                    ack.put("ok", true).put("result", JSONObject().put("phase", "answer_authorized"))
                }
            }
            "voiceV4AcceptReceived" -> {
                val offer = args.optJSONObject("offer") ?: return refused(ack, "bad_request")
                val accept = args.optJSONObject("accept") ?: return refused(ack, "bad_request")
                Log.i(TAG, "voiceV4 enum acceptReceived stage=entry")
                val already = item.verifiedAccept
                if (already != null && jsonEqual(already, accept)) {
                    // S5: a repeated copy of the accept already verified for this call is idempotent; it ends nothing.
                    Log.i(TAG, "voiceV4 enum acceptReceived result=repeated")
                    ack.put("ok", true).put("result", JSONObject().put("phase", "verified_accept"))
                } else {
                    val error = ledger.acceptReceived(item.call, offer, accept, clock())
                    if (error != null) {
                        // S5: a refused accept (verification failed) never ends the call; only the reason is recorded.
                        when (error) {
                            "runtime_unavailable" -> Log.i(TAG, "voiceV4 enum acceptReceived result=runtime_unavailable")
                            "stale_generation" -> Log.i(TAG, "voiceV4 enum acceptReceived result=stale_generation")
                            "replayed_accept" -> Log.i(TAG, "voiceV4 enum acceptReceived result=replayed_accept")
                            else -> Log.i(TAG, "voiceV4 enum acceptReceived result=refused")
                        }
                        refused(ack, error)
                    } else {
                        Log.i(TAG, "voiceV4 enum acceptReceived result=verified")
                        item.verifiedAccept = JSONObject(accept.toString())
                        ack.put("ok", true).put("result", JSONObject().put("phase", "verified_accept"))
                    }
                }
            }
            "voiceV4Hangup" -> {
                if (!item.active || item.systemEnd?.stopped == false) return refused(ack, "not_active")
                val delivery = item.systemEnd?.delivery ?: item.runtime?.takeLocalHangup(clock())
                    ?: return refused(ack, "stale_generation")
                finish(item, "local_hangup", "hangup_command", delivery = delivery)
                ack.put("ok", true).put("result", JSONObject())
            }
            else -> refused(ack, "unknown_command")
        }
    }

    /** Called only after the trusted bridge sends the matching ACK. */
    @Synchronized fun afterAck(action: String, args: JSONObject, ack: JSONObject) {
        val item = current ?: return
        if (ack.opt("ok") != true || ack.opt("generation") != item.call.generation || ledger.find(args) != item.call ||
            !live(item)) {
            if (seenOnce(item, "afterAckIgnored")) Log.i(TAG, "voiceV4 enum afterAck result=ignored")
            return
        }
        when (action) {
            "voiceV4ResumeAnswer" -> platform.work {
                val event = callee.build(item.call, clock()) { current === item && live(item) && answer.authorized(item.call) }
                synchronized(this) {
                    if (current !== item) {
                        VoiceV4CalleeRelays.CallOwnBasis.clear(item.call.callId)
                        return@synchronized
                    }
                    if (event == null || !live(item)) {
                        finish(item, "connection_lost", "after_ack")
                        return@synchronized
                    }
                    if (item.verifiedAccept != null) return@synchronized
                    item.verifiedAccept = event.getJSONObject("accept")
                    // Relay announce §5.2: the accept leaves only after both own listens are ready; startTransport emits it from there.
                    item.pendingAccept = event
                    startTransport(item)
                }
            }
            "voiceV4AcceptReceived" -> startTransport(item)
        }
    }

    /**
     * A page hang-up or dismiss. It applies to a call that is not connected yet, but not to an answer native has taken
     * over: the page does not hold that call, so its leftover incoming screen must not end it.
     */
    @Synchronized fun pageEnd(callId: String, sessionId: String): Boolean {
        val item = current?.takeIf { owns(callId, sessionId) } ?: return false
        if (item.nativeAnswer) return true
        return localEnd(callId, sessionId, beforeConnectOnly = true)
    }

    @Synchronized fun localEnd(callId: String, sessionId: String, beforeConnectOnly: Boolean): Boolean {
        val item = current?.takeIf { owns(callId, sessionId) } ?: return false
        if (!beforeConnectOnly || !item.active) finish(item, "local_hangup", "local_end")
        return true
    }

    /** The answer could not be registered or was refused. Ends the held call once, and the page is told. */
    @Synchronized fun failAnswer(callId: String, sessionId: String, failure: AnswerFailure): Boolean {
        val item = current?.takeIf { owns(callId, sessionId) } ?: return false
        finish(item, failure.cause, "fail_answer")
        return true
    }

    /** True when the held call is this exact incoming call. An outgoing call's offer is signed by this account. */
    @Synchronized fun holdsIncoming(callId: String, sessionId: String): Boolean {
        val item = current?.takeIf { owns(callId, sessionId) } ?: return false
        return !item.caller.equals(item.call.eoa, ignoreCase = true)
    }

    /**
     * A caller key verdict refused this incoming call (RULING-H46 R1): the held call ends here, so the slot is free for the
     * next call at once. Nothing goes to the caller from this shell. The page is told as for any end, except when an accept
     * may already be out and the call is not connected: told of a loss then, the page would send the caller a cancel.
     * An outgoing call is left alone.
     */
    @Synchronized fun endRefusedIncoming(callId: String, sessionId: String, cause: String): Boolean {
        if (!holdsIncoming(callId, sessionId)) return false
        val item = current ?: return false
        finish(item, cause, "key_verdict", notify = item.active || !(item.pageTookOver || item.nativeAcceptOut))
        return true
    }

    /** True while this call's answer is already registered and waiting for the page, so a repeated tap is a no-op. */
    @Synchronized fun answerWaiting(callId: String, sessionId: String): Boolean {
        val item = current?.takeIf { owns(callId, sessionId) } ?: return false
        return answer.request(item.call, clock()) != null
    }

    /** True once an answer was registered for this call, also after the page resumed it or the call became active. */
    fun answerRegistered(callId: String, sessionId: String): Boolean =
        owns(callId, sessionId) && current?.registered == true

    /**
     * The caller of the incoming call this host holds, only for the exact identifier pair (read-only).
     * An outgoing call's offer is signed by this account, so it names no peer and yields null.
     */
    /** The retained, verified offer of this incoming call, only while it is not answered (read-only). */
    @Synchronized fun heldOffer(callId: String, sessionId: String): JSONObject? {
        val item = current?.takeIf { owns(callId, sessionId) && !it.active && it.verifiedAccept == null } ?: return null
        return ledger.retainedOffer(item.call)
    }

    /** The other party of this call from its retained offer: the callee for a caller, the caller for a callee. */
    @Synchronized fun peerFor(callId: String, sessionId: String): String? {
        val call = current?.call?.takeIf { it.callId == callId && it.sessionId == sessionId } ?: return null
        val offer = ledger.retainedOffer(call) ?: return null
        return VoicePeerEndMatch.counterpart(call.eoa, offer.optString("from"), offer.optString("to"))
    }

    private fun startTransport(item: Running) {
        val accept = item.verifiedAccept
        if (accept == null) {
            Log.i(TAG, "voiceV4 enum transport state=accept_pending")
            return
        }
        if (!item.systemStarted) {
            Log.i(TAG, "voiceV4 enum transport state=dial_pending")
            return
        }
        if (item.constructing) {
            if (seenOnce(item, "constructing")) Log.i(TAG, "voiceV4 enum transport state=constructing")
            return
        }
        val offer = ledger.retainedOffer(item.call) ?: run {
            Log.i(TAG, "voiceV4 enum transport state=offer_missing")
            return
        }
        item.constructing = true
        platform.work { runCatching {
            val peer = if (offer.getString("from") == item.call.eoa) offer.getString("to") else offer.getString("from")
            // The listen pay is signed by the local account (call.eoa); accept.from is the peer's account on the caller side.
            val calleeTransport = VoiceV4CalleeRelays.isCalleeTransport(accept.getString("from"), item.call.eoa)
            val port = platform.transport(item.call, peer, item.call.eoa, calleeTransport, active = {
                synchronized(this) {
                    if (current === item && live(item)) {
                        if (seenOnce(item, "active")) Log.i(TAG, "voiceV4 enum call state=active")
                        item.active = true
                        platform.markActive(item.call)
                        item.runtime?.let { platform.promote(item.call, peer, it) }
                        platform.event(binding(item.call, "voiceV4CallPhase").put("phase", "active"))
                    }
                }
            }, terminal = { cause ->
                Log.i(TAG, "voiceV4 enum call state=transport_terminal")
                synchronized(this) { finish(item, cause, "start_transport_terminal") }
            })
            val runtime = VoiceV4CallRuntime.create(offer, accept, item.call.eoa, clock(), offer.getLong("createdAt"),
                port, { platform.sign(item.call.eoa, it) }, clock,
                onOwnListensReady = { emitPendingAccept(item) },
                // Dual-send F7: before active the PWA sends; after active the host sends.
                onHandleLost = {
                    platform.work {
                        if (synchronized(this@VoiceV4HostSession) { item.active }) {
                            platform.endPeerMailbox(item.call, peer, offer)
                        }
                    }
                },
                onOwnRelaysChanged = { relays -> resignAccept(item, relays) }, admission = admission)
            val installed = synchronized(this) {
                if (current !== item || !live(item) || runtime == null) {
                    port.close()
                    if (current === item) finish(item, "connection_lost", "start_transport_lost")
                    false
                } else {
                    item.runtime = runtime
                    true
                }
            }
            if (!installed || runtime == null) return@work
            if (runCatching { runtime.start(clock()) }.getOrNull() != true) {
                synchronized(this) { finish(item, "connection_lost", "start_transport_error") }
                return@work
            }
            if (seenOnce(item, "started")) Log.i(TAG, "voiceV4 enum transport state=started")
            scheduleTick(item)
        }.onFailure {
            // S5: a transport that cannot be built or started ends the call; it never stays in constructing.
            synchronized(this) { finish(item, "connection_lost", "start_transport_throw") }
        } }
    }

    /**
     * F7 (relay announce §5.2): the callee re-chooses a relay before its accept is emitted. The accept is re-signed with
     * the new relays here; once the accept has been emitted (or the call is over) this refuses, and the call ends.
     */
    private fun resignAccept(item: Running, relays: Map<String, String>): Boolean {
        synchronized(this) { if (current !== item || !live(item) || item.active || item.pendingAccept == null) return false }
        // CallRuntime F7 passes keyIDs (Port.choose); AcceptFactory needs OpenPGP armors.
        val armors = HashMap<String, String>(relays.size)
        for ((role, keyId) in relays) {
            val armor = VoiceV4RelayKeyIds.armorOf(keyId) ?: return false
            armors[role] = armor
        }
        val event = callee.resign(item.call, clock(), armors) {
            synchronized(this) { current === item && live(item) && item.pendingAccept != null }
        } ?: return false
        synchronized(this) {
            if (current !== item || !live(item) || item.pendingAccept == null) return false
            item.pendingAccept = event
            item.verifiedAccept = JSONObject(event.getJSONObject("accept").toString())
        }
        return true
    }

    /** Runs from the runtime's listen callback once both own listens are ready. Emits the callee's accept at most once. */
    private fun emitPendingAccept(item: Running) {
        synchronized(this) {
            if (current !== item || !live(item)) {
                Log.i(TAG, "voiceV4 enum accept emit=not_live")
                return
            }
            val event = item.pendingAccept ?: run {
                Log.i(TAG, "voiceV4 enum accept emit=none_pending")
                return
            }
            item.pendingAccept = null
            if (item.nativeAnswer) {
                sendNatively(item, event)
                return
            }
            Log.i(TAG, "voiceV4 enum accept emit=sent")
            platform.event(event)
        }
    }

    /**
     * H43: the accept native built leaves through the host, never through the page. A failed post leaves the call to its
     * own deadline (the accept may have arrived).
     */
    private fun sendNatively(item: Running, event: JSONObject) {
        val offer = ledger.retainedOffer(item.call) ?: return
        Log.i(TAG, "voiceV4 enum accept emit=native")
        item.nativeAcceptOut = true
        platform.sendAccept(item.call, offer, event.getJSONObject("accept"),
            stillValid = { current === item && live(item) },
            done = { sent ->
                synchronized(this) {
                    // The accept left natively: the answer is adopted, so its end is not reported as unadopted.
                    if (sent && current === item) item.pageTookOver = true
                }
                Log.i(TAG, if (sent) "voiceV4 enum accept native=posted" else "voiceV4 enum accept native=failed")
            })
    }

    private fun scheduleTick(item: Running) {
        platform.later(1_000) {
            if (current === item) {
                if (!live(item)) synchronized(this) { finish(item, "connection_lost", "tick_not_live") }
                else {
                    platform.work { if (current === item) item.runtime?.tick(clock()) }
                    scheduleTick(item)
                }
            }
        }
    }

    private fun live(item: Running): Boolean =
        (item.active || clock() < item.deadline) && platform.account() == item.call.eoa && ledger.retainedOffer(item.call) != null

    private fun finish(item: Running, cause: String, site: String, notify: Boolean = true, delivery: (() -> Unit)? = null) {
        // H43 R1: after a native accept the page has sent nothing, so a hang-up or a loss before active is told to the
        // caller from here. The offer is read before the call turns terminal. notify=false (logout, teardown) sends none.
        val cancelOffer = if (current === item && notify && item.nativeAcceptOut && !item.active &&
            (cause == "local_hangup" || cause == "connection_lost")) ledger.retainedOffer(item.call) else null
        if (current !== item || !ledger.terminal(item.call, cause)) return
        when (cause) {
            "local_hangup" -> Log.i(TAG, "voiceV4 enum finish cause=local_hangup")
            "connection_lost" -> Log.i(TAG, "voiceV4 enum finish cause=connection_lost")
            "authenticated_peer_end" -> Log.i(TAG, "voiceV4 enum finish cause=authenticated_peer_end")
            else -> Log.i(TAG, "voiceV4 enum finish cause=other")
        }
        enumSeen.removeAll { it.startsWith(item.call.callId + "|") }
        VoiceV4DiagLog.line("voiceV4 finish site=$site cause=$cause notify=$notify")
        platform.markEnded(item.call)
        terminalCall = item.call
        current = null
        answer.end(item.call)
        if (cancelOffer != null) cancelCaller(item, cancelOffer, cause)
        val stopped = {
            if (notify) platform.event(binding(item.call, "voiceV4Terminal").put("cause", cause))
            platform.finishWork {
                caller.end(item.call)
                callee.end(item.call)
                item.runtime?.stop()
                VoiceV4CalleeRelays.CallOwnBasis.clear(item.call.callId)
                delivery?.invoke()
            }
        }
        if (item.systemEnd?.stopped == true) stopped() else stopLocal(item.call, stopped)
    }

    /**
     * H43 R1: the existing pre-connect end ([Platform.endPeerMailbox], voice_end_v1), once, off the host lock. A local end
     * is also how the shell closes a call the caller ended, and that end line may be handled just after: the send waits
     * [CALLER_END_GRACE_MS] for it.
     */
    private fun cancelCaller(item: Running, offer: JSONObject, cause: String) {
        val send = {
            if (!item.callerEnded && platform.account() == item.call.eoa) platform.work {
                platform.endPeerMailbox(item.call, offer.getString("from"), offer)
            }
        }
        if (cause != "local_hangup") {
            send()
            return
        }
        heldCancel = item
        platform.later(CALLER_END_GRACE_MS) {
            synchronized(this) {
                if (heldCancel === item) heldCancel = null
                send()
            }
        }
    }

    private fun stopLocal(call: VoiceV4BridgeLedger.Call, stopped: () -> Unit) {
        platform.onDeviceThread {
            platform.stopMedia(call)
            platform.stopCamera(call)
            platform.disconnectTelecom(call)
            stopped()
        }
    }

    private fun binding(call: VoiceV4BridgeLedger.Call, action: String) = JSONObject()
        .put("action", action).put("callId", call.callId).put("sessionId", call.sessionId)
        .put("eoa", call.eoa).put("generation", call.generation)

    private fun refused(ack: JSONObject, error: String): JSONObject {
        when (error) {
            "bad_request" -> Log.i(TAG, "voiceV4 enum command result=bad_request")
            "stale_generation" -> Log.i(TAG, "voiceV4 enum command result=stale_generation")
            "duplicate_request" -> Log.i(TAG, "voiceV4 enum command result=duplicate_request")
            "not_active" -> Log.i(TAG, "voiceV4 enum command result=not_active")
            "answer_not_authorized" -> Log.i(TAG, "voiceV4 enum command result=answer_not_authorized")
            "unknown_command" -> Log.i(TAG, "voiceV4 enum command result=unknown_command")
            "runtime_unavailable" -> Log.i(TAG, "voiceV4 enum command result=runtime_unavailable")
            else -> Log.i(TAG, "voiceV4 enum command result=other")
        }
        return ack.put("ok", false).put("error", error)
    }

    private fun JSONObject.similarTo(other: JSONObject?): Boolean =
        other != null && jsonEqual(this, other)

    private fun jsonEqual(a: JSONObject, b: JSONObject): Boolean =
        a.keys().asSequence().toSet() == b.keys().asSequence().toSet() && a.keys().asSequence().all { key ->
            val left = a.get(key)
            val right = b.get(key)
            if (left is JSONObject && right is JSONObject) jsonEqual(left, right)
            else if (left is Number && right is Number) left.toString() == right.toString()
            else left == right
        }
}
