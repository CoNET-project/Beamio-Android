package com.beamio.app

import org.junit.Assert.*
import org.junit.Test

class VoiceV4ReceiveWindowTest {
    @Test fun precheckDoesNotConsumeSequenceBeforeSignatureValidation() {
        val window = VoiceV4ReceiveWindow()
        assertTrue(window.mayAdmit(0))
        assertTrue(window.mayAdmit(0))
        assertTrue(window.admit(0))
        assertFalse(window.mayAdmit(0))
        assertTrue(window.admit(64))
        assertTrue(window.mayAdmit(1))
        assertFalse(window.mayAdmit(0))
        assertFalse(window.mayAdmit(0xffff_ffffL))
    }
}
