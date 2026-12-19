package com.beamio.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import network.conet.chat.BeamioChatPgpStore
import com.beamio.app.nativekey.NativeMnemonicAcceptance
import com.beamio.app.nativekey.ShellNoKeyGate
import network.conet.chat.BeamioConetChatModule
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Android entry point of the shell's cold-start initialisation (protocol items 2, 3 and 7) and of the two channels that carry
 * the page's acks. The shell calls the SDK's public `startFromStore` with a whitelisted reason, and only on events that
 * already exist: the cold start, the next foreground (bounded retries), an ok ack of pwaWalletSync on either channel, and the
 * native create / register. The decisions are in [ChatStartCore]; this object builds the Android port and forwards each
 * event. Nothing here adds a timer, a bridge command, a field, a reply or an event.
 */
internal object ChatStartTrigger {
    private const val TAG = "BeamioChatStart"

    /** One thread, in order: every SDK call and every PGP-store read of the start runs here. */
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "chat-start-from-store").apply { isDaemon = true }
    }

    /** Created on first use only: the unit tests load this object without an Android main looper. */
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** The shell's page generation; see [ChatStartCore] for what it scopes. */
    private val generation = AtomicLong(0L)

    @Volatile private var core: ChatStartCore? = null

    /**
     * True only for an ok ack of pwaWalletSync that answers the request with [expectedReqId]. A failed ack (write_failed,
     * untrusted_source, bad_request, ...), another reqId or another command never starts the SDK. [payload] is a bare ack: the
     * window channel's answer, or the chat channel's `event` (see [ChatStartKeys.unwrapAck]).
     */
    fun shouldStart(command: String, payload: JSONObject, expectedReqId: String?): Boolean {
        if (command != "pwaWalletSync") return false
        if (expectedReqId.isNullOrBlank()) return false
        if (payload.optString("type") != "ack" || payload.optString("reqId") != expectedReqId) return false
        if (!payload.optBoolean("ok", false)) return false
        return true
    }

    /**
     * The shell starts a new page generation where its page epoch changes (a WebView build and a page start). Keys of the
     * earlier generation no longer suppress the new one.
     */
    fun newPageGeneration() {
        generation.incrementAndGet()
    }

    /** Every foreground (the first started activity of the app). Main thread: no SDK call here. */
    fun onForeground(app: Context) = core(app).onForeground()

    /** An ack from the chat channel: the SDK's envelope. Main thread: no SDK call here. */
    fun onChatAck(app: Context, command: String, emitted: JSONObject, expectedReqId: String?) =
        core(app).onChatAck(command, emitted, expectedReqId)

    /** The window channel's bare answer, with the trust verdict of the request. Untrusted: nothing starts. */
    fun onWindowAnswer(
        app: Context,
        trusted: Boolean,
        command: String,
        answer: JSONObject,
        expectedReqId: String?,
    ) = core(app).onWindowAnswer(trusted, command, answer, expectedReqId)

    /** The SDK's `nativeAccountCreateResult` as the module's nativeObserver receives it. */
    fun onNativeEvent(app: Context, emitted: JSONObject) = core(app).onNativeEvent(emitted)

    /** The shell's `accountCreateRegister` answer. */
    fun onAccountRegisterAck(app: Context, reqId: Any?, ack: JSONObject) = core(app).onAccountRegisterAck(reqId, ack)

    private fun core(app: Context): ChatStartCore =
        core ?: synchronized(this) {
            core ?: ChatStartCore(AndroidPort(app.applicationContext), generation::get).also { core = it }
        }

    private class AndroidPort(private val context: Context) : ChatStartPort {
        override fun runOffMain(task: () -> Unit) {
            executor.execute { task() }
        }

        override fun postMain(task: () -> Unit) {
            mainHandler.post { task() }
        }

        override fun storedEoa(): String =
            runCatching { BeamioChatPgpStore.load(context) }.getOrNull()?.eoa.orEmpty()

        override fun startFromStore(reason: String): Boolean =
            runCatching { BeamioConetChatModule.startFromStore(context, reason) }
                .onFailure { Log.w(TAG, "startFromStore($reason) failed ${it.javaClass.simpleName}") }
                .getOrDefault(false)

        override fun noteStoredEoaLegal(legal: Boolean) {
            NativeMnemonicAcceptance.storedEoaLegal = legal
        }

        override fun noteMnemonicAccepted() {
            NativeMnemonicAcceptance.accepted = true
        }

        /**
         * Replays the saved bindPushIdentity after a successful start. It goes through the same gate: a replay that is still
         * refused keeps the payload for the next successful start.
         */
        override fun replayPendingPushBind() {
            val json = PendingPushIdentity.peek() ?: return
            if (ShellNoKeyGate.answer("bindPushIdentity") != null) return
            PendingPushIdentity.clear()
            postMain { CashTreesPushRegistration.bindIdentityFromJson(context, json) }
        }
    }
}
