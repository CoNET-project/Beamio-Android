package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The banner is withdrawn and the call is set active only after the answer is submitted, on every
 * answer path. The banner Answer opens the call page through an Activity PendingIntent and submits through the same path.
 */
class AnswerSubmitOrderTest {
    private val telecom = File("src/main/java/com/beamio/app/BeamioTelecomService.kt").readText()
    private val activity = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
    private val incoming = File("src/main/java/com/beamio/app/IncomingCallActivity.kt").readText()

    @Test
    fun answerAcceptedCallbackDoesNotWithdrawBannerOrSetActive() {
        val block = telecom.substringAfter("val v4Handled = MainActivity.onVoiceV4SystemAction(")
            .substringBefore("if (v4Handled) return")
        assertFalse("setActive before submit", block.contains("setActive()"))
        assertFalse("banner withdrawn before submit", block.contains("cancelIncomingNotifications("))
    }

    @Test
    fun submitHelperWithdrawsBannerAndSetsActive() {
        assertTrue(telecom.contains("internal fun incomingAnswerSubmitted("))
        val body = telecom.substringAfter("internal fun incomingAnswerSubmitted(").substringBefore("\n        }")
        assertTrue(body.contains("cancelIncomingNotifications(context, callId, sessionId)"))
        assertTrue(body.contains("connection.setActive()"))
    }

    /** Path 1 and 2 (cold slot and hot path, V4) and path 3 (full-screen swipe, same callback): all end in the helper. */
    @Test
    fun v4PathsSubmitThroughAfterAnswerRegistered() {
        val after = activity.substringAfter("private fun afterAnswerRegistered(").substringBefore("\n    }")
        assertTrue(after.contains("BeamioTelecomService.incomingAnswerSubmitted(applicationContext, callId, sessionId)"))
        val cold = activity.substringAfter("private fun adoptVoiceV4ColdOffer(").substringBefore("\n    }")
        assertTrue(cold.contains("if (voiceV4.systemAnswer(callId, sessionId)) afterAnswerRegistered(callId, sessionId)"))
        val hot = activity.substringAfter("\"callAnswered\" -> {").substringBefore("\"callEnded\" -> {")
        assertTrue(hot.contains("if (activity.voiceV4.systemAnswer(callId, sessionId)) {"))
        assertTrue(hot.contains("activity.afterAnswerRegistered(callId, sessionId)"))
    }

    /** Path 5 (V3, non-V4): the legacy callAnswered branch submits the accept, then the same helper. */
    @Test
    fun v3PathSubmitsThroughHelperAfterAccept() {
        val branch = telecom.substringAfter("\"callAnswered\" -> {\n                    BeamioNativeVoiceSignaling.sendAccept(")
            .substringBefore("\"callRejected\" -> ")
        assertTrue(branch.contains("incomingAnswerSubmitted(context, callId, sessionId)"))
    }

    /** Path 4 (the banner Answer activity) enters the same completeIncomingUserAction path as the Answer button. */
    @Test
    fun bannerAnswerActivitySubmitsThroughSameAnswerPath() {
        assertTrue(incoming.contains("BeamioTelecomService.finishIncomingCall(this, \"callAnswered\", call, session)"))
        assertTrue(incoming.contains("answerFromLaunch(openCall, openSession)"))
        assertTrue(incoming.contains("answerFromLaunch(nextCall, nextSession)"))
    }

    /** The banner Answer is an Activity PendingIntent, not the broadcast receiver. */
    @Test
    fun bannerAnswerUsesActivityPendingIntentNotBroadcast() {
        assertFalse("answer still goes through the broadcast builder",
            telecom.contains("incomingActionPendingIntent(\n                context, ACTION_ANSWER"))
        assertTrue(telecom.contains("IncomingCallActivity.buildAnswerPendingIntent(context, window, callId, sessionId)"))
        val builder = incoming.substringAfter("fun buildAnswerPendingIntent(").substringBefore("\n        }")
        assertTrue(builder.contains("buildActivityPendingIntent(app, opening, answerRequestCode(callId, sessionId))"))
        val flags = incoming.substringAfter("private fun buildActivityPendingIntent(").substringBefore("return if")
        assertTrue(flags.contains("PendingIntent.FLAG_IMMUTABLE"))
    }
}
