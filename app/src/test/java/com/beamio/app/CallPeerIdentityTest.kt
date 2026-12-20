package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Call-page identity for the verified incoming caller. Synthetic values only.
// Source of truth: VerifiedCallerRegistry (written only after the offer is verified). The page writes go through
// InCallScreenModel.identityPairMatches, so an identity for another call pair is refused.
class CallPeerIdentityTest {
    private val peer = "0x3333333333333333333333333333333333333333"
    private val other = "0x4444444444444444444444444444444444444444"
    private val call = "cpi-a-call"
    private val sess = "cpi-a-sess"

    private fun reset() {
        InCallScreenModel.end()
        VerifiedCallerRegistry.remove(call, sess)
    }

    private fun source(path: String): String = File("src/main/java/com/beamio/app/$path").readText()

    // ---- registry: verified address only (regression guard, product code) ----

    @Test fun registryKeepsOnlyAVerifiedAddress() {
        reset()
        VerifiedCallerRegistry.put(call, sess, "not-an-address")
        assertEquals("", VerifiedCallerRegistry.addressFor(call, sess))
        VerifiedCallerRegistry.put(call, sess, peer.uppercase().replaceFirst("0X", "0x"))
        assertEquals(peer, VerifiedCallerRegistry.addressFor(call, sess))
        VerifiedCallerRegistry.remove(call, sess)
        assertEquals("", VerifiedCallerRegistry.addressFor(call, sess))
    }

    // ---- page state: connecting, title, merge (real InCallScreenModel functions) ----

    @Test fun answerCarriesTheVerifiedTagIntoThePage() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, "@cpi"))
        assertEquals("@cpi", InCallScreenModel.titleLine())
    }

    @Test fun answerWithoutTagShowsTheShortAddress() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, ""))
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(peer), InCallScreenModel.titleLine())
    }

    @Test fun answerWithoutAnyIdentityKeepsTheFallbackTitle() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, "", ""))
        assertEquals("Beamio call", InCallScreenModel.titleLine())
    }

    @Test fun alreadyMatchedAnswerGetsIdentityAndKeepsTheTimer() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, "", ""))
        assertTrue(InCallScreenModel.markConnected(call))
        val answeredAt = InCallScreenModel.snapshot().answeredAtMs
        assertFalse(InCallScreenModel.beginIncomingConnecting(call, sess, peer, "@cpi"))
        assertEquals(peer, InCallScreenModel.snapshot().address)
        assertEquals("@cpi", InCallScreenModel.snapshot().tag)
        assertEquals(answeredAt, InCallScreenModel.snapshot().answeredAtMs)
        assertTrue(InCallScreenModel.isConnected())
        reset()
    }

    @Test fun pairRefusesASecondSessionOnTheSameCall() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, ""))
        assertFalse(InCallScreenModel.identityPairMatches(call, "cpi-other-sess"))
        reset()
    }

    @Test fun pairAcceptsTheSameSessionUnderAnotherCallId() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, ""))
        assertTrue(InCallScreenModel.identityPairMatches("cpi-b-call", sess))
        reset()
    }

    @Test fun pairRefusesAnotherCall() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, ""))
        assertFalse(InCallScreenModel.identityPairMatches("cpi-b-call", "cpi-b-sess"))
        reset()
    }

    @Test fun lateTagForAnotherPairIsRefused() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, "", ""))
        assertFalse(InCallScreenModel.updateVerifiedIdentity(call, "cpi-other-sess", "@x", other))
        assertEquals("", InCallScreenModel.snapshot().tag)
        assertEquals("", InCallScreenModel.snapshot().address)
        reset()
    }

    @Test fun laterTagForTheSamePairIsAdded() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, ""))
        assertTrue(InCallScreenModel.updateVerifiedIdentity(call, sess, "@cpi", ""))
        assertEquals("@cpi", InCallScreenModel.titleLine())
        reset()
    }

    @Test fun emptyValuesDoNotClearAnExistingIdentity() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, "@cpi"))
        assertFalse(InCallScreenModel.updateVerifiedIdentity(call, sess, "", ""))
        assertEquals("@cpi", InCallScreenModel.titleLine())
        reset()
    }

    @Test fun endedCallRefusesALateTag() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, ""))
        InCallScreenModel.end(call)
        assertFalse(InCallScreenModel.updateVerifiedIdentity(call, sess, "@cpi", peer))
        assertFalse(InCallScreenModel.isLive())
    }

    @Test fun outgoingDialIsUnaffectedByThePairCheck() {
        reset()
        InCallScreenModel.beginOutgoing("cpi-d-call", "", peer)
        assertTrue(InCallScreenModel.identityPairMatches("cpi-d-call", ""))
        reset()
    }

    @Test fun secondCallDoesNotCarryTheFirstCallIdentity() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, "@cpi"))
        InCallScreenModel.end(call)
        assertTrue(InCallScreenModel.beginIncomingConnecting("cpi-b-call", "cpi-b-sess", other, ""))
        assertEquals("", InCallScreenModel.snapshot().tag)
        assertEquals(other, InCallScreenModel.snapshot().address)
        reset()
    }

    // ---- source shape: where the verified identity is written and read (product text) ----

    @Test fun hotRingStoresTheVerifiedPeerBeforeReportIncoming() {
        val src = source("MainActivity.kt")
        val ring = src.substringAfter("override fun ring(call: VoiceV4BridgeLedger.Call, peer: String)")
            .substringBefore("override fun dial(")
        val store = ring.indexOf("VerifiedCallerRegistry.put(call.callId, call.sessionId, peer)")
        val report = ring.indexOf("BeamioTelecomService.reportIncoming(")
        assertTrue("hot ring must store the verified peer", store >= 0)
        assertTrue("store must come before reportIncoming", store < report)
    }

    @Test fun coldRetainStoresAfterCanRingAndBeforeReportIncoming() {
        val cold = source("VoiceV4ColdOffer.kt")
        val body = cold.substringAfter("private fun retain(").substringBefore("main.postDelayed")
        val gate = body.indexOf("slot.canRing(")
        val store = body.indexOf("VerifiedCallerRegistry.put(callId, sessionId, signer)")
        val report = body.indexOf("BeamioTelecomService.reportIncoming(")
        assertTrue("cold path must store the verified signer", store >= 0)
        assertTrue("store must come after canRing", gate in 0 until store)
        assertTrue("store must come before reportIncoming", store < report)
    }

    @Test fun endVoiceV4RemovesTheRegistryEntry() {
        val telecom = source("BeamioTelecomService.kt")
        val body = telecom.substringAfter("internal fun endVoiceV4(").substringBefore("fun end(context")
        assertTrue(body.contains("VerifiedCallerRegistry.remove(callId, sessionId)"))
    }

    @Test fun presentConnectingReadsExactSourcesFirstAndHasNoHardCodedTag() {
        val src = source("MainActivity.kt")
        val body = src.substringAfter("internal fun presentIncomingConnecting(").substringBefore("\n        }")
        assertTrue(body.contains("VoiceV4ColdOffer.peerFor(callId, sessionId)"))
        assertTrue(body.contains("peerForVoiceV4(callId, sessionId)"))
        assertTrue(body.contains("VerifiedCallerRegistry.tagFor(callId, sessionId)"))
        assertFalse("the page must not get a hard-coded empty tag", body.contains("InCallActivity.present(context, callId, sessionId, \"\", peer)"))
        assertFalse("the page tag is not read on the main thread", body.contains("BeamioCallerAvatarStore.tagFor"))
    }

    @Test fun promoteRefreshesAMatchedCallWithoutBeginning() {
        val src = source("MainActivity.kt")
        val body = src.substringAfter("override fun promote(").substringBefore("val link = VoiceV4OpusLink")
        assertFalse(body.contains("InCallScreenModel.begin(call.callId, call.sessionId, \"\", peer)"))
        assertTrue(body.contains("InCallScreenModel.updateVerifiedIdentity(call.callId, call.sessionId"))
    }

    @Test fun lateTagRefreshUsesTheDecisionAndNoOtherWriter() {
        val cold = source("VoiceV4ColdOffer.kt")
        val refresh = cold.substringAfter("internal fun refreshVerifiedTag(").substringBefore("\n    }")
        assertTrue("the late result must go through LateCallerTag.decide", refresh.contains("LateCallerTag.decide("))
        assertTrue(refresh.contains("VerifiedCallerRegistry.putTag(callId, sessionId, tag)"))
    }

    @Test fun answeredArmNeverRenotifies() {
        val cold = source("VoiceV4ColdOffer.kt")
        val refresh = cold.substringAfter("internal fun refreshVerifiedTag(").substringBefore("\n    }")
        val answered = refresh.substringAfter("LateCallerTagOutcome.ANSWERED ->").substringBefore("LateCallerTagOutcome.DROP ->")
        assertTrue(answered.isNotEmpty())
        assertFalse("the answered arm must not re-post the call notification", answered.contains("showIncomingCallNotification("))
    }

    // ---- late tag decision (pure, behavioural) ----

    private fun decide(
        ended: Boolean = false,
        pushSeen: Boolean = false,
        hostHeld: Boolean = false,
        coldHeld: Boolean = false,
        closed: Boolean = false,
        answered: Boolean = false,
    ): LateCallerTagOutcome {
        val outcome: LateCallerTagOutcome = LateCallerTag.decide(ended, pushSeen, hostHeld, coldHeld, closed, answered)
        return outcome
    }

    @Test fun lateTagWhileRingingRefreshesTheNotification() {
        assertEquals(LateCallerTagOutcome.RINGING, decide(hostHeld = true))
    }

    @Test fun lateTagAfterAnswerHeldByTheHostGoesToThePageAndRegistry() {
        assertEquals(LateCallerTagOutcome.ANSWERED, decide(hostHeld = true, closed = true, answered = true))
    }

    @Test fun lateTagAfterAnswerStillHeldByTheColdSlotIsKept() {
        assertEquals(LateCallerTagOutcome.ANSWERED, decide(coldHeld = true, closed = true, answered = true))
    }

    @Test fun lateTagAfterAnswerWithPageClosedStillLandsInTheRegistry() {
        // The page is not open yet: the decision still stores the tag, and a later present reads it back.
        val outcome = decide(coldHeld = true, closed = true, answered = true)
        assertEquals(LateCallerTagOutcome.ANSWERED, outcome)
        VerifiedCallerRegistry.remove(call, sess)
        VerifiedCallerRegistry.put(call, sess, peer)
        VerifiedCallerRegistry.putTag(call, sess, "@cpi")
        InCallScreenModel.end()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, VerifiedCallerRegistry.tagFor(call, sess)))
        assertEquals("@cpi", InCallScreenModel.titleLine())
        VerifiedCallerRegistry.remove(call, sess)
        reset()
    }

    @Test fun lateTagAfterEndIsDropped() {
        assertEquals(LateCallerTagOutcome.DROP, decide(ended = true, hostHeld = true, closed = true, answered = true))
        assertEquals(LateCallerTagOutcome.DROP, decide(ended = true, hostHeld = true, closed = true))
    }

    @Test fun lateTagAfterEndPushIsDropped() {
        assertEquals(LateCallerTagOutcome.DROP, decide(pushSeen = true, hostHeld = true))
    }

    @Test fun lateTagAfterDeclineIsDropped() {
        assertEquals(LateCallerTagOutcome.DROP, decide(hostHeld = true, closed = true, answered = false))
    }

    @Test fun lateTagForAnUnheldOtherCallIsDropped() {
        assertEquals(LateCallerTagOutcome.DROP, decide(hostHeld = false, coldHeld = false))
        assertEquals(LateCallerTagOutcome.DROP, decide(closed = true, answered = true))
    }

    // ---- prepared dial screen (empty ids) ----

    @Test fun preparedDialTakesALateTag() {
        reset()
        InCallScreenModel.beginPrepared("cpi-prep-1", peer)
        assertTrue(InCallScreenModel.updateVerifiedIdentity("", "", "@cpi", ""))
        assertEquals("@cpi", InCallScreenModel.snapshot().tag)
        InCallScreenModel.end()
    }

    @Test fun emptyIdsAreRefusedOnAScreenThatHasItsOwnIds() {
        reset()
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, ""))
        assertFalse(InCallScreenModel.updateVerifiedIdentity("", "", "@cpi", ""))
        assertEquals("", InCallScreenModel.snapshot().tag)
        reset()
    }

    @Test fun updateVerifiedIdentityUsesThePairCheck() {
        val src = source("InCallScreenModel.kt")
        val body = src.substringAfter("fun updateVerifiedIdentity(").substringBefore("val normalizedTag")
        assertTrue(body.contains("identityPairMatches(callId, sessionId)"))
        assertFalse(body.contains("if (!matches(callId, sessionId)) return false"))
    }
}
