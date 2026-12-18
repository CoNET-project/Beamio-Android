package com.beamio.app

import com.beamio.app.AnswerSubmitGate.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure state of one answer submission per call. Expected red before the change: the class did not exist, so the suite
 * did not compile; after the change each case is green for the reason written on it.
 */
class AnswerSubmitGateTest {

    /** Two entries tapped in turn (banner, then overlay): only the first submission starts; the second is refused. */
    @Test
    fun secondTapWhileSubmittingIsRefused() {
        val gate = AnswerSubmitGate()
        assertTrue(gate.begin("s1"))
        assertFalse("second entry must not submit again", gate.begin("s1"))
        assertEquals(Phase.SUBMITTING, gate.phase("s1"))
    }

    /** Success is terminal: a later tap or a late failure cannot change the outcome already reached. */
    @Test
    fun successIsTerminal() {
        val gate = AnswerSubmitGate()
        gate.begin("s2")
        assertTrue(gate.succeed("s2"))
        assertFalse("a repeated tap after success submits nothing", gate.begin("s2"))
        assertFalse("a late failure must not undo success", gate.fail("s2"))
        assertFalse("a repeated success is a no-op", gate.succeed("s2"))
        assertEquals(Phase.SUBMITTED, gate.phase("s2"))
    }

    /** The failure is announced once: only the first failure while submitting returns true. */
    @Test
    fun failureIsReportedExactlyOnce() {
        val gate = AnswerSubmitGate()
        gate.begin("s3")
        assertTrue("first failure is announced", gate.fail("s3"))
        assertFalse("second failure report is not announced again", gate.fail("s3"))
        assertFalse("success after failure changes nothing", gate.succeed("s3"))
        assertEquals(Phase.FAILED, gate.phase("s3"))
    }

    /** A call that never got a tap has no submission: a failure or success there is not announced or applied. */
    @Test
    fun idleCallIsNeverAnnouncedAsFailed() {
        val gate = AnswerSubmitGate()
        assertFalse(gate.fail("s4"))
        assertFalse(gate.succeed("s4"))
        assertEquals(Phase.IDLE, gate.phase("s4"))
    }

    /** Calls are independent: one call's submission does not block another call. */
    @Test
    fun callsAreIndependent() {
        val gate = AnswerSubmitGate()
        assertTrue(gate.begin("a"))
        assertTrue("another call is not blocked", gate.begin("b"))
    }

    /** The key is the session id when present, the call id otherwise, so an entry that carries only one id still matches. */
    @Test
    fun keyPrefersSessionId() {
        assertEquals("sess", AnswerSubmitGate.keyOf("call", "sess"))
        assertEquals("sess", AnswerSubmitGate.keyOf("", " sess "))
        assertEquals("call", AnswerSubmitGate.keyOf("call", " "))
    }
}
