package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** RULING-H46-B1-r3 R1: a non-pass verdict for a call the host session already holds. Behaviour, not source text. */
class H46HandedVerdictTest {
    private val keep = IncomingVerdictAction.Action.KEEP_CONNECTION
    private val explicit = IncomingVerdictAction.Action.EXPLICIT_END
    private val quiet = IncomingVerdictAction.Action.QUIET_END

    @Test fun handedAndTappedAndUnconfirmedKeepsTheConnection() {
        assertEquals(keep, IncomingVerdictAction.forHandedCall("unconfirmed", tapped = true))
    }

    @Test fun handedAndTappedAndMismatchEndsOnceExplicitly() {
        assertEquals(explicit, IncomingVerdictAction.forHandedCall("deny_mismatch", tapped = true))
    }

    @Test fun handedAndNotTappedIsClearedQuietlyEvenForUnconfirmed() {
        assertEquals(quiet, IncomingVerdictAction.forHandedCall("unconfirmed", tapped = false))
    }

    @Test fun handedAndNotTappedIsClearedQuietlyForMismatch() {
        assertEquals(quiet, IncomingVerdictAction.forHandedCall("deny_mismatch", tapped = false))
    }

    @Test fun aSecondTappedUnconfirmedOnAHandedCallStillKeepsTheConnection() {
        assertEquals(keep, IncomingVerdictAction.forHandedCall("unconfirmed", tapped = true))
    }

    @Test fun anotherCallsHandOverIsNotSeenByThisOne() {
        val handed = HandedCalls()
        handed.add("call-A", "sess-A")
        assertTrue(handed.contains("call-A", "sess-A"))
        assertFalse("another call is not handed over", handed.contains("call-B", "sess-B"))
        assertFalse("the match is exact on both identifiers", handed.contains("call-A", "sess-B"))
    }

    @Test fun theHandOverRecordIsBounded() {
        val handed = HandedCalls(maxEntries = 2)
        handed.add("c1", "s")
        handed.add("c2", "s")
        handed.add("c3", "s")
        assertFalse("the oldest entry is dropped", handed.contains("c1", "s"))
        assertTrue(handed.contains("c3", "s"))
    }

    @Test fun aMismatchBeforeSubmitIsAnnouncedOnceThroughTheSubmitGate() {
        val gate = AnswerSubmitGate()
        val key = AnswerSubmitGate.keyOf("call", "sess")
        assertTrue(gate.begin(key))
        assertTrue("the first failure is announced", gate.fail(key))
        assertFalse("a repeated failure is not announced again", gate.fail(key))
    }

    /**
     * After the answer was submitted the gate stays SUBMITTED and its own note is silent; the submitted path
     * (MainActivity.noteSubmittedAnswerFailed, pinned in AnswerEntryShapeTest) announces that failure once.
     */
    @Test fun aMismatchAfterSubmitIsLeftToTheSubmittedPath() {
        val gate = AnswerSubmitGate()
        val key = AnswerSubmitGate.keyOf("call", "sess")
        assertTrue(gate.begin(key))
        assertTrue(gate.succeed(key))
        assertFalse(gate.fail(key))
        assertEquals(AnswerSubmitGate.Phase.SUBMITTED, gate.phase(key))
    }
}
