package com.beamio.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import network.conet.chat.BeamioConetChatModule
import network.conet.chat.BeamioEntryPool
import network.conet.chat.BeamioGuardianNodeWatch
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Call layer side of the native chat module's mailbox listen.
 *
 * - While a call rings, dials or is up, the page's background `pause` is
 *   deferred, so the listen stays connected (other senders' messages and the
 *   peer's call control keep arriving).
 * - A call push wakes the listen from the stored identity without waiting for
 *   the page ([wakeForCallPush] → `BeamioConetChatModule.wake`).
 * - The module recognises a peer's `voice_end_v1` / `voice_call_timeout_v1`
 *   Chat message and hands it here; the matching call ends natively (same rule
 *   as iOS). The page still records it from the same message.
 */
object BeamioNativeChatHooks {
    private const val TAG = "BeamioVoiceCall"
    private val installed = AtomicBoolean(false)

    fun install(context: Context) {
        com.beamio.app.net.LegacyBeamioHostGuard.install()
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext
        BeamioConetChatModule.keepListenWhile = { BeamioTelecomService.isCallInProgress() }
        // G1 (contract): the SDK asks this shell whether another call is busy, through the same busy function as the dial reject and the live event.
        BeamioBusyProviderBinding.install()
        // Warm entries stay ready while a call rings, dials or is up.
        BeamioEntryPool.attach(app)
        BeamioEntryPool.holdWhile = { BeamioTelecomService.isCallInProgress() }
        BeamioConetChatModule.callControlObserver = { type, callId, sessionId, from ->
            onPeerCallControl(app, type, callId, sessionId, from)
        }
        BeamioConetChatModule.nativeObserver = { payload ->
            logStatus(payload)
            VoiceV4ColdOffer.observe(app, payload, (app as BeamioGuardApplication).voiceV4Admission)
            // v3: the callee's accept / decline reaches the dialer as a chat message.
            BeamioNativeVoiceSignaling.observeChatEvent(app, payload)
            // Protocol 2/3 (shell A): a native account create that succeeded starts the SDK account init once per reqId.
            ChatStartTrigger.onNativeEvent(app, payload)
        }
        // A caller key verdict that is not a pass closes this call's incoming window silently.
        // No decline is sent and the SDK is not changed.
        val verdictPorts = shellVerdictPorts(app)
        BeamioConetChatModule.callKeyVerdictObserver = { callId, sessionId, _, verdict ->
            onCallKeyVerdict(verdictPorts, callId, sessionId, verdict)
        }
        trackAppForeground(app)
    }

    /** What the key verdict decision reads and does. Every pair is (callId, sessionId). */
    internal class KeyVerdictPorts(
        val coldTapped: (String, String) -> Boolean,
        val handedToHost: (String, String) -> Boolean,
        val hostHoldsIncoming: (String, String) -> Boolean,
        val hostAnswerRegistered: (String, String) -> Boolean,
        val submitGate: AnswerSubmitGate,
        val coldSlot: (String, String, String) -> Unit,
        val endQuietly: (String, String) -> Unit,
        val endRefused: (String, String) -> Unit,
        val dismissWindow: (String, String) -> Boolean,
    )

    private fun shellVerdictPorts(app: Context) = KeyVerdictPorts(
        coldTapped = { c, s -> VoiceV4ColdOffer.isAnsweredHeld(c, s) },
        handedToHost = { c, s -> VoiceV4ColdOffer.handedToHost(c, s) },
        hostHoldsIncoming = { c, s -> MainActivity.holdsIncomingVoiceV4(c, s) },
        hostAnswerRegistered = { c, s -> MainActivity.answerRegisteredVoiceV4(c, s) },
        submitGate = BeamioTelecomService.answerSubmitGate,
        coldSlot = { c, s, v -> VoiceV4ColdOffer.onKeyVerdict(c, s, v) },
        endQuietly = { c, s -> MainActivity.endHandedUnanswered(app, c, s) },
        endRefused = { c, s -> MainActivity.endHandedRefused(app, c, s) },
        dismissWindow = { c, s -> BeamioTelecomService.dismissIncomingLocal(app, c, s) },
    )

    /** Answer was tapped for this exact call: on the cold slot, at the submit gate, or registered with the host. */
    private fun isAnswered(ports: KeyVerdictPorts, callId: String, sessionId: String): Boolean {
        val phase = ports.submitGate.phase(AnswerSubmitGate.keyOf(callId, sessionId))
        return ports.coldTapped(callId, sessionId) || ports.hostAnswerRegistered(callId, sessionId) ||
            phase == AnswerSubmitGate.Phase.SUBMITTING || phase == AnswerSubmitGate.Phase.SUBMITTED
    }

    /**
     * RULING-H46 R1, one rule for every way a call reached its holder: does the host session hold this incoming call (or
     * did the cold slot hand it over), was Answer tapped, and what is the verdict. A tapped call keeps its connection while
     * the re-check runs; a definite mismatch ends it once; an untapped one is cleared quietly. No frame is sent.
     */
    internal fun onCallKeyVerdict(ports: KeyVerdictPorts, callId: String, sessionId: String, verdict: String) {
        // Read before the cold slot acts on the verdict: a refused tap is taken out of it.
        val coldTapped = ports.coldTapped(callId, sessionId)
        val held = ports.hostHoldsIncoming(callId, sessionId) || ports.handedToHost(callId, sessionId)
        val answered = isAnswered(ports, callId, sessionId)
        ports.coldSlot(callId, sessionId, verdict)
        closeIncomingOnKeyVerdict(callId, sessionId, verdict) { c, s ->
            when {
                held -> {
                    when (IncomingVerdictAction.forHandedCall(verdict, answered)) {
                        IncomingVerdictAction.Action.KEEP_CONNECTION -> Unit
                        IncomingVerdictAction.Action.EXPLICIT_END -> ports.endRefused(c, s)
                        IncomingVerdictAction.Action.QUIET_END -> ports.endQuietly(c, s)
                    }
                    true
                }
                // A held tap on the cold slot is decided by the slot (PLAN-H46 M1); no connection is touched here.
                coldTapped -> false
                else -> ports.dismissWindow(c, s)
            }
        }
    }

    /**
     * A non-pass verdict can be on record before the host holds the call (the page reports it afterwards). Such a call
     * never rings, so it is ended quietly instead of holding the busy slot to its deadline. An answered call is left alone.
     * The verdict is not handed to the cold slot again. True when the call was ended.
     */
    internal fun endUnringable(ports: KeyVerdictPorts, callId: String, sessionId: String): Boolean {
        if (!ports.hostHoldsIncoming(callId, sessionId) || isAnswered(ports, callId, sessionId)) return false
        ports.endQuietly(callId, sessionId)
        return true
    }

    /** [endUnringable] with the shell's own ports. */
    internal fun endUnringable(app: Context, callId: String, sessionId: String): Boolean =
        endUnringable(shellVerdictPorts(app), callId, sessionId)

    /**
     * Only `deny_mismatch` and `unconfirmed` close the window. Every pass verdict leaves it open.
     * [dismiss] is the shell's local dismiss, which matches only the same callId and sessionId registration.
     * Returns what [dismiss] returned for a non-pass verdict, false otherwise.
     */
    internal fun closeIncomingOnKeyVerdict(
        callId: String,
        sessionId: String,
        verdict: String,
        dismiss: (String, String) -> Boolean,
    ): Boolean {
        if (verdict != "deny_mismatch" && verdict != "unconfirmed") return false
        return dismiss(callId, sessionId)
    }

    /** Activities of this app that are started (visible). Main thread. */
    private var startedActivities = 0

    /**
     * The app does not run in the background: tell the chat module when the
     * app goes to the background (no activity visible) and comes back. The
     * module pauses the mailbox listen in the background unless a call rings,
     * dials or is up, and reconnects at once in the foreground.
     */
    private fun trackAppForeground(app: Context) {
        val application = app as? android.app.Application ?: return
        application.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                startedActivities += 1
                if (startedActivities == 1) {
                    BeamioConetChatModule.appForeground(app, activity.javaClass.simpleName)
                    // Protocol 2/3: the cold start once per process, then one foreground retry; off this thread.
                    ChatStartTrigger.onForeground(app)
                }
            }

            override fun onActivityStopped(activity: android.app.Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                // A rotation stops and starts the activity: the module waits
                // before pausing, and the start cancels it.
                if (startedActivities == 0) BeamioConetChatModule.appBackground(activity.javaClass.simpleName)
            }

            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
            override fun onActivityResumed(activity: android.app.Activity) = Unit
            override fun onActivityPaused(activity: android.app.Activity) = Unit
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
            override fun onActivityDestroyed(activity: android.app.Activity) = Unit
        })
        // Installed by a call push with no activity on screen: the app is in the background.
        ringHandler.postDelayed({
            if (startedActivities == 0) BeamioConetChatModule.appBackground("launchedInBackground")
        }, 2_000L)
    }

    /** FCM call wake: open the mailbox listen now, page or not. */
    fun wakeForCallPush(context: Context) {
        install(context)
        // Warm entries from the cached node table now; the chain check runs alongside.
        BeamioEntryPool.hold("incomingCall")
        BeamioEntryPool.warmNow()
        BeamioGuardianNodeWatch.kick(context)
        val started = BeamioConetChatModule.wake(context.applicationContext, "incomingCall")
        Log.i(TAG, "chat listen for call push started=$started")
    }

    private val ringHandler = Handler(Looper.getMainLooper())
    private var ringCatchUp: Runnable? = null
    /** Times after the ring starts at which the listen is reopened; then every [RING_CATCH_UP_REPEAT_MS]. */
    private val RING_CATCH_UP_AT_MS = longArrayOf(5_000L, 10_000L, 16_000L, 24_000L, 35_000L, 50_000L)
    private const val RING_CATCH_UP_REPEAT_MS = 30_000L

    /**
     * An incoming call started ringing. The caller's cancel is a chat message to
     * our mailbox, and the mailbox keeps it until we ACK it and sends it again on
     * every new listen. A cancel that missed the current listen (stored while the
     * listen was being set up after a push wake, or written to a dead listen of a
     * killed process) would otherwise wait for the next reconnect, and the call
     * would ring to the full ring time. So reopen the listen now and then until
     * this call stops ringing.
     */
    fun startIncomingRingCatchUp(context: Context, callId: String, sessionId: String) {
        install(context)
        ringHandler.post {
            ringCatchUp?.let { ringHandler.removeCallbacks(it) }
            var step = 0
            lateinit var tick: Runnable
            tick = Runnable {
                if (ringCatchUp !== tick) return@Runnable
                if (!BeamioTelecomService.isIncomingRinging(callId, sessionId)) {
                    ringCatchUp = null
                    return@Runnable
                }
                val refreshed = BeamioConetChatModule.refreshListen("incomingRing")
                Log.i(TAG, "ring catch-up step=$step listenRefreshed=$refreshed")
                step += 1
                val next = if (step < RING_CATCH_UP_AT_MS.size) {
                    RING_CATCH_UP_AT_MS[step] - RING_CATCH_UP_AT_MS[step - 1]
                } else {
                    RING_CATCH_UP_REPEAT_MS
                }
                ringHandler.postDelayed(tick, next)
            }
            ringCatchUp = tick
            ringHandler.postDelayed(tick, RING_CATCH_UP_AT_MS[0])
        }
    }

    /** When the mailbox listen last reported "listening" (it replays stored messages on attach). */
    @Volatile
    var listenAttachedAt: Long = 0L
        private set

    /**
     * Make the mailbox send its stored messages again now: reopen a connected
     * listen, or start one. Used when a call push may be stale.
     */
    fun pullMailboxNow(context: Context, reason: String) {
        install(context)
        val refreshed = BeamioConetChatModule.refreshListen(reason)
        val started = if (refreshed) false else BeamioConetChatModule.wake(context.applicationContext, reason)
        Log.i(TAG, "mailbox pull for $reason refreshed=$refreshed started=$started")
    }

    private fun logStatus(payload: JSONObject) {
        val event = payload.optJSONObject("event") ?: return
        if (event.optString("type") != "event:status") return
        val st = event.optJSONObject("payload")
        if (st?.optString("status") == "listening") listenAttachedAt = System.currentTimeMillis()
        Log.i(TAG, "chat status ${st?.optString("status")} ${st?.optString("detail").orEmpty()}")
    }

    /**
     * A control frame the SDK has verified (envelope signer, pre-connect guard, call-control gate) before it
     * reaches this observer. Only the `voice_end_v1` of this call's other party ends the call (before answer: the
     * pre-connect cancel; after answer: the relay-loss end, from either side). Anything else is dropped (fail closed).
     */
    private fun onPeerCallControl(app: Context, type: String, callId: String, sessionId: String, from: String) {
        val peer = peerOf(callId, sessionId)
        val live = BeamioTelecomService.isLiveCall(callId, sessionId)
        val answered = BeamioTelecomService.isIncomingAnsweredAny(callId, sessionId)
        when (VoicePeerEndMatch.observerDecision(type, peer, from, live, answered)) {
            VoicePeerEndMatch.Observer.HANDOVER -> {
                Log.i(TAG, "chat end signal type=$type callId=${callId.take(12)}")
                BeamioNativeVoiceSignaling.peerDidEnd(app, callId, sessionId)
            }
            VoicePeerEndMatch.Observer.SETTLE_BEFORE_RING -> {
                // A late call push may still be waiting to ring this call: settle it,
                // so the ring never starts. A call already over keeps its record.
                BeamioTelecomService.notePeerEndedBeforeRing(app, callId, sessionId)
                Log.i(TAG, "chat end for no live call; settled before ring")
            }
            VoicePeerEndMatch.Observer.DROP -> Log.i(TAG, "peer control dropped type=$type")
        }
    }

    /**
     * The other party of this exact call from a verified offer: the caller for an incoming call (the cached offer,
     * the cold offer held for the call, or the incoming call the voice host holds), the callee for an outgoing call
     * the voice host holds. Empty when none of them names it (the end is dropped).
     */
    private fun peerOf(callId: String, sessionId: String): String {
        BeamioNativeVoiceSignaling.cachedOffer(callId, sessionId)?.callerEoa?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        VoiceV4ColdOffer.peerFor(callId, sessionId)?.let { return it }
        MainActivity.peerForVoiceV4(callId, sessionId)?.let { return it }
        Log.i(TAG, "peer end: peer not known from a verified offer callId=${callId.take(12)}")
        return ""
    }
}
