package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// vc202 A (bindPushIdentity replay), E (incoming answer shows connecting before Call active).
class VC202IncomingConnectingTest {
    private val addr = "0x2222222222222222222222222222222222222222"

    // R-T6b: a not_ready bindPushIdentity payload is kept in memory for the replay, and the gate passes it.
    @Test fun bindPushIdentityPayloadIsSavedOnNotReadyAndGatedWithItsPayload() {
        PendingPushIdentity.clear()
        PendingPushIdentity.save("{\"synthetic\":true}")
        assertEquals("{\"synthetic\":true}", PendingPushIdentity.peek())
        PendingPushIdentity.clear()
        assertNull(PendingPushIdentity.peek())
        val src = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        assertTrue(src.contains("open fun bindPushIdentity(json: String) {\n            if (shellNoKey(\"bindPushIdentity\", json)) return"))
        assertTrue(src.contains("if (entry == \"bindPushIdentity\" && code == ShellNoKeyGate.NOT_READY && payload.isNotBlank()) {\n            PendingPushIdentity.save(payload)"))
    }

    // R-T7: Answer opens the connecting state at once, before Call active.
    @Test fun incomingAnswerShowsConnectingBeforeCallActive() {
        InCallScreenModel.end()
        assertTrue(InCallScreenModel.beginIncomingConnecting("vc202-r7-call", "vc202-r7-sess", addr))
        assertFalse(InCallScreenModel.isConnected())
        assertTrue(InCallScreenModel.isIncomingConnecting())
        assertTrue(InCallScreenModel.matches("vc202-r7-call", "vc202-r7-sess"))
        InCallScreenModel.end("vc202-r7-call")
    }

    // R-T8: Call active switches the connecting state to the connected timer.
    @Test fun callActiveSwitchesConnectingToConnected() {
        InCallScreenModel.end()
        assertTrue(InCallScreenModel.beginIncomingConnecting("vc202-r8-call", "vc202-r8-sess", addr))
        assertTrue(InCallScreenModel.markConnected("vc202-r8-call"))
        assertTrue(InCallScreenModel.isConnected())
        assertFalse(InCallScreenModel.isIncomingConnecting())
        InCallScreenModel.end("vc202-r8-call")
    }

    // N5: a failed or hung-up answer ends the connecting state through the existing end path.
    @Test fun endClearsTheIncomingConnectingState() {
        InCallScreenModel.end()
        assertTrue(InCallScreenModel.beginIncomingConnecting("vc202-n5-call", "vc202-n5-sess", addr))
        InCallScreenModel.end("vc202-n5-call")
        assertFalse(InCallScreenModel.isIncomingConnecting())
        assertTrue(InCallScreenModel.isConnected())
        assertFalse(InCallScreenModel.isLive())
    }

    // N6: a new outgoing call or a prepared dial clears the incoming connecting state, including the same call id.
    @Test fun outgoingAndPreparedDialClearIncomingConnecting() {
        InCallScreenModel.end()
        assertTrue(InCallScreenModel.beginIncomingConnecting("vc202-n6-call", "vc202-n6-sess", addr))
        InCallScreenModel.beginOutgoing("vc202-n6-call", "vc202-n6-sess", addr)
        assertFalse(InCallScreenModel.isIncomingConnecting())
        InCallScreenModel.end()
        assertTrue(InCallScreenModel.beginIncomingConnecting("vc202-n6-call2", "vc202-n6-sess2", addr))
        InCallScreenModel.beginPrepared("vc202-n6-prepare", addr)
        assertFalse(InCallScreenModel.isIncomingConnecting())
        InCallScreenModel.end()
    }

    // R-T10: an ALLOW verdict on a hot or cold answer opens the connecting window (source check, MainActivity.kt).
    @Test fun allowVerdictOpensTheConnectingWindow() {
        val src = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        assertTrue(src.contains("private fun afterAnswerRegistered("))
        val afterBody = src.substringAfter("private fun afterAnswerRegistered(").substringBefore("\n    }")
        assertTrue(afterBody.contains(
            "VoiceV4AnswerPresentation.Step.KEEP_WAIT -> presentIncomingConnecting(applicationContext, callId, sessionId)"))
        assertTrue(src.contains("internal fun presentIncomingConnecting("))
        val body = src.substringAfter("internal fun presentIncomingConnecting(").substringBefore("\n        }")
        assertTrue(body.contains("InCallScreenModel.beginIncomingConnecting(callId, sessionId, peer, tag)"))
        assertTrue(body.contains("InCallActivity.present(context, callId, sessionId, tag, peer)"))
    }

    // N7: NEEDS_UNLOCK does not open the connecting window; it still closes the incoming screen and raises the app.
    @Test fun needsUnlockVerdictDoesNotOpenTheConnectingWindow() {
        assertEquals(
            VoiceV4AnswerPresentation.Step.CLOSE_AND_FOREGROUND,
            VoiceV4AnswerPresentation.afterRegistration(
                VoiceV4AnswerPresentation.Registration.REGISTERED, AnswerAuthorization.Verdict.NEEDS_UNLOCK),
        )
        val src = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        assertTrue(src.contains("private fun afterAnswerRegistered("))
        val afterBody = src.substringAfter("private fun afterAnswerRegistered(").substringBefore("\n    }")
        assertTrue(afterBody.contains(
            "VoiceV4AnswerPresentation.Step.CLOSE_AND_FOREGROUND -> closeIncomingAndRaise(callId, sessionId)"))
    }

    // N8: NEEDS_UNLOCK collapses a connecting window through the existing minimize path, without ending the call.
    @Test fun needsUnlockCollapsesTheConnectingWindowWithoutEndingTheCall() {
        val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        assertTrue(main.contains("private fun closeIncomingAndRaise("))
        val closeBody = main.substringAfter("private fun closeIncomingAndRaise(").substringBefore("\n    }")
        assertTrue(closeBody.contains("InCallActivity.minimizeIncomingConnecting(callId, sessionId)"))
        val inCall = File("src/main/java/com/beamio/app/InCallActivity.kt").readText()
        assertTrue(inCall.contains("fun minimizeIncomingConnecting("))
        val body = inCall.substringAfter("fun minimizeIncomingConnecting(").substringBefore("\n        }")
        assertTrue(body.contains("InCallScreenModel.isIncomingConnecting()"))
        assertTrue(body.contains("InCallScreenModel.matches(callId, sessionId)"))
        assertTrue(body.contains("minimizeCall()"))
        assertFalse(body.contains("end("))
    }
}
