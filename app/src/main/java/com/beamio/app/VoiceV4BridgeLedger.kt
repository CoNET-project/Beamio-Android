package com.beamio.app

import org.json.JSONObject
import network.conet.chat.VoiceV4AcceptFactory
import network.conet.chat.VoiceV4GenerationGate

/** In-memory V4 bridge admission. A new WebView instance must discard this ledger. */
internal class VoiceV4BridgeLedger {
    data class Call(
        val eoa: String,
        val callId: String,
        val sessionId: String,
        val generation: String,
    )

    private data class Entry(val call: Call, val offer: JSONObject, val gate: VoiceV4GenerationGate,
                             var accepted: Boolean = false, var ended: Boolean = false,
                             val requestIds: MutableSet<Long> = HashSet())
    private val entries = HashMap<Call, Entry>()
    private val createRequestIds = HashSet<Long>()
    private var readyEoa: String? = null

    @Synchronized fun runtimeReady(eoa: String): Boolean = readyEoa == eoa

    @Synchronized fun setRuntimeReady(eoa: String, ready: Boolean) {
        val next = if (ready && EOA.matches(eoa)) eoa else null
        if (readyEoa != next) { entries.clear(); createRequestIds.clear() }
        readyEoa = next
    }

    /** Reload/account switch invalidates every prior event and request generation. */
    @Synchronized fun invalidateRuntime() {
        readyEoa = null
        entries.clear()
        createRequestIds.clear()
    }

    @Synchronized fun reserveCreateRequest(reqId: Long): Boolean =
        readyEoa != null && reqId in 1L..9007199254740991L && createRequestIds.add(reqId)

    @Synchronized fun openCaller(eoa: String, offer: JSONObject, nowMs: Long): Call? {
        if (readyEoa != eoa || offer.optString("from") != eoa ||
            VoiceV4Admission.offerError(offer, offer.optString("to"), nowMs) != null) return null
        return open(eoa, offer)
    }

    @Synchronized fun openCallee(eoa: String, offer: JSONObject, nowMs: Long): Call? {
        if (readyEoa != eoa || offer.optString("to") != eoa ||
            VoiceV4Admission.offerError(offer, eoa, nowMs) != null) return null
        return open(eoa, offer)
    }

    private fun open(eoa: String, offer: JSONObject): Call {
        val gate = VoiceV4GenerationGate(eoa, offer.getString("callId"), offer.getString("sessionId"))
        val call = Call(eoa, gate.callId, gate.sessionId, gate.generation)
        entries.keys.removeAll { it.eoa == eoa && it.callId == call.callId && it.sessionId == call.sessionId }
        entries[call] = Entry(call, JSONObject(offer.toString()), gate)
        return call
    }

    @Synchronized fun matches(call: Call, args: JSONObject): Boolean =
        entries[call]?.takeIf { !it.ended }?.gate?.matches(args) == true

    @Synchronized fun find(args: JSONObject): Call? =
        entries.keys.firstOrNull { matches(it, args) }

    /** A snapshot of the verified original, never a bridge-supplied replacement. */
    @Synchronized fun retainedOffer(call: Call): JSONObject? =
        entries[call]?.takeIf { !it.ended && readyEoa == call.eoa }
            ?.offer?.let { JSONObject(it.toString()) }

    @Synchronized fun bindRequest(call: Call, reqId: Long, command: String): Boolean {
        val entry = entries[call]?.takeIf { !it.ended && readyEoa == call.eoa } ?: return false
        if (reqId !in 1L..9007199254740991L || reqId in entry.requestIds) return false
        // SDK r4 knows only its three original bridge commands. R6 decrypt is
        // host-only; the same generation and unique reqId still apply here.
        if (command !in setOf("voiceV4DecryptInner", "voiceV4Hangup") &&
            !entry.gate.bindRequest(reqId, command)) return false
        entry.requestIds.add(reqId)
        return true
    }

    @Synchronized fun ack(call: Call, reqId: Long, result: JSONObject? = null, error: String? = null): JSONObject? =
        entries[call]?.gate?.ack(reqId, result, error)

    @Synchronized fun acceptAck(call: Call, ack: JSONObject, command: String): Boolean =
        entries[call]?.gate?.acceptAck(ack, command) == true

    /** Only the retained original offer can authorize the caller's protected callback. */
    @Synchronized fun acceptReceived(call: Call, bridgeOffer: JSONObject, accept: JSONObject, nowMs: Long): String? {
        if (readyEoa != call.eoa) return "runtime_unavailable"
        val entry = entries[call] ?: return "stale_generation"
        if (entry.ended) return "call_ended"
        if (entry.accepted) return "replayed_accept"
        val error = VoiceV4Admission.offerError(entry.offer, entry.offer.optString("to"), nowMs)
            ?: VoiceV4AcceptFactory.verifyReceived(entry.offer, bridgeOffer, accept, call.eoa, nowMs)
        if (error != null) return error
        entry.accepted = true
        return null
    }

    /** First authenticated cause wins; the caller performs media, Telecom and page cleanup. */
    @Synchronized fun terminal(call: Call, cause: String): Boolean {
        if (cause !in setOf("authenticated_peer_end", "local_hangup", "connection_lost")) return false
        val entry = entries[call] ?: return false
        if (entry.ended) return false
        entry.ended = true
        return true
    }

    companion object { private val EOA = Regex("^0x[0-9a-f]{40}$") }
}
