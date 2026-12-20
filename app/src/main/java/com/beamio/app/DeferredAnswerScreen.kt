package com.beamio.app

/**
 * The call screen of an answer tapped while the app itself is on screen. Opening it at once stops the page below, which
 * still has to send the accept, so the screen waits for the first of: the page handed over this call's accept, the call is
 * active, the app leaves the screen, or a short limit. Each waiting screen is handed out at most once. Holds no Android
 * types; every method may be called on any thread.
 */
internal class DeferredAnswerScreen {
    /** The one call the screen belongs to: its ids, the account that answered, and the page generation it was answered in. */
    data class Call(val callId: String, val sessionId: String, val account: String, val pageEpoch: Long)

    companion object {
        /** The screen opens after this at the latest. */
        const val MAX_WAIT_MS = 1_800L

        /**
         * True only when every condition is known to hold: the host session took the call over from a ready page, the app is
         * visible, the device is unlocked, and this call's accept can be recognised. Null means unknown, and then the
         * screen opens at once.
         */
        fun mayDefer(
            hostHoldsCall: Boolean,
            pageReady: Boolean,
            appVisible: Boolean,
            deviceLocked: Boolean?,
            acceptKeyIds: Collection<String>,
        ): Boolean = hostHoldsCall && pageReady && appVisible && deviceLocked == false && acceptKeyIds.isNotEmpty()
    }

    private class Waiting(val call: Call, val acceptKeyIds: Set<String>)

    @Volatile private var waiting: Waiting? = null

    /** Cheap check for the send path. */
    fun isWaiting(): Boolean = waiting != null

    /** [acceptKeyIds]: the key ids of the caller's key made for this call, to which only this call's accept is sealed. */
    @Synchronized fun arm(call: Call, acceptKeyIds: Collection<String>) {
        waiting = Waiting(call, acceptKeyIds.toSet())
    }

    /** The page handed a sealed message to the chat module. Only one sealed to this call's key is this call's accept. */
    @Synchronized fun onPageSend(recipientKeyIds: Collection<String>): Call? {
        val item = waiting ?: return null
        if (recipientKeyIds.none { it in item.acceptKeyIds }) return null
        return take()
    }

    @Synchronized fun onActive(callId: String, sessionId: String): Call? = if (holds(callId, sessionId)) take() else null

    /** The wait ran out, or the app left the screen or was locked. */
    @Synchronized fun onWaitOver(): Call? = take()

    /** The call ended, was declined or failed. Another call's end changes nothing. */
    @Synchronized fun cancel(callId: String, sessionId: String): Boolean = holds(callId, sessionId) && take() != null

    @Synchronized fun cancelAll() {
        waiting = null
    }

    private fun holds(callId: String, sessionId: String): Boolean =
        waiting?.call?.let { it.callId == callId && it.sessionId == sessionId } == true

    private fun take(): Call? = waiting?.call.also { waiting = null }
}
