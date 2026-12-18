package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** H8: every combination of landscape x peer video x tools expanded. */
class InCallLayoutFormTest {
    private val all = listOf(true, false).flatMap { l -> listOf(true, false).flatMap { p -> listOf(true, false).map { e -> Triple(l, p, e) } } }

    @Test fun landscapeNeverShowsCollapsedStrip() {
        for ((l, p, e) in all) if (l) assertFalse("landscape p=$p e=$e", InCallLayoutForm.showsCollapsedStrip(l, p, e))
    }

    @Test fun landscapeNeverCollapsesOnPanelTap() {
        for ((l, p, e) in all) if (l) assertFalse("landscape p=$p e=$e", InCallLayoutForm.panelTapCollapses(l, p, e))
    }

    @Test fun landscapeHasNoGrabber() {
        for ((l, p, e) in all) if (l) assertFalse("landscape p=$p e=$e", InCallLayoutForm.showsGrabber(l, p, e))
    }

    @Test fun portraitCollapsedStripOnlyOverPeerVideoWhenCollapsed() {
        assertTrue(InCallLayoutForm.showsCollapsedStrip(false, peerVideoActive = true, toolsExpanded = false))
        assertFalse(InCallLayoutForm.showsCollapsedStrip(false, peerVideoActive = true, toolsExpanded = true))
        assertFalse(InCallLayoutForm.showsCollapsedStrip(false, peerVideoActive = false, toolsExpanded = false))
    }

    /** Portrait keeps the original rules exactly: the tap rule is the same one the tools panel always used. */
    @Test fun portraitMatchesOriginalRules() {
        for ((_, p, e) in all.filter { !it.first }) {
            assertEquals(InCallToolsPanelTap.collapses(p, e), InCallLayoutForm.panelTapCollapses(false, p, e))
            assertEquals(p && e, InCallLayoutForm.showsGrabber(false, p, e))
            assertEquals(p && !e, InCallLayoutForm.showsCollapsedStrip(false, p, e))
        }
    }
}
