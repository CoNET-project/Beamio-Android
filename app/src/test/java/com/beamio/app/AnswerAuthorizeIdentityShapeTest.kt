package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The answer authorization in afterAnswerRegistered must use the call that identity() matched: its own callId and eoa.
 * The callId handed in by the system call screen may be the session-id alias, which the chat SDK never registered.
 */
class AnswerAuthorizeIdentityShapeTest {
    private val activity = File("src/main/java/com/beamio/app/MainActivity.kt").readText()

    @Test
    fun authorizationUsesMatchedIdentityCallId() {
        val after = activity.substringAfter("private fun afterAnswerRegistered(").substringBefore("\n    }")
        assertTrue(after.contains("val call = voiceV4.identity(callId, sessionId)"))
        assertTrue(after.contains("call?.let { AnswerAuthorization.authorizeAnswer(it.callId, it.eoa) }"))
        assertFalse("authorization must not take the handed-in callId", after.contains("authorizeAnswer(callId,"))
    }

    @Test
    fun accountAndAuthorizationComeFromTheSameIdentity() {
        val after = activity.substringAfter("private fun afterAnswerRegistered(").substringBefore("\n    }")
        assertFalse("account must not be read from a second identity lookup", after.contains("identity(callId, sessionId)?.eoa"))
        assertTrue(after.contains("val verdict = call?.let"))
    }
}
