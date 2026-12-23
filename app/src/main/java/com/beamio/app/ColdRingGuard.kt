package com.beamio.app

/**
 * The cold ring decision and its order (PLAN-H46 rework item 2). Pure: the verdict table, the report and the cancel
 * are injected, and the product call points in VoiceV4ColdOffer call these methods directly.
 * - [reportIfAllowed]: no verdict on record → report once. A verdict that lands during the report → cancel once after it.
 * - [verdictArrived]: a non-pass verdict after the report → cancel once. Before the report it does nothing.
 * - [lateTagShown]: a late caller tag re-shows the ring only while no verdict is on record.
 */
internal class ColdRingGuard(
    private val callId: String,
    private val sessionId: String,
    private val blocked: () -> Boolean,
    private val report: () -> Unit,
    private val cancel: () -> Unit,
) {
    private var reported = false
    private var cancelled = false

    fun isFor(callId: String, sessionId: String): Boolean = this.callId == callId && this.sessionId == sessionId

    fun isReported(): Boolean = reported

    fun reportIfAllowed(): Boolean {
        if (blocked()) return false
        report()
        reported = true
        if (blocked()) cancelOnce()
        return reported && !cancelled
    }

    fun verdictArrived() {
        if (reported && blocked()) cancelOnce()
    }

    fun lateTagShown(show: () -> Unit): Boolean {
        if (blocked()) return false
        show()
        return true
    }

    private fun cancelOnce() {
        if (cancelled) return
        cancelled = true
        cancel()
    }
}
