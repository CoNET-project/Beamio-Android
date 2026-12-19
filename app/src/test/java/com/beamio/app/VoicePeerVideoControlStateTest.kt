package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoicePeerVideoControlStateTest {
    /** V10: the state is read for its own call only, so it cannot leak into another call. */
    @Test fun stateIsReadOnlyForItsOwnCall() {
        VoicePeerVideoControlState.set("c1", "s1", true)
        assertTrue(VoicePeerVideoControlState.get("c1", "s1"))
        assertFalse(VoicePeerVideoControlState.get("c2", "s1"))
        assertFalse(VoicePeerVideoControlState.get("c1", "s2"))
        VoicePeerVideoControlState.clear("c1", "s1")
    }

    /** V10: a control that arrives while the screen is not up is still there when it is shown. */
    @Test fun controlBeforeScreenIsShownIsKept() {
        VoicePeerVideoControlState.set("c3", "s3", true)
        assertTrue(VoicePeerVideoControlState.get("c3", "s3"))
        VoicePeerVideoControlState.clear("c3", "s3")
    }

    /** V10: the next call starts clean; a clear for the earlier call does not touch the new one. */
    @Test fun nextCallStartsOffAndClearIsScoped() {
        VoicePeerVideoControlState.set("c4", "s4", true)
        VoicePeerVideoControlState.set("c5", "s5", false)
        assertFalse(VoicePeerVideoControlState.get("c4", "s4"))
        VoicePeerVideoControlState.set("c5", "s5", true)
        VoicePeerVideoControlState.clear("c4", "s4")
        assertTrue(VoicePeerVideoControlState.get("c5", "s5"))
        VoicePeerVideoControlState.clear("c5", "s5")
    }
}
