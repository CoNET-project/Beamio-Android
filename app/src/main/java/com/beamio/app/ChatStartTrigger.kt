package com.beamio.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioConetChatModule
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Shell side of the cold-start initialisation (protocol items 2, 3 and 7) and of the two channels that carry the page's
 * acks. The shell calls the SDK's public `startFromStore` with a whitelisted reason, and only on events that already exist:
 * the cold start, the next foreground or unlock (bounded retries), an ok ack of pwaWalletSync or passcodeUnlock on either
 * channel, and the native create / register. Every SDK call runs on [executor], never on the page, credential or main
 * thread. Nothing here adds a timer, a bridge command, a field, a reply or an event.
 */
internal object ChatStartTrigger {
    private const val TAG = "BeamioChatStart"

    /** Reason for every ack-driven start and for native create / register. SDK maps it to PWA_SYNC (allows a pending session). */
    private const val REASON_ACK = "pwaWalletSync"

    /** Reason for the cold start and its retries. SDK maps it to COLD_START and still refuses an unreadable wallet. */
    private const val REASON_COLD = "coldStart"

    private const val PASSCODE_UNLOCK = "passcodeUnlock"

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "chat-start-from-store").apply { isDaemon = true }
    }

    /** Created on first use only: the unit tests load this object without an Android main looper. */
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val gate = StartOnceGate()
    private val retry = ColdStartRetry()

    /**
     * True only for an ok ack of pwaWalletSync or passcodeUnlock that answers the request with [expectedReqId]. A failed
     * ack (write_failed, untrusted_source, bad_request, ...), another reqId or another command never starts the SDK.
     * [payload] is a bare ack: the window channel's answer, or the chat channel's `event` (see [ChatStartKeys.unwrapAck]).
     */
    fun shouldStart(command: String, payload: JSONObject, expectedReqId: String?): Boolean {
        if (command != "pwaWalletSync" && command != PASSCODE_UNLOCK) return false
        if (expectedReqId.isNullOrBlank()) return false
        if (payload.optString("type") != "ack" || payload.optString("reqId") != expectedReqId) return false
        if (!payload.optBoolean("ok", false)) return false
        if (command == PASSCODE_UNLOCK) return payload.optJSONObject("result")?.optBoolean("unlocked", false) == true
        return true
    }

    /**
     * Called on every foreground (the first started activity of the app). The first call of the process is the cold start;
     * later calls are the one-time foreground retry while the cold start has not started the SDK. Main thread: no SDK call here.
     */
    fun onForeground(app: Context) {
        if (retry.takeAttempt() || retry.takeRetry(ColdStartRetry.Event.FOREGROUND)) submitColdStart(app)
    }

    /**
     * An ack from the chat channel: the SDK's envelope. The `event` field is the bare ack, handed to [onPageAck]. An envelope
     * without `event` does nothing.
     */
    fun onChatAck(app: Context, command: String, emitted: JSONObject, expectedReqId: String?, unlockCallId: String = "", unlockEoa: String = "") {
        val ack = ChatStartKeys.unwrapAck(emitted) ?: return
        onPageAck(app, command, ack, expectedReqId, unlockCallId, unlockEoa)
    }

    /**
     * A bare ack from either channel: the window channel's answer (trusted, as returned by the SDK) or the chat channel's
     * unwrapped event. Two effects, each acting once per event:
     * - an unlock release (passcodeUnlock ok, unlocked, same eoa): [IncomingUnlockFlow] clears the call's entry on the first
     *   release, so the second channel's ack finds nothing to authorize. No key is claimed here: a key claimed before the
     *   entry exists would block the first real release.
     * - the SDK start, once per (command, reqId) through [StartOnceGate]. A passcodeUnlock ok also gives the one-time unlock
     *   retry of the cold start.
     */
    fun onPageAck(app: Context, command: String, ack: JSONObject, expectedReqId: String?, unlockCallId: String = "", unlockEoa: String = "") {
        if (command == PASSCODE_UNLOCK && unlockCallId.isNotBlank() && UnlockAckEnvelope.isUnlockBareOk(ack, expectedReqId, unlockEoa)) {
            mainHandler.post { IncomingUnlockFlow.unlockOk(unlockCallId, unlockEoa) }
        }
        val key = ChatStartKeys.startKey(command, ack, expectedReqId) ?: return
        if (!startOnce(app, key)) return
        if (command == PASSCODE_UNLOCK && retry.takeRetry(ColdStartRetry.Event.UNLOCK)) submitColdStart(app)
    }

    /** The SDK's `nativeAccountCreateResult` with ok, as the module's nativeObserver receives it (envelope). Once per reqId. */
    fun onNativeEvent(app: Context, emitted: JSONObject) {
        val key = ChatStartKeys.nativeCreateKey(emitted) ?: return
        startOnce(app, key)
    }

    /** The shell's `accountCreateRegister` answer. Once per reqId, and only when the answer is ok. */
    fun onAccountRegisterAck(app: Context, reqId: Any?, ack: JSONObject) {
        val key = ChatStartKeys.accountRegisterKey(reqId, ack) ?: return
        startOnce(app, key)
    }

    /** Submits the start for [key] unless it was already acted on in this process. Returns true when it was submitted. */
    private fun startOnce(app: Context, key: String): Boolean {
        if (!gate.claim(key)) return false
        executor.execute {
            runCatching { BeamioConetChatModule.startFromStore(app, REASON_ACK) }
                .onFailure { Log.w(TAG, "startFromStore after ack failed ${it.javaClass.simpleName}") }
        }
        return true
    }

    /**
     * The cold start, off the caller's thread. It runs only while the stored account is a valid address (a read failure
     * counts as not readable, protocol 7); the SDK then refuses an unreadable or locked wallet itself. The attempt's result
     * is recorded in every case, so a retry is possible when it did not start the SDK.
     */
    private fun submitColdStart(app: Context) {
        executor.execute {
            var started = false
            try {
                val eoa = runCatching { BeamioChatPgpStore.load(app) }.getOrNull()?.eoa?.trim()?.lowercase().orEmpty()
                if (VoiceV4Wire.address.matches(eoa)) {
                    started = runCatching { BeamioConetChatModule.startFromStore(app, REASON_COLD) }
                        .onFailure { Log.w(TAG, "coldStart startFromStore failed ${it.javaClass.simpleName}") }
                        .getOrDefault(false)
                }
            } finally {
                retry.recordResult(started)
            }
        }
    }
}
