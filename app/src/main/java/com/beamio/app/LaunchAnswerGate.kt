package com.beamio.app

/**
 * Decides whether a banner Answer that opened the incoming call page may submit the answer.
 * It submits at most once per call, and never for a call that has already ended. Pure, so it is unit-testable on the JVM.
 */
internal class LaunchAnswerGate {
    private var armed = false
    private var answeredKey = ""

    /** Called when the page is created or receives a new intent. [isAnswerAction] is true only for a banner Answer. */
    fun arm(isAnswerAction: Boolean) {
        armed = isAnswerAction
    }

    /**
     * True exactly when the armed Answer should be submitted now. Always consumes the armed state, so a later
     * intent must arm again. [ended] is true when the call is already closed or its end arrived first.
     */
    fun decide(call: String, session: String, ended: Boolean): Boolean {
        if (!armed) return false
        armed = false
        if (call.isBlank() || ended) return false
        val key = "$call|$session"
        if (key == answeredKey) return false
        answeredKey = key
        return true
    }
}
