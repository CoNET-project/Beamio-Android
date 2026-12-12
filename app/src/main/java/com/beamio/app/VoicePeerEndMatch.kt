package com.beamio.app

/**
 * Decides which call a verified peer end may end, and whether an end push may hold a ring back.
 * Pure: the shell reads its call state and asks these questions. A frame names a call by both identifiers
 * (callId and sessionId together); a call is the same call only when both match.
 */
internal object VoicePeerEndMatch {
    /** What the shell does with one verified control frame from the SDK. */
    enum class Observer { DROP, SETTLE_BEFORE_RING, HANDOVER }

    /** The call a frame names, as (callId, sessionId); null unless both identifiers are present. */
    fun pairOf(callId: String?, sessionId: String?): Pair<String, String>? {
        val c = callId?.trim().orEmpty()
        val s = sessionId?.trim().orEmpty()
        return if (c.isEmpty() || s.isEmpty()) null else c to s
    }

    /**
     * The call a peer end may end: the frame's own call, and only when this device holds it
     * (on screen, the active call, or a registered ringing call with both identifiers equal).
     * Null means no call here is named: the current call is left alone.
     */
    fun endTarget(
        frame: Pair<String, String>?,
        screen: Pair<String, String>?,
        cur: Pair<String, String>?,
        registered: Boolean,
    ): Pair<String, String>? {
        if (frame == null) return null
        return if (registered || screen == frame || cur == frame) frame else null
    }

    /**
     * The identifiers the end is applied with: the on-screen pair when the screen shows the same sessionId
     * as the target (the screen then names the call the Telecom and page closes match), else the target.
     */
    fun endPair(target: Pair<String, String>, screen: Pair<String, String>?): Pair<String, String> =
        if (screen != null && screen.second == target.second) screen else target

    /**
     * The other party of a call, from its verified offer (`from` is the caller, `to` the callee) and this
     * device's account. A caller's counterpart is the offer's `to`; a callee's is its `from`. Null when this
     * device is neither party, so an unknown role fails closed.
     */
    fun counterpart(local: String, from: String, to: String): String? {
        val me = local.trim().lowercase()
        val f = from.trim().lowercase()
        val t = to.trim().lowercase()
        if (me.isEmpty()) return null
        val peer = when (me) {
            f -> t
            t -> f
            else -> return null
        }
        return peer.takeIf { it.isNotEmpty() && it != me }
    }

    /**
     * Whether a verified control frame from the SDK may act on the call.
     * Only the voice_end_v1 from this call's other party counts. The peer must be known from a verified offer
     * (fail closed, before and after ringing) and the signer must be that peer. An answered call is ended by the
     * peer's end too: the relay handle was lost on the other side (connection-loss end after answer). The frame's
     * `to` and time window are checked by the SDK admission before this point; the peer comparison here is the
     * signer check. A call that is not live is settled as ended so its late ring never starts.
     */
    fun observerDecision(
        type: String,
        peer: String,
        signer: String,
        live: Boolean,
        answered: Boolean,
    ): Observer {
        if (type != "voice_end_v1") return Observer.DROP
        val known = peer.trim().lowercase()
        if (known.isEmpty() || known != signer.trim().lowercase()) return Observer.DROP
        if (!live) return Observer.SETTLE_BEFORE_RING
        return Observer.HANDOVER
    }

    /** An end push holds a ring back only while the call has not been answered. */
    fun endPushHolds(recorded: Boolean, answered: Boolean): Boolean = recorded && !answered
}
