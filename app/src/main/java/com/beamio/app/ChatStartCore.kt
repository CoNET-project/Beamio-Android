package com.beamio.app

import org.json.JSONObject

/**
 * The shell's start decisions, with every platform effect behind [ChatStartPort], so the JVM tests run the same logic as the
 * app: the cold start and its bounded retries, and one start per key. [ChatStartTrigger] is the Android entry point; it only
 * builds the Android port and forwards each event.
 *
 * Page generation ([generation]): every start key is scoped to the generation the shell reports (bumped where the page
 * epoch changes: a WebView build and a page start). The same reqId in another generation is a new event and starts again;
 * inside one generation the window channel and the chat channel share the key. Source of the window's reqId: the PWA sends
 * pwaWalletSync with reqId `9e8 + seq`, where `seq` comes from its `ne.dg()`: the larger of the value persisted in
 * localStorage (`beamio.shellTxSeq.v1`), an instance counter and the clock, plus one. So a reload does not reuse a reqId;
 * the generation is defence in depth, not the only guard. The chat transport's own counter (`reqSeq`) is not used for
 * pwaWalletSync on Android, where the window channel carries it.
 */
internal class ChatStartCore(
    private val port: ChatStartPort,
    private val generation: () -> Long,
) {
    private val gate = StartOnceGate()
    private val retry = ColdStartRetry()

    /** Every foreground (the first started activity). The first call is the cold start; later calls may retry it once. */
    fun onForeground() {
        if (retry.takeAttempt() || retry.takeRetry(ColdStartRetry.Event.FOREGROUND)) submitColdStart()
    }

    /** An ack from the chat channel: the SDK's envelope. The `event` field is the bare ack; an envelope without it does nothing. */
    fun onChatAck(command: String, emitted: JSONObject, expectedReqId: String?) {
        val ack = ChatStartKeys.unwrapAck(emitted) ?: return
        onPageAck(command, ack, expectedReqId)
    }

    /**
     * The window channel's answer, the SDK's bare ack as the shell reads it. An untrusted request never starts the SDK,
     * whatever the answer says.
     */
    fun onWindowAnswer(trusted: Boolean, command: String, answer: JSONObject, expectedReqId: String?) {
        if (!trusted) return
        onPageAck(command, answer, expectedReqId)
    }

    /**
     * A bare ack from either channel: the SDK start, once per (command, reqId) and page generation. An ack gives the cold start
     * no retry.
     */
    fun onPageAck(command: String, ack: JSONObject, expectedReqId: String?) {
        val key = ChatStartKeys.startKey(command, ack, expectedReqId) ?: return
        // An ok pwaWalletSync ack that the shell accepted: a qualified mnemonic reached this process (VC202 plan A).
        port.noteMnemonicAccepted()
        startOnce(scoped(key))
    }

    /** The SDK's `nativeAccountCreateResult` with ok, as the module's nativeObserver receives it. Once per reqId and generation. */
    fun onNativeEvent(emitted: JSONObject) {
        val key = ChatStartKeys.nativeCreateKey(emitted) ?: return
        startOnce(scoped(key))
    }

    /** The shell's `accountCreateRegister` answer. Once per reqId and generation, and only when the answer is ok. */
    fun onAccountRegisterAck(reqId: Any?, ack: JSONObject) {
        val key = ChatStartKeys.accountRegisterKey(reqId, ack) ?: return
        startOnce(scoped(key))
    }

    private fun scoped(key: String): String = ChatStartKeys.scoped(generation(), key)

    /** Submits the start for [key] unless it was already acted on. Returns true when it was submitted. */
    private fun startOnce(key: String): Boolean {
        if (!gate.claim(key)) return false
        port.runOffMain {
            // A start the SDK did not report gives the key back, so the next trigger may start again (VC202 plan C).
            if (port.startFromStore(REASON_ACK)) port.replayPendingPushBind() else gate.release(key)
        }
        return true
    }

    /**
     * The cold start, off the caller's thread. It runs only while the stored account is a valid address (a read failure counts
     * as not readable); the SDK then refuses an unreadable or locked wallet itself. The result of every attempt is recorded,
     * so a retry is possible when the attempt did not start the SDK.
     */
    private fun submitColdStart() {
        port.runOffMain {
            var started = false
            try {
                val eoa = port.storedEoa().trim().lowercase()
                val legal = VoiceV4Wire.address.matches(eoa)
                port.noteStoredEoaLegal(legal)
                if (legal) started = port.startFromStore(REASON_COLD)
            } finally {
                retry.recordResult(started)
            }
            if (started) port.replayPendingPushBind()
        }
    }

    companion object {
        /** Reason for every ack-driven start and for native create / register. The SDK maps it to PWA_SYNC. */
        const val REASON_ACK = "pwaWalletSync"

        /** Reason for the cold start and its retries. The SDK maps it to COLD_START and still refuses an unreadable wallet. */
        const val REASON_COLD = "coldStart"
    }
}

/**
 * The effects of the shell's start decisions. Production: [ChatStartTrigger]'s Android port. Tests: a fake.
 * Every call is made from [ChatStartCore]; none is made from a page, credential or unlock callback.
 */
internal interface ChatStartPort {
    /** Runs [task] on the start executor: one thread, in submission order, never on the page, credential or main thread. */
    fun runOffMain(task: () -> Unit)

    /** Runs [task] later on the main thread. Never inline. */
    fun postMain(task: () -> Unit)

    /** The stored account's eoa as the PGP store has it (untrimmed, any case); "" when it cannot be read. */
    fun storedEoa(): String

    /** The SDK's `startFromStore(reason)`. True only when the SDK reports the start; a failure is logged and gives false. */
    fun startFromStore(reason: String): Boolean

    /** Records whether the stored eoa is a legal address (VC202 plan A signal). Default: nothing. */
    fun noteStoredEoaLegal(legal: Boolean) {}

    /** Records that an ok pwaWalletSync ack was accepted by the shell (VC202 plan A signal). Default: nothing. */
    fun noteMnemonicAccepted() {}

    /** Replays the pending bindPushIdentity after a successful start (VC202 plan A replay). Default: nothing. */
    fun replayPendingPushBind() {}
}
