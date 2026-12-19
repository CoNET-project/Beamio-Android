package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingCallTitleTest {
    private val addr = "0x1111111111111111111111111111111111111111"

    @Test fun titleIsTheVerifiedShortAddress() {
        val t = IncomingCallTitle.title(addr)
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), t)
        assertTrue(t.isNotBlank())
    }

    @Test fun noVerifiedAddressGivesNoTitle() {
        assertEquals("", IncomingCallTitle.title(""))
        assertEquals("", IncomingCallTitle.title("   "))
    }

    @Test fun claimedTagIsSecondaryAndLabelledNeverTheTitle() {
        val tag = "Alice"
        assertEquals("Alice（未核验）", IncomingCallTitle.secondary(tag))
        assertFalse(IncomingCallTitle.title(addr).contains(tag))
    }

    @Test fun blankTagGivesNoSecondaryLine() {
        assertNull(IncomingCallTitle.secondary(""))
        assertNull(IncomingCallTitle.secondary("  "))
    }

    // vc202 F: the verified exact-address tag becomes the title only for a call that still rings.

    @Test fun verifiedTagArrivalUpdatesTheTitle() {
        val call = "vc202-r9-call"; val sess = "vc202-r9-sess"
        VerifiedCallerRegistry.put(call, sess, addr)
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.forCall(call, sess))
        assertTrue(IncomingCallTitle.adoptVerifiedTag(call, sess, "verifiedtag", stillRinging = true))
        assertEquals("verifiedtag", IncomingCallTitle.forCall(call, sess))
        VerifiedCallerRegistry.remove(call, sess)
    }

    @Test fun unverifiedTagNeverBecomesTheTitle() {
        val call = "vc202-n3-call"; val sess = "vc202-n3-sess"
        VerifiedCallerRegistry.put(call, sess, addr)
        // a claimed tag from the push payload only ever reaches the labelled secondary line
        assertEquals("claimedtag（未核验）", IncomingCallTitle.secondary("claimedtag"))
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.forCall(call, sess))
        assertFalse(IncomingCallTitle.adoptVerifiedTag(call, sess, "", stillRinging = true))
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.forCall(call, sess))
        VerifiedCallerRegistry.remove(call, sess)
    }

    @Test fun tagLookupAfterTheCallEndedNeverUpdatesTheTitle() {
        val call = "vc202-n4-call"; val sess = "vc202-n4-sess"
        VerifiedCallerRegistry.put(call, sess, addr)
        assertFalse(IncomingCallTitle.adoptVerifiedTag(call, sess, "lateTag", stillRinging = false))
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.forCall(call, sess))
        VerifiedCallerRegistry.remove(call, sess)
    }
}
