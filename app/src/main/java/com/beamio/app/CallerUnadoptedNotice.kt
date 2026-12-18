package com.beamio.app

import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * After a tapped answer the page never adopted ends locally, the caller gets the existing pre-connect
 * end (the F7 frame, voice_end_v1) through [sender]. Rules:
 * - only when the local account equals the verified offer's `to`;
 * - the caller address is the verified offer's `from` only;
 * - off the caller thread, once per callId|sessionId, the result is logged only and never throws;
 * - the local end is already done by the caller of [notify] and does not wait for this.
 * [C] is the context type (Context in the app, a stand-in in tests). Logging carries decision names only, never addresses.
 */
internal class CallerUnadoptedNotice<C>(
    private val accountOf: (C) -> String?,
    private val sender: (C, String, String, String, String) -> Boolean,
    private val logger: (String) -> Unit = {},
    private val worker: Executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-v4-caller-end").apply { isDaemon = true }
    },
) {
    enum class Decision { SEND, SKIP_NO_ACCOUNT, SKIP_NOT_CALLEE, SKIP_NO_CALL_ID, SKIP_NO_CALLER, SKIP_ALREADY_SENT }

    private val sent = HashSet<String>()

    /** The pure decision. A SEND marks the call as sent, so a second decision for it is SKIP_ALREADY_SENT. */
    @Synchronized
    fun decide(account: String?, offer: JSONObject, callId: String, sessionId: String): Decision {
        val local = account?.trim()?.lowercase().orEmpty()
        if (local.isEmpty()) return Decision.SKIP_NO_ACCOUNT
        val to = offer.optString("to").trim().lowercase()
        if (to.isEmpty() || local != to) return Decision.SKIP_NOT_CALLEE
        if (callId.isBlank() || sessionId.isBlank()) return Decision.SKIP_NO_CALL_ID
        val from = offer.optString("from").trim().lowercase()
        if (!ADDRESS.matches(from)) return Decision.SKIP_NO_CALLER
        if (!sent.add("$callId|$sessionId")) return Decision.SKIP_ALREADY_SENT
        return Decision.SEND
    }

    /** Runs the decision and, on SEND, the sender, on [worker]. Never throws to the caller. */
    fun notify(context: C, offer: JSONObject, callId: String, sessionId: String) {
        worker.execute {
            val account = runCatching { accountOf(context) }.getOrNull()
            val decision = decide(account, offer, callId, sessionId)
            logger(decision.name)
            if (decision != Decision.SEND) return@execute
            val local = account?.trim()?.lowercase().orEmpty()
            val peer = offer.optString("from").trim().lowercase()
            val sentOk = runCatching { sender(context, local, peer, callId, sessionId) }.getOrDefault(false)
            logger(if (sentOk) "SENT" else "SEND_FAILED")
        }
    }

    private companion object {
        val ADDRESS = Regex("0x[0-9a-f]{40}")
    }
}

/**
 * Pure rule for choosing the offer a failed answer may notify the caller with (no Android).
 * An offer is used only when its own callId and sessionId equal the tapped call exactly, so a different call's
 * offer, held in the same cold slot, never sends this call's identifiers to its caller.
 */
internal object AnswerEndNotice {
    fun offerOf(candidates: List<JSONObject?>, callId: String, sessionId: String): JSONObject? {
        if (callId.isBlank() || sessionId.isBlank()) return null
        return candidates.firstOrNull { offer ->
            offer != null && offer.optString("callId") == callId && offer.optString("sessionId") == sessionId
        }
    }
}
