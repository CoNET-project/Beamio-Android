package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A banner Answer that opened the call page submits once, and never for a call that already ended. */
class LaunchAnswerGateTest {

    @Test
    fun endedCallWithAnswerActionIsNotSubmitted() {
        val gate = LaunchAnswerGate()
        gate.arm(isAnswerAction = true)
        assertFalse(gate.decide("c1", "s1", ended = true))
    }

    @Test
    fun endedCallClearsArmedStateSoItCannotSubmitLater() {
        val gate = LaunchAnswerGate()
        gate.arm(isAnswerAction = true)
        assertFalse(gate.decide("c1", "s1", ended = true))
        assertFalse(gate.decide("c1", "s1", ended = false))
    }

    @Test
    fun liveCallWithAnswerActionIsSubmittedOnce() {
        val gate = LaunchAnswerGate()
        gate.arm(isAnswerAction = true)
        assertTrue(gate.decide("c1", "s1", ended = false))
    }

    @Test
    fun repeatedNewIntentForSameCallDoesNotSubmitAgain() {
        val gate = LaunchAnswerGate()
        gate.arm(isAnswerAction = true)
        assertTrue(gate.decide("c1", "s1", ended = false))
        gate.arm(isAnswerAction = true)
        assertFalse(gate.decide("c1", "s1", ended = false))
    }

    @Test
    fun differentCallAfterFirstIsSubmitted() {
        val gate = LaunchAnswerGate()
        gate.arm(isAnswerAction = true)
        assertTrue(gate.decide("c1", "s1", ended = false))
        gate.arm(isAnswerAction = true)
        assertTrue(gate.decide("c2", "s2", ended = false))
    }

    @Test
    fun plainLaunchWithoutAnswerActionNeverSubmits() {
        val gate = LaunchAnswerGate()
        gate.arm(isAnswerAction = false)
        assertFalse(gate.decide("c1", "s1", ended = false))
    }

    @Test
    fun blankCallIdNeverSubmits() {
        val gate = LaunchAnswerGate()
        gate.arm(isAnswerAction = true)
        assertFalse(gate.decide("", "s1", ended = false))
    }
}
