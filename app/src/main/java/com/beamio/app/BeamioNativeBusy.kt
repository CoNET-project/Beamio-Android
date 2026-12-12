package com.beamio.app

/**
 * The Android shell's one busy function. The incoming call reject (the second offer), the dial reject (C1), the page's live
 * event (C3) and the SDK's busy provider (G1) all read it, so they give the same answer.
 *
 * A call is busy when a call other than the excluded one (the caller's own callId and sessionId, and every alias of that
 * call) is:
 * - a Telecom connection that is dialing, active or holding;
 * - an incoming Telecom connection that is ringing while its window shows (an orphan RINGING without a window does not
 *   count, D3, see [BeamioOrphanRingPolicy]);
 * - an incoming window on screen that still rings (E1-1; a residual window past the ring window stops counting);
 * - the native voice call ([BeamioNativeVoiceSignaling.currentActiveCall]);
 * - the in-call screen, once it is live and not only prepared ([InCallScreenModel]);
 * - the single V4 call of the trusted WebView ([VoiceV4HostSession]).
 *
 * Leftover claim keys alone never count. The provider is called on the SDK's background thread. It reads concurrent or
 * atomic state only and never waits for the main thread.
 */
internal object BeamioNativeBusy {
    /**
     * One call the device holds: its ids, whether it counts as busy, and every alias that names the same call
     * ([identityKeys], E1-2). The occupant is the excluded call when any of its ids or aliases is excluded.
     */
    data class Occupant(
        val callId: String,
        val sessionId: String,
        val counts: Boolean,
        val identityKeys: Set<String> = emptySet(),
    )

    /** Where the occupants come from. Tests replace it; the shell keeps the production reader. */
    @Volatile
    var occupantSource: () -> List<Occupant> = ::productionOccupants

    /** The rule with a two-id exclusion. Used by the SDK provider (G1). */
    fun busy(occupants: List<Occupant>, excludingCallId: String, excludingSessionId: String): Boolean =
        busyExcluding(occupants, listOf(excludingCallId, excludingSessionId))

    /**
     * The rule: busy when a counted occupant is not the excluded call. With nothing excluded, every counted occupant is busy.
     * [excluding] holds every id and alias of the call that is asking (E1-2).
     */
    fun busyExcluding(occupants: List<Occupant>, excluding: Collection<String>): Boolean {
        val excluded = idSet(excluding)
        return occupants.any { occupant ->
            occupant.counts && idSet(listOf(occupant.callId, occupant.sessionId) + occupant.identityKeys)
                .none { id -> id in excluded }
        }
    }

    /**
     * E1-1: a shown incoming window is busy while it still rings or a Telecom connection holds it. Once it stops ringing
     * with no connection (the ring window ended), it no longer counts, so it cannot refuse dials for good.
     */
    fun windowCounts(showing: Boolean, ringing: Boolean, heldByTelecom: Boolean): Boolean =
        showing && (ringing || heldByTelecom)

    /**
     * E1-1 reclaim: a shown incoming window that no Telecom connection and no claimed chrome key still holds is residual once
     * its ring window has ended. The ring timeout closes it, so it cannot refuse dials for good.
     */
    fun isResidualWindow(heldByTelecom: Boolean, claimed: Boolean): Boolean = !heldByTelecom && !claimed

    /** The answer for the page and the dial reject: nothing is excluded. */
    fun isBusy(): Boolean = busyExcluding(occupantSource(), emptyList())

    /** The incoming call's answer: busy when another call holds the device, not any id or alias in [excluding]. */
    fun isBusyExcluding(excluding: Collection<String>): Boolean = busyExcluding(occupantSource(), excluding)

    /** The SDK provider `(excludingCallId, excludingSessionId) -> busy` (G1). */
    fun provider(): (String, String) -> Boolean = { callId, sessionId -> busy(occupantSource(), callId, sessionId) }

    private fun idSet(ids: Iterable<String>): Set<String> = ids.map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private fun productionOccupants(): List<Occupant> = buildList {
        addAll(BeamioTelecomService.busyOccupants())
        BeamioTelecomService.windowOccupant()?.let { add(it) }
        BeamioNativeVoiceSignaling.currentActiveCall()?.let { active ->
            add(
                Occupant(
                    active.offer.callId,
                    active.offer.sessionId,
                    counts = true,
                    identityKeys = setOf(
                        active.offer.callId,
                        active.offer.sessionId,
                        active.listenSessionId,
                        active.peerMediaSessionId,
                    ),
                ),
            )
        }
        if (InCallScreenModel.isLive() && !InCallScreenModel.isPrepared()) {
            val state = InCallScreenModel.snapshot()
            add(Occupant(state.callId, state.sessionId, counts = true))
        }
        MainActivity.busyVoiceV4Call()?.let { add(Occupant(it.callId, it.sessionId, counts = true)) }
    }
}
