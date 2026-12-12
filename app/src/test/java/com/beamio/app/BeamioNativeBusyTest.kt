package com.beamio.app

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.beamio.app.BeamioNativeBusy.Occupant

/**
 * The shell's one busy function (contract C1, C3, G1). Pure rule and the injected source only; the production readers need
 * Telecom and the live activities.
 */
class BeamioNativeBusyTest {
    @After
    fun restoreSource() {
        BeamioNativeBusy.occupantSource = { emptyList() }
    }

    @Test
    fun anotherCallIsBusy() {
        assertTrue(BeamioNativeBusy.busy(listOf(Occupant("c1", "s1", counts = true)), "c2", "s2"))
    }

    @Test
    fun ownCallIsNotBusy() {
        assertFalse(BeamioNativeBusy.busy(listOf(Occupant("c1", "s1", counts = true)), "c1", "s1"))
    }

    /** Either id of the excluded call is enough to recognise it as the same call. */
    @Test
    fun sessionIdAloneRecognisesTheSameCall() {
        assertFalse(BeamioNativeBusy.busy(listOf(Occupant("c1", "s1", counts = true)), "", "s1"))
    }

    /** D3: an orphan RINGING (no window showing) is an occupant that does not count, so it is not busy. */
    @Test
    fun orphanRingingNotCounted() {
        assertFalse(BeamioNativeBusy.busy(listOf(Occupant("orphan", "", counts = false)), "", ""))
    }

    @Test
    fun emptyListIsNotBusy() {
        assertFalse(BeamioNativeBusy.busy(emptyList(), "c1", "s1"))
    }

    /** With nothing excluded, any counted occupant is busy (the dial reject and the page's live answer). */
    @Test
    fun noExclusionMeansAnyCountedOccupantIsBusy() {
        assertTrue(BeamioNativeBusy.busy(listOf(Occupant("c1", "", counts = true)), "", ""))
    }

    /** The answer for the page and the dial reject reads the injected source. */
    @Test
    fun isBusyReadsTheSource() {
        BeamioNativeBusy.occupantSource = { listOf(Occupant("c1", "s1", counts = true)) }
        assertTrue(BeamioNativeBusy.isBusy())
        BeamioNativeBusy.occupantSource = { listOf(Occupant("c1", "s1", counts = false)) }
        assertFalse(BeamioNativeBusy.isBusy())
    }
}
