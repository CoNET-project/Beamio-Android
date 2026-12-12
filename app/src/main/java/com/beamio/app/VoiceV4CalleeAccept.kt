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

    /** Returns null on any missing authorization or signature; no event may be emitted then. */
    fun build(call: VoiceV4BridgeLedger.Call, nowMs: Long, authorized: () -> Boolean): JSONObject? {
        synchronized(this) {
            saved[call]?.let {
                val offer = ledger.retainedOffer(call)
                return if (offer != null && authorized() &&
                    admission.offerError(offer, call.eoa, nowMs) == null)
                    JSONObject(it.event.toString()) else null
            }
            if (!building.add(call)) return null
        }
        val owned = LinkedHashSet<String>()
        try {
            if (!authorized()) return null
            val offer = ledger.retainedOffer(call) ?: return null
            if (offer.optString("to") != call.eoa ||
                admission.offerError(offer, call.eoa, nowMs) != null) return null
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
            val ev = prepare() ?: return null
            val eV = prepare() ?: return null
            if (!authorized() || ledger.retainedOffer(call)?.toString() != offer.toString()) return null
            val (evRelay, eVRelay) = relays(offer) ?: run {
                // B6 §3: no usable node (own or caller mailbox excluded, or the caller's route unreadable). Nothing is announced.
                lastFailureClass = VoiceV4RelayErrorClass.HOST_CHANNEL
                return null
            }
            val result = api.create(offer, ev, eV, evRelay, eVRelay, nowMs, notAfter)
            if (result.opt("ok") != true) {
                // Relay announce: SDK code `relay` is classed as host `channel` for logs and tests only. Nothing reaches the bridge.
                lastFailureClass = VoiceV4RelayErrorClass.hostClass(result.optString("error").ifEmpty { null })
                return null
            }
            val accept = result.optJSONObject("accept") ?: return null
            if (result.optString("offerSigSha256") != VoiceV4AcceptFactory.offerSigSha256(offer) ||
                admission.acceptError(offer, accept, offer.getString("from"), nowMs) != null ||
                !authorized() || ledger.retainedOffer(call)?.toString() != offer.toString()) return null
            val event = JSONObject().put("action", "voiceV4AcceptReady")
                .put("callId", call.callId).put("sessionId", call.sessionId)
                .put("eoa", call.eoa).put("generation", call.generation)
                .put("offerSigSha256", result.getString("offerSigSha256"))
                .put("accept", JSONObject(accept.toString()))
            synchronized(this) {
                if (!authorized() || ledger.retainedOffer(call) == null) return null
                saved[call] = Saved(event, owned.toSet(), ev, eV, notAfter)
            }
            return JSONObject(event.toString())
        } catch (_: Exception) {
            return null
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
