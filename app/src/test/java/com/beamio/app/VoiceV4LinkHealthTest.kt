package com.beamio.app

import org.junit.Assert.*
import org.junit.Test

class VoiceV4LinkHealthTest {
    @Test fun lossRequiresBothPeerSilenceAndNoAcceptedUplinkFor25Seconds() {
        val link = VoiceV4LinkHealth()
        assertFalse(link.lost(30_000L))
        link.activate(1_000L)
        assertFalse(link.lost(25_999L))
        link.noteAcceptedUplink(20_000L)
        assertFalse(link.lost(30_000L))
        link.noteAuthenticatedPeerFrame(24_000L)
        assertFalse(link.lost(44_999L))
        assertTrue(link.lost(49_000L))
        assertFalse(link.lost(50_000L))
    }

    @Test fun failedPostAndUnauthenticatedFrameCannotRefreshEitherClock() {
        val link = VoiceV4LinkHealth()
        link.activate(1_000L)
        assertTrue(link.lost(26_000L))
    }
}
