package com.beamio.app

/**
 * One answer submission per incoming call, whichever entry was tapped (banner, overlay, full-screen page or swipe).
 *
 * Phases per call: IDLE -> SUBMITTING -> SUBMITTED or FAILED. Only the first tap leaves IDLE; every later tap sees a
 * non-IDLE phase and changes nothing. SUBMITTED and FAILED are terminal, so a late or repeated success or failure
 * cannot change the outcome already reached. Pure state, so it is unit-testable on the JVM.
 */
internal class AnswerSubmitGate {
    enum class Phase { IDLE, SUBMITTING, SUBMITTED, FAILED }

    private val phases = HashMap<String, Phase>()

    /** True only for the first tap of this call. The submission then runs once. */
    @Synchronized
    fun begin(key: String): Boolean {
        if (phaseOf(key) != Phase.IDLE) return false
        phases[key] = Phase.SUBMITTING
        return true
    }

    /** True only while this call is SUBMITTING. A repeated or late success changes nothing. */
    @Synchronized
    fun succeed(key: String): Boolean {
        if (phaseOf(key) != Phase.SUBMITTING) return false
        phases[key] = Phase.SUBMITTED
        return true
    }

    /**
     * True only once: the first failure while SUBMITTING. The caller then tells the user and the caller, and a second
     * failure report for the same call returns false, so each failure is announced once.
     */
    @Synchronized
    fun fail(key: String): Boolean {
        if (phaseOf(key) != Phase.SUBMITTING) return false
        phases[key] = Phase.FAILED
        return true
    }

    @Synchronized
    fun phase(key: String): Phase = phaseOf(key)

    private fun phaseOf(key: String): Phase = phases[key] ?: Phase.IDLE

    companion object {
        /** The gate key of a call: its session id when present (the offer's sessionId is authoritative), else its call id. */
        fun keyOf(callId: String, sessionId: String): String {
            val session = sessionId.trim()
            return if (session.isNotEmpty()) session else callId.trim()
        }
    }
}
