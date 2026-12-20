package com.beamio.app

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Shell-answered call state for the unlocked in-call page (iOS [BeamioInCallScreenModel]).
 *
 * Only calls the native glass answered are tracked here. PWA-dialed calls keep
 * the WebView call UI. Minimize finishes [InCallActivity] while [live] stays true
 * so the green return pill / ongoing notification can bring the screen back.
 */
object InCallScreenModel {
    private val liveFlag = AtomicBoolean(false)
    private val presentedFlag = AtomicBoolean(false)
    private val mutedFlag = AtomicBoolean(false)
    private val speakerFlag = AtomicBoolean(false)
    /** False while an outgoing call is still ringing (dialer, before Accept). */
    private val connectedFlag = AtomicBoolean(true)
    /** vc202 E: incoming answer accepted, Call active not yet. Shown with the existing connecting line. */
    private val incomingConnectingFlag = AtomicBoolean(false)
    private val state = AtomicReference(State())

    data class State(
        val callId: String = "",
        val sessionId: String = "",
        /** Verified @BeamioTag; empty when lookup has not produced one. */
        val tag: String = "",
        val address: String = "",
        val answeredAtMs: Long = 0L,
    )

    fun isLive(): Boolean = liveFlag.get()

    fun isPresented(): Boolean = presentedFlag.get()

    fun isMuted(): Boolean = mutedFlag.get()

    fun isSpeakerOn(): Boolean = speakerFlag.get()

    fun isConnected(): Boolean = connectedFlag.get()

    fun isIncomingConnecting(): Boolean = incomingConnectingFlag.get()

    /**
     * vc202 E: the callee tapped Answer. The in-call window opens at once in the connecting state, before Call active.
     * Reuses the live state and the existing connecting line. Returns true when the state changed.
     */
    fun beginIncomingConnecting(callId: String, sessionId: String, address: String, tag: String = ""): Boolean {
        if (callId.isBlank() && sessionId.isBlank()) return false
        if (matches(callId, sessionId)) {
            // Already on the page (a fast answer or a promote race): merge the verified peer and tag only.
            // The timer and the connection state are not touched.
            updateVerifiedIdentity(callId, sessionId, tag, address)
            return false
        }
        begin(callId, sessionId, tag, address)
        connectedFlag.set(false)
        incomingConnectingFlag.set(true)
        return true
    }

    /**
     * Dialer wake receipt: RINGING once the callee's device sends
     * `voice_call_ringing_v1`, RESTRICTED after 8 s without one (the call keeps
     * ringing). Five rings without one end the call: [showUnreachable].
     */
    enum class PeerWake { WAITING, RINGING, RESTRICTED }

    private val peerWake = AtomicReference(PeerWake.WAITING)

    fun peerWake(): PeerWake = peerWake.get()

    /** Only for the dial on screen, and only before Accept. A late receipt still wins over the 8 s notice. */
    fun notePeerWake(callId: String, wake: PeerWake) {
        if (connectedFlag.get() || callId.isBlank() || state.get().callId != callId) return
        if (wake == PeerWake.RESTRICTED) {
            peerWake.compareAndSet(PeerWake.WAITING, PeerWake.RESTRICTED)
        } else {
            peerWake.set(wake)
        }
    }

    /**
     * Dialer inside the native shell: show the call screen as soon as the call
     * is placed ("Calling…"); [markConnected] starts the timer on Accept.
     */
    fun beginOutgoing(callId: String, sessionId: String, address: String) {
        val previous = state.get()
        val sameLiveCall = liveFlag.get() && callId.isNotBlank() && previous.callId == callId
        // Keep the tag a prepared screen already looked up for this peer.
        val preparedTag = if (
            liveFlag.get() && previous.callId.isBlank() &&
            previous.address.equals(address.trim(), ignoreCase = true)
        ) previous.tag else ""
        preparedId.set("")
        begin(callId, sessionId, tag = preparedTag, address = address, presentImmediately = true)
        // vc202 E: an outgoing dial is never the incoming connecting state, also for the same call id.
        incomingConnectingFlag.set(false)
        if (!sameLiveCall) {
            connectedFlag.set(false)
            peerWake.set(PeerWake.WAITING)
            BeamioCallTonePlayer.resetForNewDial()
        }
    }

    /** The PWA's `prepareSystemCall` id while the screen waits for `startSystemCall`. */
    private val preparedId = AtomicReference("")

    /** The PWA could not place the prepared dial; shown in place of the status. */
    private val prepareError = AtomicReference("")

    fun prepareError(): String = prepareError.get()

    /** The media link dropped mid-call and the shell is reopening it. */
    private val reconnectingFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Set for a moment before the screen closes on a lost connection. */
    private val connectionLostFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The callee is in another call: shown while the busy tone plays. */
    private val busyFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    fun isReconnecting(): Boolean = reconnectingFlag.get()
    fun isConnectionLost(): Boolean = connectionLostFlag.get()
    fun isBusy(): Boolean = busyFlag.get()

    /** No ringing receipt after five rings: shown until the screen closes. */
    private val unreachableFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    fun isUnreachable(): Boolean = unreachableFlag.get()

    /** Main thread. Only for the dial on screen, before it connects. */
    fun showUnreachable(callId: String) {
        val snapshot = state.get()
        if (!liveFlag.get() || isConnected()) return
        if (callId.isNotBlank() && snapshot.callId.isNotBlank() && snapshot.callId != callId) return
        unreachableFlag.set(true)
        InCallActivity.refreshStateIfShowing()
    }

    /** Main thread. Only for the dial on screen, before it connects. */
    fun showBusy(callId: String) {
        val snapshot = state.get()
        if (!liveFlag.get() || isConnected()) return
        if (callId.isNotBlank() && snapshot.callId.isNotBlank() && snapshot.callId != callId) return
        busyFlag.set(true)
        InCallActivity.refreshStateIfShowing()
    }

    fun setReconnecting(on: Boolean) {
        if (on && !liveFlag.get()) return
        reconnectingFlag.set(on)
    }

    /**
     * No peer frames and no accepted uplink for the limit: say why on the call
     * screen, then end the call the same way as End (hang-up signal, Telecom
     * disconnect, screen close).
     */
    fun connectionLost(context: android.content.Context, callId: String, sessionId: String) {
        android.util.Log.w("BeamioInCall", "connection lost callId=${callId.take(12)}")
        reconnectingFlag.set(false)
        val app = context.applicationContext
        val snapshot = state.get()
        val endCallId = if (liveFlag.get() && snapshot.callId.isNotBlank()) snapshot.callId else callId
        val endSessionId = if (liveFlag.get() && snapshot.sessionId.isNotBlank()) snapshot.sessionId else sessionId
        if (liveFlag.get()) {
            connectionLostFlag.set(true)
            InCallActivity.refreshStateIfShowing()
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            BeamioTelecomService.end(app, endCallId, endSessionId)
            InCallActivity.finishIfMatching(endCallId, endSessionId)
        }, 2_000L)
    }
    private val cancelledPrepareIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    /**
     * Dial pressed: show "Calling…" at once while the PWA still builds the
     * offer. [beginOutgoing] later fills in the real call ids.
     */
    fun beginPrepared(prepareId: String, address: String) {
        begin(callId = "", sessionId = "", tag = "", address = address, presentImmediately = true)
        // begin() keeps old ids when the new ones are blank; a prepared screen has none.
        state.set(state.get().copy(callId = "", sessionId = ""))
        connectedFlag.set(false)
        // vc202 E: a prepared dial is never the incoming connecting state.
        incomingConnectingFlag.set(false)
        peerWake.set(PeerWake.WAITING)
        prepareError.set("")
        BeamioCallTonePlayer.resetForNewDial()
        preparedId.set(prepareId.trim())
        android.util.Log.i("BeamioInCall", "prepared outgoing screen")
    }

    /** True while the screen is shown for a dial that has no call ids yet. */
    fun isPrepared(): Boolean {
        if (!liveFlag.get()) return false
        val current = state.get()
        return current.callId.isBlank() && current.sessionId.isBlank()
    }

    /**
     * The verified tag a prepared dial screen already holds for [address]. Empty unless that screen is still the
     * prepared one and its peer matches (ignoring case). Read before the dial clears the screen.
     */
    fun preparedTagFor(address: String): String {
        val want = address.trim()
        if (want.isEmpty() || !isPrepared()) return ""
        val current = state.get()
        if (!current.address.equals(want, ignoreCase = true)) return ""
        return current.tag
    }

    /**
     * End a prepared screen. [prepareId] blank means "whatever is prepared".
     * Returns true when a prepared screen was closed.
     */
    fun cancelPrepared(prepareId: String = ""): Boolean {
        val want = prepareId.trim()
        val current = preparedId.get()
        if (!isPrepared()) return false
        if (want.isNotEmpty() && current.isNotEmpty() && want != current) return false
        val id = want.ifEmpty { current }
        if (id.isNotEmpty()) {
            cancelledPrepareIds.add(id)
            synchronized(cancelledPrepareIds) {
                while (cancelledPrepareIds.size > 20) cancelledPrepareIds.remove(cancelledPrepareIds.first())
            }
        }
        preparedId.set("")
        end()
        return true
    }

    /**
     * The PWA could not place the prepared dial. Keep the screen up with the
     * reason; End (or a short timeout) closes it. Returns false when no
     * matching prepared screen is showing.
     */
    fun failPrepared(prepareId: String, message: String): Boolean {
        val want = prepareId.trim()
        val current = preparedId.get()
        if (!isPrepared()) return false
        if (want.isNotEmpty() && current.isNotEmpty() && want != current) return false
        val id = want.ifEmpty { current }
        if (id.isNotEmpty()) cancelledPrepareIds.add(id)
        prepareError.set(message.trim())
        android.util.Log.i("BeamioInCall", "prepared dial failed; reason shown on call screen")
        return true
    }
    /** The user hung up while this dial was still being prepared. */
    fun wasPrepareCancelled(prepareId: String): Boolean =
        prepareId.isNotBlank() && cancelledPrepareIds.contains(prepareId.trim())

    /**
     * Dialer: the callee accepted. Returns true when this changed the state.
     *
     * The incoming screen may be registered under the session id, so the two ids are matched as a pair. When [callId]
     * differs from the registered call id, [sessionId] must be non-blank and equal to the registered session id. A call
     * that passes only [callId] behaves as before.
     */
    fun markConnected(callId: String, sessionId: String = ""): Boolean {
        if (!liveFlag.get() || connectedFlag.get()) return false
        val current = state.get()
        if (callId.isNotBlank() && current.callId.isNotBlank() && callId != current.callId) {
            val want = sessionId.trim()
            if (want.isEmpty() || want != current.sessionId.trim()) return false
        }
        connectedFlag.set(true)
        incomingConnectingFlag.set(false)
        BeamioCallTonePlayer.stopRingback("connected")
        state.set(current.copy(answeredAtMs = System.currentTimeMillis()))
        android.util.Log.i("BeamioInCall", "outgoing connected callId=${current.callId.take(12)}")
        return true
    }

    fun snapshot(): State = state.get()

    fun matches(callId: String, sessionId: String): Boolean {
        if (!liveFlag.get()) return false
        val current = state.get()
        val keys = listOf(callId, sessionId).map { it.trim() }.filter { it.isNotEmpty() }
        if (keys.isEmpty()) return true
        val liveKeys = listOf(current.callId, current.sessionId).map { it.trim() }.filter { it.isNotEmpty() }
        return keys.any { liveKeys.contains(it) }
    }

    /**
     * The exact-pair check for identity writes. Stricter than [matches]: when both session ids are known and differ,
     * the write is refused; when the call ids differ, the session ids must be non-blank and equal (as markConnected).
     * [matches] stays as it is for the other callers.
     */
    fun identityPairMatches(callId: String, sessionId: String): Boolean {
        if (!liveFlag.get()) return false
        val current = state.get()
        val wantCall = callId.trim()
        val wantSess = sessionId.trim()
        val liveCall = current.callId.trim()
        val liveSess = current.sessionId.trim()
        // No ids on the write: only a prepared dial screen (which has no ids of its own) takes it.
        if (wantCall.isEmpty() && wantSess.isEmpty()) return isPrepared()
        if (wantSess.isNotEmpty() && liveSess.isNotEmpty() && wantSess != liveSess) return false
        if (wantCall.isNotEmpty() && liveCall.isNotEmpty() && wantCall != liveCall) {
            return wantSess.isNotEmpty() && wantSess == liveSess
        }
        return (wantCall.isNotEmpty() && wantCall == liveCall) || (wantSess.isNotEmpty() && wantSess == liveSess)
    }

    fun begin(
        callId: String,
        sessionId: String,
        tag: String,
        address: String,
        presentImmediately: Boolean = true,
    ) {
        val previous = state.get()
        val sameLiveCall = liveFlag.get() &&
            callId.isNotBlank() &&
            previous.callId == callId
        val normalizedTag = tag.trim().let { raw ->
            when {
                raw.isBlank() -> ""
                raw.startsWith("@") -> raw
                else -> "@$raw"
            }
        }
        val next = State(
            callId = callId.ifBlank { previous.callId },
            sessionId = sessionId.ifBlank { previous.sessionId },
            tag = when {
                normalizedTag.isNotEmpty() -> normalizedTag
                sameLiveCall -> previous.tag
                else -> ""
            },
            address = when {
                address.isNotBlank() -> address.trim()
                sameLiveCall -> previous.address
                else -> ""
            },
            answeredAtMs = if (sameLiveCall && previous.answeredAtMs > 0L) {
                previous.answeredAtMs
            } else {
                System.currentTimeMillis()
            },
        )
        state.set(next)
        if (!sameLiveCall) {
            connectedFlag.set(true)
            incomingConnectingFlag.set(false)
            reconnectingFlag.set(false)
            connectionLostFlag.set(false)
            busyFlag.set(false)
            unreachableFlag.set(false)
            mutedFlag.set(false)
            speakerFlag.set(false)
            BeamioNativeVoiceChannel.setCaptureMuted(false)
        }
        liveFlag.set(true)
        if (presentImmediately) {
            presentedFlag.set(true)
        }
        android.util.Log.i(
            "BeamioInCall",
            "begin callId=${next.callId.take(12)} tag=${if (next.tag.isBlank()) "none" else "set"} " +
                "same=${if (sameLiveCall) "yes" else "no"}",
        )
    }

    /**
     * Apply a later verified `@BeamioTag` (and optional wallet) onto the live
     * InCall session without resetting the elapsed timer. Used when Answer
     * races ahead of BeamioTag lookup (iOS identity refresh parity).
     */
    fun updateVerifiedIdentity(
        callId: String,
        sessionId: String,
        tag: String,
        address: String = "",
    ): Boolean {
        if (!identityPairMatches(callId, sessionId)) return false
        // A write with no ids is for the prepared dial screen; its peer must be that screen's peer.
        if (callId.trim().isEmpty() && sessionId.trim().isEmpty() && address.isNotBlank() &&
            !state.get().address.equals(address.trim(), ignoreCase = true)
        ) return false
        val normalizedTag = tag.trim().let { raw ->
            when {
                raw.isBlank() -> ""
                raw.startsWith("@") -> raw
                else -> "@$raw"
            }
        }
        val nextAddress = address.trim()
        while (true) {
            val previous = state.get()
            if (!liveFlag.get()) return false
            val next = previous.copy(
                tag = when {
                    normalizedTag.isNotEmpty() -> normalizedTag
                    else -> previous.tag
                },
                address = when {
                    nextAddress.isNotBlank() -> nextAddress
                    else -> previous.address
                },
            )
            if (next.tag == previous.tag && next.address == previous.address) {
                return false
            }
            if (state.compareAndSet(previous, next)) {
                android.util.Log.i(
                    "BeamioInCall",
                    "updateVerifiedIdentity callId=${next.callId.take(12)} " +
                        "tag=${if (next.tag.isBlank()) "none" else "set"}",
                )
                return true
            }
        }
    }

    fun end(callId: String = "") {
        val current = state.get()
        if (!liveFlag.get()) return
        if (callId.isNotBlank() && current.callId.isNotBlank() && callId != current.callId) return
        if (speakerFlag.get()) {
            // Speaker route is owned by InCallActivity; clear flag only.
            speakerFlag.set(false)
        }
        liveFlag.set(false)
        // Hang-up during the busy tone: stop it with the screen.
        BeamioCallTonePlayer.stopBusy("screen closed")
        presentedFlag.set(false)
        connectedFlag.set(true)
        incomingConnectingFlag.set(false)
        prepareError.set("")
        reconnectingFlag.set(false)
        connectionLostFlag.set(false)
        busyFlag.set(false)
        unreachableFlag.set(false)
        BeamioCallTonePlayer.stopRingback("ended")
        BeamioCallTonePlayer.resetForNewDial()
        mutedFlag.set(false)
        BeamioNativeVoiceChannel.setCaptureMuted(false)
        state.set(State())
        android.util.Log.i("BeamioInCall", "end callId=${callId.take(12)}")
    }

    fun presentIfLive() {
        if (!liveFlag.get() || presentedFlag.get()) return
        presentedFlag.set(true)
        android.util.Log.i("BeamioInCall", "present on activation callId=${state.get().callId.take(12)}")
    }

    fun minimize() {
        presentedFlag.set(false)
    }

    fun syncMuted(value: Boolean) {
        mutedFlag.set(value)
        BeamioNativeVoiceChannel.setCaptureMuted(value)
    }

    fun toggleMute(): Boolean {
        val next = !mutedFlag.get()
        mutedFlag.set(next)
        BeamioNativeVoiceChannel.setCaptureMuted(next)
        return next
    }

    fun toggleSpeaker(): Boolean {
        val next = !speakerFlag.get()
        speakerFlag.set(next)
        return next
    }

    fun setSpeakerOn(value: Boolean) {
        speakerFlag.set(value)
    }

    /** Title line: prefer @BeamioTag, then short address, then product fallback. */
    fun titleLine(fallback: String = "Beamio call"): String {
        val current = state.get()
        if (current.tag.isNotBlank()) return current.tag
        if (current.address.isNotBlank()) {
            return BeamioVoiceOfferIdentity.shortAddress(current.address)
                .ifBlank { current.address }
        }
        return fallback
    }
}
