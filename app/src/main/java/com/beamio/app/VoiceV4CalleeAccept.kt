package com.beamio.app

import network.conet.chat.BeamioConetChatModule
import network.conet.chat.VoiceV4AcceptFactory
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Host-internal class of SDK error codes (relay announce). SDK `relay` maps to host `channel` for internal classification,
 * logs and test assertions only. It does not add, change or rename any bridge reply, event or field, and a failed accept
 * still emits no voiceV4AcceptReady.
 */
internal object VoiceV4RelayErrorClass {
    const val SDK_RELAY = "relay"
    const val HOST_CHANNEL = "channel"

    fun hostClass(sdkCode: String?): String? = if (sdkCode == SDK_RELAY) HOST_CHANNEL else sdkCode
}

/** One signed accept per live callee generation. The caller supplies the answer/unlock/resume authorization. */
internal class VoiceV4CalleeAccept(
    private val admission: VoiceV4Admission,
    private val ledger: VoiceV4BridgeLedger,
    private val api: Api = NativeApi,
    private val newSid: () -> String = {
        ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    },
    /** The callee's receiving nodes for ev (voice) and eV (video) for this offer; null when none may be used (B6 §3, §5.1). */
    private val relays: (JSONObject) -> Pair<String, String>?,
    /** The last key verdict of this call (pass, deny or unconfirmed), or null when none yet. Null here: no wait at all. */
    private val verdictOf: ((String, String) -> String?)? = null,
) {
    interface Api {
        fun prepare(sid: String): JSONObject
        fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                   nowMs: Long, notAfter: Long): JSONObject
        fun forget(sid: String)
    }

    /** Host-side class of the last failed create (internal only; never sent over the bridge). */
    @Volatile internal var lastFailureClass: String? = null
        private set

    /** [ev], [eV] and [notAfter] are kept so the accept can be re-signed with other relays before it is sent (F7). */
    private data class Saved(val event: JSONObject, val sids: Set<String>,
                             val ev: JSONObject? = null, val eV: JSONObject? = null, val notAfter: Long = 0L)
    private val saved = HashMap<VoiceV4BridgeLedger.Call, Saved>()
    private val building = HashSet<VoiceV4BridgeLedger.Call>()

    /**
     * Route selection with the verdict wait (RULING §二). Without a verdict source the selection runs alone, as before.
     * With one, it runs beside the wait and the two share the 8 s deadline; see [AcceptRouteWait].
     */
    private fun routeWait(call: VoiceV4BridgeLedger.Call, offer: JSONObject,
                          authorized: () -> Boolean): AcceptRouteWait.Outcome<Pair<String, String>> {
        val verdict = verdictOf ?: return AcceptRouteWait.Outcome(relays(offer), null, false)
        return AcceptRouteWait<Pair<String, String>>().run(
            route = { relays(offer) },
            verdict = { verdict(call.callId, call.sessionId) },
            cancelled = { !authorized() },
        )
    }

    /** Returns null on any missing authorization or signature; no event may be emitted then. */
    fun build(call: VoiceV4BridgeLedger.Call, nowMs: Long, onRejected: (String) -> Unit = {}, authorized: () -> Boolean): JSONObject? {
        fun reject(category: String): Nothing? {
            VoiceV4DiagLog.line("voiceV4 accept rejected class=$category")
            onRejected(category)
            return null
        }
        synchronized(this) {
            saved[call]?.let {
                val offer = ledger.retainedOffer(call)
                return if (offer != null && authorized() &&
                    admission.offerError(offer, call.eoa, nowMs) == null)
                    JSONObject(it.event.toString()) else reject("SAVED_INVALID")
            }
            if (!building.add(call)) return reject("CONCURRENT")
        }
        val owned = LinkedHashSet<String>()
        try {
            if (!authorized()) return reject("AUTH_INITIAL")
            val offer = ledger.retainedOffer(call) ?: return reject("OFFER_MISSING")
            if (offer.optString("to") != call.eoa) return reject("OFFER_INVALID")
            if (admission.offerError(offer, call.eoa, nowMs) != null) return reject("OFFER_INVALID")
            val notAfter = offer.getLong("expiresAt") / 1000L
            fun prepare(): JSONObject? {
                val sid = newSid()
                if (!VoiceV4Wire.id.matches(sid) || !owned.add(sid) ||
                    sid in setOf(call.callId, call.sessionId,
                        offer.getJSONObject("cv").getString("sid"), offer.getJSONObject("cV").getString("sid"))) return null
                val result = api.prepare(sid)
                return result.takeIf { it.opt("ok") == true }?.optJSONObject("channel")
                    ?.takeIf { it.optString("sid") == sid }
            }
            // S4 (iOS 134 order): take the relay table first, then generate the two channels, then sign the accept.
            if (!authorized()) return reject("AUTH_PRE_ROUTE")
            if (ledger.retainedOffer(call)?.toString() != offer.toString()) return reject("RETAINED_PRE_ROUTE")
            val waited = routeWait(call, offer, authorized)
            if (waited.cancelled) return reject("AUTH_ROUTE_WAIT")
            val (evRelay, eVRelay) = waited.route ?: run {
                // B6 §3: no usable node (own or caller mailbox excluded, or the caller's route unreadable). Nothing is announced.
                lastFailureClass = VoiceV4RelayErrorClass.HOST_CHANNEL
                return reject("ROUTE")
            }
            // Pre-create guard: the retained offer must still be identical after selection; authorized() is checked last.
            if (ledger.retainedOffer(call)?.toString() != offer.toString()) return reject("RETAINED_POST_ROUTE")
            if (!authorized()) return reject("AUTH_POST_ROUTE")
            val ev = prepare() ?: return reject("PREPARE_FIRST")
            val eV = prepare() ?: return reject("PREPARE_SECOND")
            android.util.Log.i("BeamioVoiceCall", "voiceV4 enum keys result=both")
            if (!authorized()) return reject("AUTH_POST_PREPARE")
            if (ledger.retainedOffer(call)?.toString() != offer.toString()) return reject("RETAINED_POST_PREPARE")
            val result = api.create(offer, ev, eV, evRelay, eVRelay, nowMs, notAfter)
            if (result.opt("ok") != true) {
                // Relay announce: SDK code `relay` is classed as host `channel` for logs and tests only. Nothing reaches the bridge.
                val code = result.optString("error")
                lastFailureClass = VoiceV4RelayErrorClass.hostClass(code.ifEmpty { null })
                return reject(when (code) {
                    "relay" -> "CREATE_RELAY"
                    "sign_failed" -> "CREATE_SIGN_FAILED"
                    "signature" -> "CREATE_SIGNATURE"
                    "channel" -> "CREATE_CHANNEL"
                    "limits" -> "CREATE_LIMITS"
                    "malformed" -> "CREATE_MALFORMED"
                    "no_key" -> "CREATE_NO_KEY"
                    "not_ready" -> "CREATE_NOT_READY"
                    "account" -> "CREATE_ACCOUNT"
                    "not_approved" -> "CREATE_NOT_APPROVED"
                    "relay_key_check_failed" -> "CREATE_RELAY_KEY_CHECK_FAILED"
                    "channel_sid" -> "CREATE_CHANNEL_SID"
                    "too_large" -> "CREATE_TOO_LARGE"
                    "shape" -> "CREATE_SHAPE"
                    "from" -> "CREATE_FROM"
                    "to" -> "CREATE_TO"
                    "identity" -> "CREATE_IDENTITY"
                    "session" -> "CREATE_SESSION"
                    "time" -> "CREATE_TIME"
                    "offer:too_large" -> "CREATE_OFFER_TOO_LARGE"
                    "offer:shape" -> "CREATE_OFFER_SHAPE"
                    "offer:call_id" -> "CREATE_OFFER_CALL_ID"
                    "offer:session_id" -> "CREATE_OFFER_SESSION_ID"
                    "offer:from" -> "CREATE_OFFER_FROM"
                    "offer:to" -> "CREATE_OFFER_TO"
                    "offer:identity" -> "CREATE_OFFER_IDENTITY"
                    "offer:recipient" -> "CREATE_OFFER_RECIPIENT"
                    "offer:codec" -> "CREATE_OFFER_CODEC"
                    "offer:time" -> "CREATE_OFFER_TIME"
                    "offer:channel" -> "CREATE_OFFER_CHANNEL"
                    "offer:channel_sid" -> "CREATE_OFFER_CHANNEL_SID"
                    "offer:signature" -> "CREATE_OFFER_SIGNATURE"
                    "offer:malformed" -> "CREATE_OFFER_MALFORMED"
                    else -> "CREATE_OTHER"
                })
            }
            val accept = result.optJSONObject("accept") ?: return reject("ACCEPT_MISSING")
            if (result.optString("offerSigSha256") != VoiceV4AcceptFactory.offerSigSha256(offer)) return reject("HASH")
            if (admission.acceptError(offer, accept, offer.getString("from"), nowMs) != null) return reject("VALIDATION")
            if (!authorized()) return reject("AUTH_POST_CREATE")
            if (ledger.retainedOffer(call)?.toString() != offer.toString()) return reject("RETAINED_POST_CREATE")
            val event = JSONObject().put("action", "voiceV4AcceptReady")
                .put("callId", call.callId).put("sessionId", call.sessionId)
                .put("eoa", call.eoa).put("generation", call.generation)
                .put("offerSigSha256", result.getString("offerSigSha256"))
                .put("accept", JSONObject(accept.toString()))
            synchronized(this) {
                if (!authorized() || ledger.retainedOffer(call) == null) return reject("FINAL_SAVE")
                saved[call] = Saved(event, owned.toSet(), ev, eV, notAfter)
            }
            android.util.Log.i("BeamioVoiceCall", "voiceV4 enum accept result=created")
            return JSONObject(event.toString())
        } catch (_: Exception) {
            return reject("THROW")
        } finally {
            synchronized(this) { building.remove(call) }
            val retained = synchronized(this) { saved[call]?.sids }
            if (retained != owned) owned.forEach(api::forget)
        }
    }

    /** Only this call's native ephemeral keys are forgotten. */
    /**
     * F7 relay re-choice before the accept is sent (relay announce §5.2): re-signs the saved accept with the new
     * receive relays by role ("ev", "eV"). The channels (sid, keys) stay as built, so the listens already open keep
     * their sids. Returns the event to send in place of the pending one, or null when it cannot be re-signed.
     * Not used once the accept has been emitted: the host refuses before calling this.
     */
    fun resign(call: VoiceV4BridgeLedger.Call, nowMs: Long, relays: Map<String, String>, authorized: () -> Boolean): JSONObject? {
        val old = synchronized(this) { saved[call] } ?: return null
        val ev = old.ev ?: return null
        val eV = old.eV ?: return null
        return try {
            if (!authorized()) return null
            val offer = ledger.retainedOffer(call) ?: return null
            val evRelay = relays["ev"] ?: return null
            val eVRelay = relays["eV"] ?: return null
            val result = api.create(offer, ev, eV, evRelay, eVRelay, nowMs, old.notAfter)
            if (result.opt("ok") != true) {
                lastFailureClass = VoiceV4RelayErrorClass.hostClass(result.optString("error").ifEmpty { null })
                return null
            }
            val accept = result.optJSONObject("accept") ?: return null
            if (result.optString("offerSigSha256") != VoiceV4AcceptFactory.offerSigSha256(offer) ||
                admission.acceptError(offer, accept, offer.getString("from"), nowMs) != null ||
                !authorized() || ledger.retainedOffer(call)?.toString() != offer.toString()) return null
            val event = JSONObject(old.event.toString()).put("accept", JSONObject(accept.toString()))
                .put("offerSigSha256", result.getString("offerSigSha256"))
            synchronized(this) {
                if (saved[call] !== old || !authorized()) return null
                saved[call] = old.copy(event = event)
            }
            JSONObject(event.toString())
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized fun end(call: VoiceV4BridgeLedger.Call) {
        saved.remove(call)?.sids?.forEach(api::forget)
    }

    private object NativeApi : Api {
        override fun prepare(sid: String) = VoiceV4Keys.shared.prepare("callee", sid, true)
        override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                            nowMs: Long, notAfter: Long) = BeamioConetChatModule.voiceV4CreateAccept(
            offer, ev, eV, evRelay, eVRelay, nowMs, notAfter, 0, 0)
        override fun forget(sid: String) { VoiceV4Keys.shared.forget(sid) }
    }
}
