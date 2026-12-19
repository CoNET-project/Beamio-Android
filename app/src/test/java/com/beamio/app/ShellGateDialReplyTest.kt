package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** ACC-VC201-IMPL I2: a gate-refused prepareSystemCall with a prepareId is failed back to the page with callDialerFailed. */
class ShellGateDialReplyTest {
    @Test fun gateHitWithPrepareIdReturnsIt() {
        assertEquals("p-1", ShellGateDialReply.prepareIdToFail("prepareSystemCall", "no_key", " p-1 "))
    }

    @Test fun blankOrMissingPrepareIdReturnsNull() {
        assertNull(ShellGateDialReply.prepareIdToFail("prepareSystemCall", "no_key", ""))
        assertNull(ShellGateDialReply.prepareIdToFail("prepareSystemCall", "no_key", "   "))
        assertNull(ShellGateDialReply.prepareIdToFail("prepareSystemCall", "no_key", null))
    }

    @Test fun otherActionReturnsNull() {
        assertNull(ShellGateDialReply.prepareIdToFail("startSystemCall", "no_key", "p-1"))
    }

    @Test fun noGateReturnsNull() {
        assertNull(ShellGateDialReply.prepareIdToFail("prepareSystemCall", null, "p-1"))
    }
}
