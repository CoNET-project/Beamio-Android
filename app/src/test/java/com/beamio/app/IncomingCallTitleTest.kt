package com.beamio.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingCallTitleTest {
    private val addr = "0x1111111111111111111111111111111111111111"
    private val generic = "Beamio"

    /** The label exactly as the device resolves it, from the real resource file of the language. */
    private fun label(resDir: String): (String) -> String {
        val xml = File("src/main/res/$resDir/strings.xml").readText()
        val format = Regex("<string name=\"incoming_call_claimed_tag_unverified\">(.*?)</string>")
            .find(xml)!!.groupValues[1]
        return { String.format(format, it) }
    }

    private val en get() = label("values")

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
        assertEquals("Alice (Unverified)", IncomingCallTitle.secondary(tag, "", en))
        assertFalse(IncomingCallTitle.title(addr).contains(tag))
    }

    @Test fun blankTagGivesNoSecondaryLine() {
        assertNull(IncomingCallTitle.secondary("", "", en))
        assertNull(IncomingCallTitle.secondary("  ", "", en))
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
        assertEquals("claimedtag (Unverified)", IncomingCallTitle.secondary("claimedtag", "", en))
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.forCall(call, sess))
        assertFalse(IncomingCallTitle.adoptVerifiedTag(call, sess, "", stillRinging = true))
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.forCall(call, sess))
        VerifiedCallerRegistry.remove(call, sess)
    }

    // H43: the unverified wording comes from the resources of each language; the verified tag is never labelled.

    @Test fun unverifiedLabelFollowsTheLanguage() {
        assertEquals("@alice (Unverified)", IncomingCallTitle.secondary("@alice", "", label("values")))
        assertEquals("@alice（未核验）", IncomingCallTitle.secondary("@alice", "", label("values-zh")))
        val source = File("src/main/java/com/beamio/app/IncomingCallTitle.kt").readText()
        assertFalse(source.contains("未核验"))
    }

    @Test fun verifiedTagIsNeverRepeatedAsAnUnverifiedClaim() {
        assertNull(IncomingCallTitle.secondary("@alice", "@alice", en))
        assertNull(IncomingCallTitle.secondary("Alice", "@alice", en))
        assertEquals("@mallory (Unverified)", IncomingCallTitle.secondary("@mallory", "@alice", en))
    }

    @Test fun lateVerificationMovesOnlyThisSessionToTheVerifiedTag() {
        val call = "h43-a-call"; val sess = "h43-a-sess"
        val other = "h43-b-call"; val otherSess = "h43-b-sess"
        val otherAddr = "0x2222222222222222222222222222222222222222"
        VerifiedCallerRegistry.put(call, sess, addr)
        VerifiedCallerRegistry.put(other, otherSess, otherAddr)
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.mainTitle(call, sess, addr, generic))
        assertTrue(IncomingCallTitle.adoptVerifiedTag(call, sess, "@alice", stillRinging = true))
        assertEquals("@alice", IncomingCallTitle.mainTitle(call, sess, addr, generic))
        assertEquals(
            BeamioVoiceOfferIdentity.shortAddress(otherAddr),
            IncomingCallTitle.mainTitle(other, otherSess, otherAddr, generic),
        )
        assertNull(IncomingCallTitle.secondary("@alice", VerifiedCallerRegistry.tagFor(call, sess), en))
        assertEquals(
            "@alice (Unverified)",
            IncomingCallTitle.secondary("@alice", VerifiedCallerRegistry.tagFor(other, otherSess), en),
        )
        VerifiedCallerRegistry.remove(call, sess)
        VerifiedCallerRegistry.remove(other, otherSess)
    }

    @Test fun claimedTagNeverReachesTheMainTitle() {
        val call = "h43-c-call"; val sess = "h43-c-sess"
        assertEquals(generic, IncomingCallTitle.mainTitle(call, sess, "", generic))
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.mainTitle(call, sess, addr, generic))
    }

    // H43 B1: the by-address lookup can land before the verified-tag refresh of the same call.

    @Test fun lookupThatLandsFirstBecomesTheTitleNotAClaim() {
        val call = "h43-d-call"; val sess = "h43-d-sess"
        VerifiedCallerRegistry.put(call, sess, addr)
        assertTrue(IncomingCallTitle.adoptLookedUp(call, sess, addr, "@alice", stillRinging = true))
        assertEquals("@alice", IncomingCallTitle.mainTitle(call, sess, addr, generic))
        // The notification then passes the same looked-up tag as claimedTag: it must not be labelled.
        assertNull(IncomingCallTitle.secondary("@alice", VerifiedCallerRegistry.tagFor(call, sess), en))
        // The verified-tag refresh that arrives afterwards leaves the same title.
        IncomingCallTitle.adoptVerifiedTag(call, sess, "@alice", stillRinging = true)
        assertEquals("@alice", IncomingCallTitle.forCall(call, sess))
        VerifiedCallerRegistry.remove(call, sess)
    }

    @Test fun lookupForAnotherAddressOrAnUnverifiedOrSettledCallIsNotAdopted() {
        val call = "h43-e-call"; val sess = "h43-e-sess"
        assertFalse(IncomingCallTitle.adoptLookedUp(call, sess, addr, "@alice", stillRinging = true))
        VerifiedCallerRegistry.put(call, sess, addr)
        val other = "0x2222222222222222222222222222222222222222"
        assertFalse(IncomingCallTitle.adoptLookedUp(call, sess, other, "@mallory", stillRinging = true))
        assertFalse(IncomingCallTitle.adoptLookedUp(call, sess, addr, "@alice", stillRinging = false))
        assertEquals("", VerifiedCallerRegistry.tagFor(call, sess))
        VerifiedCallerRegistry.remove(call, sess)
    }

    @Test fun serviceAdoptsTheLookupBeforeItRepaintsTheNotification() {
        val lookup = File("src/main/java/com/beamio/app/BeamioTelecomService.kt").readText()
            .substringAfter("private fun scheduleBeamioTagLookup(").substringBefore("private fun fetchBeamioTag(")
        val adopt = lookup.indexOf("IncomingCallTitle.adoptLookedUp(callId, sessionId, address, lookedUp,")
        val repaint = lookup.indexOf("showIncomingCallNotification(")
        assertTrue(adopt >= 0 && repaint > adopt)
    }

    /** Both title entries: the notification labels only real claims; the incoming page keeps the product top line. */
    @Test fun bothEntriesUseTheSharedTitleRule() {
        val page = File("src/main/java/com/beamio/app/IncomingCallActivity.kt").readText()
            .substringAfter("fun updateShownCaller(").substringBefore("private fun titlePresent(")
        assertTrue(page.contains("IncomingCallTitle.mainTitle(callId, sessionId, peerAddress,"))
        assertFalse(page.contains("IncomingCallTitle.secondary("))
        val topLine = page.substringAfter("R.id.incoming_call_product_line)?.text =").substringBefore("activity.bindWarning")
        assertEquals("activity.getString(R.string.incoming_call_glass_subtitle)", topLine.trim())
        val service = File("src/main/java/com/beamio/app/BeamioTelecomService.kt").readText()
        assertTrue(service.contains("IncomingCallTitle.secondary(claimedTag, VerifiedCallerRegistry.tagFor(callId, sessionId))"))
        assertTrue(service.contains("R.string.incoming_call_claimed_tag_unverified"))
    }

    @Test fun tagLookupAfterTheCallEndedNeverUpdatesTheTitle() {
        val call = "vc202-n4-call"; val sess = "vc202-n4-sess"
        VerifiedCallerRegistry.put(call, sess, addr)
        assertFalse(IncomingCallTitle.adoptVerifiedTag(call, sess, "lateTag", stillRinging = false))
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(addr), IncomingCallTitle.forCall(call, sess))
        VerifiedCallerRegistry.remove(call, sess)
    }
}
