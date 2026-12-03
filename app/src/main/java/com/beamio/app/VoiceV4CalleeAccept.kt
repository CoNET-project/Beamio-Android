package com.beamio.app

import network.conet.chat.BeamioConetChatModule
import network.conet.chat.VoiceV4AcceptFactory
import org.json.JSONObject
import java.security.SecureRandom

/** One signed accept per live callee generation. The caller supplies the answer/unlock/resume authorization. */
internal class VoiceV4CalleeAccept(
    private val ledger: VoiceV4BridgeLedger,
    private val api: Api = NativeApi,
    private val newSid: () -> String = {
        ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    },
) {
    interface Api {
        fun prepare(sid: String): JSONObject
        fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, nowMs: Long,
                   notAfter: Long): JSONObject
        fun forget(sid: String)
    }

    private data class Saved(val event: JSONObject, val sids: Set<String>)
    private val saved = HashMap<VoiceV4BridgeLedger.Call, Saved>()
    private val building = HashSet<VoiceV4BridgeLedger.Call>()

    /** Returns null on any missing authorization or signature; no event may be emitted then. */
    fun build(call: VoiceV4BridgeLedger.Call, nowMs: Long, authorized: () -> Boolean): JSONObject? {
        synchronized(this) {
            saved[call]?.let {
                val offer = ledger.retainedOffer(call)
                return if (offer != null && authorized() &&
                    VoiceV4Admission.offerError(offer, call.eoa, nowMs) == null)
                    JSONObject(it.event.toString()) else null
            }
            if (!building.add(call)) return null
        }
        val owned = LinkedHashSet<String>()
        try {
            if (!authorized()) return null
            val offer = ledger.retainedOffer(call) ?: return null
            if (offer.optString("to") != call.eoa ||
                VoiceV4Admission.offerError(offer, call.eoa, nowMs) != null) return null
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
            val result = api.create(offer, ev, eV, nowMs, notAfter)
            if (result.opt("ok") != true) return null
            val accept = result.optJSONObject("accept") ?: return null
            if (result.optString("offerSigSha256") != VoiceV4AcceptFactory.offerSigSha256(offer) ||
                VoiceV4Admission.acceptError(offer, accept, offer.getString("from"), nowMs) != null ||
                !authorized() || ledger.retainedOffer(call)?.toString() != offer.toString()) return null
            val event = JSONObject().put("action", "voiceV4AcceptReady")
                .put("callId", call.callId).put("sessionId", call.sessionId)
                .put("eoa", call.eoa).put("generation", call.generation)
                .put("offerSigSha256", result.getString("offerSigSha256"))
                .put("accept", JSONObject(accept.toString()))
            synchronized(this) {
                if (!authorized() || ledger.retainedOffer(call) == null) return null
                saved[call] = Saved(event, owned.toSet())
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
    @Synchronized fun end(call: VoiceV4BridgeLedger.Call) {
        saved.remove(call)?.sids?.forEach(api::forget)
    }

    private object NativeApi : Api {
        override fun prepare(sid: String) = VoiceV4Keys.shared.prepare("callee", sid, true)
        override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, nowMs: Long,
                            notAfter: Long) = BeamioConetChatModule.voiceV4CreateAccept(
            offer, ev, eV, nowMs, notAfter, 0, 0)
        override fun forget(sid: String) { VoiceV4Keys.shared.forget(sid) }
    }
}
