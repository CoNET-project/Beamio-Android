package com.beamio.app

import android.content.Context
import android.util.Log
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioConetChatModule
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shell side of the cold-start initialisation (protocol items 2, 3 and 7). After a successful page credential ack the SDK
 * continues the account start (startFromStore), and a cold process with a readable current wallet is woken once. Every
 * SDK call runs on [executor], never on the page, credential or main thread.
 */
internal object ChatStartTrigger {
    private const val TAG = "BeamioChatStart"

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "chat-start-from-store").apply { isDaemon = true }
    }

    /**
     * True only for an ok ack of pwaWalletSync or passcodeUnlock that answers the request with [expectedReqId]. A failed
     * ack (write_failed, untrusted_source, bad_request, ...), another reqId or another command never starts the SDK.
     */
    fun shouldStart(command: String, payload: JSONObject, expectedReqId: String?): Boolean {
        if (command != "pwaWalletSync" && command != "passcodeUnlock") return false
        if (expectedReqId.isNullOrBlank()) return false
        if (payload.optString("type") != "ack" || payload.optString("reqId") != expectedReqId) return false
        if (!payload.optBoolean("ok", false)) return false
        if (command == "passcodeUnlock") return payload.optJSONObject("result")?.optBoolean("unlocked", false) == true
        return true
    }

    /**
     * Entry point for the call site. [emitted] is the SDK's envelope `{action:"chatModuleEvent", event:{...}}`, which is
     * what the shell's callback receives. The ack is its `event` field; an envelope without `event` never starts the SDK.
     */
    fun shouldStartFromEmitted(command: String, emitted: JSONObject, expectedReqId: String?): Boolean {
        val event = emitted.optJSONObject("event") ?: return false
        return shouldStart(command, event, expectedReqId)
    }

    /** Called after the ack has been handed to the page. The reason label is fixed by the coding order. */
    fun startFromStoreAfterAck(app: Context) {
        executor.execute {
            runCatching { BeamioConetChatModule.startFromStore(app, "pwaWalletSync") }
                .onFailure { Log.w(TAG, "startFromStore after ack failed ${it.javaClass.simpleName}") }
        }
    }

    /** Claims a one-shot flag. Only the first caller gets true. */
    fun claimOnce(flag: AtomicBoolean): Boolean = flag.compareAndSet(false, true)

    /**
     * One cold-start wake per process, and only while the current wallet is readable and valid. A read failure counts as
     * not readable: it does not start the SDK here (protocol 7 sends it to onboarding).
     */
    fun coldStartWake(app: Context, claim: AtomicBoolean) {
        if (!claimOnce(claim)) return
        executor.execute {
            val eoa = runCatching { BeamioChatPgpStore.load(app) }.getOrNull()?.eoa?.trim()?.lowercase().orEmpty()
            if (!VoiceV4Wire.address.matches(eoa)) return@execute
            runCatching { BeamioConetChatModule.wake(app, "coldStart") }
                .onFailure { Log.w(TAG, "coldStart wake failed ${it.javaClass.simpleName}") }
        }
    }
}
