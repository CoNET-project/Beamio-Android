package com.beamio.app

/** What a late BeamioTag result may do. The caller applies the outcome; nothing here reads Android state. */
internal enum class LateCallerTagOutcome { RINGING, ANSWERED, DROP }

internal object LateCallerTag {
    /**
     * [ended]: the V4 call was terminated locally. [pushSeen]: an end push held this ring. [hostHeld] and [coldHeld]:
     * the host session or the cold slot still holds this exact pair. [closed]: the incoming call is settled (answered,
     * declined, ended or timed out). [answered]: the answer was admitted (callAnswered settled at tap).
     * An answered, live, held call takes the tag on the page and in the registry; an unanswered closed call takes nothing.
     */
    fun decide(
        ended: Boolean,
        pushSeen: Boolean,
        hostHeld: Boolean,
        coldHeld: Boolean,
        closed: Boolean,
        answered: Boolean,
    ): LateCallerTagOutcome {
        val held: Boolean = hostHeld || coldHeld
        if (ended || pushSeen || !held) return LateCallerTagOutcome.DROP
        if (answered) return LateCallerTagOutcome.ANSWERED
        if (closed) return LateCallerTagOutcome.DROP
        return LateCallerTagOutcome.RINGING
    }
}
