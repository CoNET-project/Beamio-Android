package com.beamio.app

/**
 * V10 (iOS 134): the peer's camera state (on/off) of the one V4 call, kept per call. The in-call screen reads it when it
 * shows or is rebuilt, so a control that arrives before the screen is up is not lost; the value is read only for its own
 * call, so it cannot leak into the next call. Cleared when the call stops.
 */
internal object VoicePeerVideoControlState {
    private val lock = Any()
    private var callKey: String? = null
    private var on = false

    private fun key(callId: String, sessionId: String) = "$callId/$sessionId"

    fun set(callId: String, sessionId: String, value: Boolean) = synchronized(lock) {
        callKey = key(callId, sessionId)
        on = value
    }

    fun get(callId: String, sessionId: String): Boolean = synchronized(lock) {
        callKey == key(callId, sessionId) && on
    }

    fun clear(callId: String, sessionId: String) = synchronized(lock) {
        if (callKey == key(callId, sessionId)) {
            callKey = null
            on = false
        }
    }
}
