package com.beamio.app

import network.conet.chat.BeamioConetChatSignBroker
import network.conet.chat.VoiceV4Wire as SdkWire
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.Executors
import android.util.Log

private const val TAG = "BeamioVoiceCall"

/** Host-owned caller offer. No account or ephemeral private key is returned to the page. */
internal class VoiceV4CallerOffer(
    private val admission: VoiceV4Admission,
    private val ledger: VoiceV4BridgeLedger,
    private val api: Api = NativeApi,
    private val newId: () -> String = {
        ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    },
) {
    interface Api {
        fun prepare(sid: String): JSONObject
        fun sign(eoa: String, canonical: String): String?
        fun forget(sid: String)
    }

    private val owned = HashMap<VoiceV4BridgeLedger.Call, Set<String>>()
    private var epoch = 0L
    private val cleanup = Executors.newSingleThreadExecutor { job -> Thread(job, "voice-v4-caller-cleanup").apply { isDaemon = true } }

    /**
     * Builds a signed offer. [relays] is the caller's receive pair (`cv` voice, `cV` video) as **OpenPGP public armors**
     * (B6 `relayArmor`). Armor must be attached **before** auth/offer signing so `authCanonical` covers `relayArmorSha256`.
     */
    fun create(eoa: String, to: String, nowMs: Long, relays: Pair<String, String>): Pair<VoiceV4BridgeLedger.Call, JSONObject>? {
        if (!VoiceV4Wire.address.matches(eoa) || !VoiceV4Wire.address.matches(to) || eoa == to ||
            nowMs !in 0..(9007199254740991L - 900_000L)) return null
        if (relays.first.isBlank() || relays.second.isBlank()) return null
        val ids = List(4) { newId() }
        if (ids.toSet().size != 4 || ids.any { !VoiceV4Wire.id.matches(it) }) return null
        val started = synchronized(this) { epoch }
        val created = LinkedHashSet<String>()
        var committed = false
        try {
            val expires = nowMs + 900_000L
            fun channel(role: String, sid: String, relayArmor: String): JSONObject? {
                created.add(sid)
                val prepared = api.prepare(sid).takeIf { it.opt("ok") == true }?.optJSONObject("channel") ?: return null
                if (prepared.optString("sid") != sid || !VoiceV4Wire.channel(JSONObject(prepared.toString()).put("auth", JSONObject()))) return null
                // B6: relayArmor is part of the signed channel closed set; attach before authCanonical.
                val c = JSONObject(prepared.toString()).put("relayArmor", relayArmor)
                val auth = JSONObject().put("from", eoa).put("validUntil", expires)
                c.put("auth", auth)
                val sig = api.sign(eoa, SdkWire.authCanonical(ids[0], ids[1], role, c)) ?: run {
                    Log.i(TAG, "voiceV4 enum offerSub cause=sign_failed")
                    return null
                }
                auth.put("sig", sig)
                return c
            }
            val cv = channel("cv", ids[2], relays.first) ?: return null
            val cV = channel("cV", ids[3], relays.second) ?: return null
            if (synchronized(this) { epoch != started }) return null
            val offer = JSONObject().put("type", "voice_call_offer_v1").put("proto", 4)
                .put("callId", ids[0]).put("sessionId", ids[1]).put("from", eoa).put("to", to)
                .put("codec", "opus").put("createdAt", nowMs).put("expiresAt", expires)
                .put("timestamp", nowMs).put("cv", cv).put("cV", cV)
            val offerSig = api.sign(eoa, SdkWire.offerCanonical(offer)) ?: run {
                Log.i(TAG, "voiceV4 enum offerSub cause=sign_failed")
                return null
            }
            offer.put("sig", offerSig)
            if (admission.offerError(offer, to, nowMs) != null) return null
            val call = ledger.openCaller(eoa, offer, nowMs) ?: return null
            synchronized(this) {
                if (epoch != started || ledger.retainedOffer(call) == null) return null
                owned[call] = created.toSet()
            }
            committed = true
            return call to offer
        } catch (_: Exception) {
            return null
        } finally {
            if (!committed) created.forEach(api::forget)
        }
    }

    @Synchronized fun end(call: VoiceV4BridgeLedger.Call) {
        owned.remove(call)?.let { sids -> cleanup.execute { sids.forEach(api::forget) } }
    }

    @Synchronized fun invalidate() {
        epoch++
        val sids = owned.values.flatten().toSet()
        owned.clear()
        if (sids.isNotEmpty()) cleanup.execute { sids.forEach(api::forget) }
    }

    private object NativeApi : Api {
        override fun prepare(sid: String) = VoiceV4Keys.shared.prepare("caller", sid, true)
        override fun sign(eoa: String, canonical: String) = BeamioConetChatSignBroker.signVoiceV4ForAccount(eoa, canonical)
        override fun forget(sid: String) { VoiceV4Keys.shared.forget(sid) }
    }
}
