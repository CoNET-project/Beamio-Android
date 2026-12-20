package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-shape checks for the answer ordering of the two entries (banner, overlay), the single failure notice, the
 * tag refresh of the current call, and the fixed-field log rule. Expected red before the change for each case is the
 * missing text it asserts; after the change each is green for the reason named on it.
 */
class AnswerEntryShapeTest {
    private val telecom = File("src/main/java/com/beamio/app/BeamioTelecomService.kt").readText()
    private val activity = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
    private val incoming = File("src/main/java/com/beamio/app/IncomingCallActivity.kt").readText()
    private val overlay = File("src/main/java/com/beamio/app/IncomingCallOverlay.kt").readText()
    private val cold = File("src/main/java/com/beamio/app/VoiceV4ColdOffer.kt").readText()

    /** Overlay Answer no longer removes the window before the submission; it only submits (expected red: dismiss came first). */
    @Test
    fun overlayAnswerDoesNotDismissBeforeSubmit() {
        val handler = overlay.substringAfter("R.id.incoming_call_answer)?.setOnClickListener {")
            .substringBefore("\n        }")
        assertFalse("overlay withdrawn before submit", handler.contains("dismissInternal("))
        assertTrue(handler.contains("BeamioTelecomService.finishIncomingCall(app, \"callAnswered\", id, session)"))
    }

    /** The banner Answer keeps its chrome until submit: the demote is skipped for the Answer launch (expected red: demote unconditional). */
    @Test
    fun bannerAnswerDoesNotDemoteBeforeSubmit() {
        val onCreate = incoming.substringAfter("render(intent)").substringBefore("Incoming window showing")
        assertTrue(onCreate.contains("if (intent.action != BeamioTelecomService.ACTION_ANSWER) {"))
        assertTrue(onCreate.contains("BeamioTelecomService.demoteIncomingChromeAfterGlass("))
    }

    /** A repeated tap is refused by the gate before any path runs (expected red: no gate in completeIncomingUserAction). */
    @Test
    fun completeIncomingUserActionGatesTheAnswer() {
        val block = telecom.substringAfter("fun completeIncomingUserAction(").substringBefore("val v4Handled")
        assertTrue(block.contains("answerSubmitGate.begin(gateKey)"))
    }

    /** Ringtone and foreground handoff are not in the answerAccepted callback any more (expected red: they were there). */
    @Test
    fun answerAcceptedCallbackOnlySettles() {
        val callback = telecom.substringAfter("val v4Handled = MainActivity.onVoiceV4SystemAction(")
            .substringBefore("if (v4Handled) return")
        assertFalse("ringtone stopped before submit", callback.contains("BeamioIncomingRingtone.stopFor"))
        assertFalse("foreground handoff before submit", callback.contains("handoffAnsweredCall("))
    }

    /**
     * R1: the ring timeout is cancelled at the admitted tap, in the answerAccepted callback and before the submission
     * path; the old protocol branch cancels it before its accept. Expected red before the change: no cancel in the
     * callback (the cancel had moved to the submission success), and none before sendAccept. Green after: both present.
     */
    @Test
    fun ringTimeoutCancelledAtAdmittedTapBeforeSubmit() {
        val callback = telecom.substringAfter("val v4Handled = MainActivity.onVoiceV4SystemAction(")
            .substringBefore("if (v4Handled) return")
        val cancelAt = callback.indexOf("cancelIncomingRingTimeout(callId, sessionId, answering = action == \"callAnswered\")")
        assertTrue("ring timeout cancel missing from the answerAccepted callback", cancelAt >= 0)
        val mainCallbackOrder = activity.substringAfter("\"callAnswered\" -> {\n                    // A tap only registers")
            .substringBefore("\"callEnded\" -> {")
        assertTrue("answerAccepted must run before the system answer is submitted",
            mainCallbackOrder.indexOf("answerAccepted()") in 0 until mainCallbackOrder.indexOf("systemAnswer("))
        val v3 = telecom.substringAfter("\"callAnswered\" -> {\n                    // R1, old protocol")
            .substringBefore("\"callRejected\" -> ")
        assertTrue("old protocol cancel must precede the accept", v3.indexOf("cancelIncomingRingTimeout(callId, sessionId, answering = true)") in 0 until v3.indexOf("sendAccept("))
    }

    /** Success withdraws the window and records success once (expected red: no success record, no window close). */
    @Test
    fun submittedHelperRecordsSuccessAndClosesWindow() {
        val body = telecom.substringAfter("internal fun incomingAnswerSubmitted(").substringBefore("\n        }")
        assertTrue(body.contains("answerSubmitGate.succeed(AnswerSubmitGate.keyOf(callId, sessionId))"))
        assertTrue(body.contains("IncomingCallActivity.finishIfMatching(callId, sessionId)"))
    }

    /** The foreground handoff runs at submit, before the banner is withdrawn (expected red: handoff was not in afterAnswerRegistered). */
    @Test
    fun afterRegistrationHandsOffThenSubmits() {
        val after = activity.substringAfter("private fun afterAnswerRegistered(").substringBefore("\n    }")
        val handoff = after.indexOf("BeamioCallForegroundService.handoffAnsweredCall(")
        val submitted = after.indexOf("BeamioTelecomService.incomingAnswerSubmitted(")
        assertTrue("handoff missing", handoff >= 0)
        assertTrue("submit missing", submitted >= 0)
        assertTrue("handoff must come before the withdrawal", handoff < submitted)
        assertTrue(after.contains("BeamioTelecomService.cancelIncomingRingTimeout(callId, sessionId, answering = true)"))
    }

    /** One failure notice: the connection-lost text through the gate, and the caller notified once through the F7 channel. */
    @Test
    fun failurePathAnnouncesOnceAndNotifiesCallerOnce() {
        val failure = activity.substringAfter("private fun endAnswerExplicitly(").substringBefore("\n    }")
        assertTrue(failure.contains("noteSubmittedAnswerFailed(applicationContext, callId, sessionId, failure.name)"))
        assertTrue(failure.contains("if (!hostEnded) callerOffer?.let { callerUnadoptedNotice.notify("))
        val held = activity.substringAfter("private fun endHeldUnadopted(").substringBefore("\n    }")
        assertFalse("caller notified twice from the held end", held.contains("callerUnadoptedNotice.notify("))
        val note = activity.substringAfter("internal fun noteAnswerFailed(").substringBefore("\n        }")
        assertTrue(note.contains("answerSubmitGate.fail(AnswerSubmitGate.keyOf(callId, sessionId))"))
        assertTrue(note.contains("R.string.in_call_connection_lost"))
    }

    /**
     * S1-b / T4: a failure after the answer was submitted (the page never took it over) is announced once through the
     * submitted path, not only before submission. Expected red: endAnswerExplicitly only called the pre-submit note.
     */
    @Test
    fun failureAfterSubmitIsAnnouncedThroughSubmittedPath() {
        val failure = activity.substringAfter("private fun endAnswerExplicitly(").substringBefore("\n    }")
        assertTrue(failure.contains("noteSubmittedAnswerFailed(applicationContext, callId, sessionId, failure.name)"))
        val note = activity.substringAfter("internal fun noteSubmittedAnswerFailed(").substringBefore("\n        }")
        assertTrue(note.contains("gate.phase(key) == AnswerSubmitGate.Phase.SUBMITTED"))
        assertTrue(note.contains("submittedFailureKeys.add(key)"))
        assertTrue(note.contains("R.string.in_call_connection_lost"))
    }

    /**
     * S1-a: the wait end reaches the activity through the platform hook, which announces through the submitted path.
     * Expected red: the platform had no such hook.
     */
    @Test
    fun waitEndIsAnnouncedThroughPlatformHook() {
        val hook = activity.substringAfter("override fun answerUnadopted(").substringBefore("\n            }")
        assertTrue(hook.contains("noteSubmittedAnswerFailed(applicationContext, call.callId, call.sessionId, AnswerFailure.WAIT_EXPIRED.name)"))
    }

    /**
     * S3 (iOS 134): the 15 s page-takeover wait is removed from the host session, and the unlock re-sends follow the
     * iOS offsets 1, 3, 6 and 10 s. Expected red before the change: the constant existed and the re-send ran every second.
     */
    @Test
    fun takeoverWaitIsRemovedAndUnlockReplaysFollowIos() {
        val session = File("src/main/java/com/beamio/app/VoiceV4HostSession.kt").readText()
        assertFalse(session.contains("PAGE_TAKEOVER_WAIT_MS"))
        assertTrue(session.contains("longArrayOf(1_000L, 3_000L, 6_000L, 10_000L)"))
    }

    /** A call that ends while its answer is being submitted is announced through the same single gate. */
    @Test
    fun hostEndBeforeSubmitIsAnnounced() {
        val marked = activity.substringAfter("override fun markEnded(").substringBefore("BeamioConetChatModule.voiceV4MarkEnded")
        assertTrue(marked.contains("noteAnswerFailed(applicationContext, call.callId, call.sessionId, \"host_end_before_submit\")"))
    }

    /** Foreground ring: the verified caller's tag is looked up for this call only, through the cold path's lookup. */
    @Test
    fun foregroundRingRefreshesOnlyThisCallTag() {
        val ring = activity.substringAfter("override fun ring(call: VoiceV4BridgeLedger.Call, peer: String)")
            .substringBefore("override fun dial(")
        assertTrue(ring.contains("VoiceV4ColdOffer.refreshVerifiedTag(applicationContext, call.callId, call.sessionId, peer)"))
        val refresh = cold.substringAfter("internal fun refreshVerifiedTag(").substringBefore("\n    }")
        assertTrue("closed-call result must be dropped", refresh.contains("BeamioTelecomService.isIncomingClosed(callId, sessionId)"))
    }

    /** F7: a cold adoption that waits for the page records one fixed reason line and keeps the held intent (expected red: no line). */
    @Test
    fun coldAdoptWaitingForPageLogsOneFixedReason() {
        val adopt = activity.substringAfter("private fun adoptVoiceV4ColdOffer() {").substringBefore("\n    }\n")
        assertTrue(adopt.contains("if (adoptError == \"runtime_unavailable\") {"))
        assertTrue(adopt.contains("Log.i(\"BeamioVoiceCall\", \"cold adopt waits for page reason=runtime_unavailable\")"))
    }

    /** The fixed-field log rule: no new voice log line carries a call, session, tag or address variable. */
    @Test
    fun newVoiceLogLinesCarryNoIdentityFields() {
        val lines = (activity + telecom + cold).lines().filter { it.contains("\"BeamioVoiceCall\"") && it.contains("Log.") }
        assertTrue("expected voice log lines", lines.isNotEmpty())
        for (line in lines) {
            assertFalse("identity field in log: $line", line.contains("\$call") || line.contains("\$session") ||
                line.contains("\$tag") || line.contains("\$peer") || line.contains("\$title"))
        }
    }

    /**
     * F6 (Q1): a system callback or notification for a call that already ended is ignored, and the ignore records one
     * fixed reason line that carries no identifier. Expected red: the ended guard returned true with no log line.
     */
    @Test
    fun staleEndedSystemActionIsIgnoredWithOneFixedLine() {
        val guard = activity.substringAfter("internal fun onVoiceV4SystemAction(").substringBefore("val owned = ownsVoiceV4(")
        assertTrue(guard.contains("return true"))
        assertTrue(guard.contains("android.util.Log.i(\"BeamioVoiceCall\", \"stale system action ignored reason=ended\")"))
    }

    /**
     * F5 (Q2): a late verified tag refreshes only the call that is still the held one; the result logs HIT, MISS or DROP
     * with a fixed word. Expected red: the refresh had no current-call check and no fixed outcome lines.
     */
    @Test
    fun lateVerifiedTagRefreshesOnlyTheCurrentCallWithFixedOutcomes() {
        val refresh = cold.substringAfter("internal fun refreshVerifiedTag(").substringBefore("\n    }")
        assertTrue("current-call check missing", refresh.contains("MainActivity.managesVoiceV4(callId, sessionId)"))
        assertTrue(refresh.contains("android.util.Log.i(\"BeamioVoiceCall\", \"Caller tag MISS\")"))
        assertTrue(refresh.contains("android.util.Log.i(\"BeamioVoiceCall\", \"Caller tag HIT\")"))
        assertTrue(refresh.contains("android.util.Log.i(\"BeamioVoiceCall\", \"Caller tag DROP\")"))
    }

    /**
     * Q3: the cold expiry with no activity announces a registered answer the page never adopted through the submitted
     * path, once (the same rule as the activity path). Expected red: the no-activity branch used the pre-submit note.
     */
    @Test
    fun coldExpiryWithoutActivityAnnouncesThroughSubmittedPath() {
        val expiry = activity.substringAfter("internal fun endExpiredUnadoptedAnswer(").substringBefore("\n        }\n")
        assertTrue(expiry.contains(
            "noteSubmittedAnswerFailed(context, body.optString(\"callId\"), body.optString(\"sessionId\"), AnswerFailure.WAIT_EXPIRED.name)"))
        assertFalse("pre-submit note still used on the cold expiry", expiry.contains("noteAnswerFailed("))
    }

    /**
     * F2 (Q4, guard): the normal path opens the in-call page once the call is active (promote), only when it is still the
     * owned call and the page does not already show it; the takeover wait is cancelled by the page's resume. Green on the
     * current code: no source-proven case of a missing open was found, so this only pins the path.
     */
    @Test
    fun activeAnswerOpensTheInCallPageAndTakeoverCancels() {
        val promote = activity.substringAfter("override fun promote(call: VoiceV4BridgeLedger.Call")
            .substringBefore("InCallActivity.refreshStateIfShowing()")
        assertTrue(promote.contains("if (!voiceV4.owns(call.callId, call.sessionId)) return@post"))
        assertTrue(promote.contains("if (InCallScreenModel.matches(call.callId, call.sessionId)) {"))
        // A call not yet on the page is begun and opened with the verified tag, in the else branch only.
        val promoteElse = promote.substringAfter("} else {")
        assertTrue(promoteElse.contains("InCallScreenModel.begin(call.callId, call.sessionId, promoteTag, peer)"))
        assertTrue(promoteElse.contains("InCallActivity.present(this@MainActivity, call.callId, call.sessionId, promoteTag, peer)"))
        val session = File("src/main/java/com/beamio/app/VoiceV4HostSession.kt").readText()
        assertTrue(session.contains("item.pageTookOver = true"))
        assertTrue(session.contains("if (current !== item && item.registered && !item.pageTookOver) platform.answerUnadopted(item.call)"))
    }
}
