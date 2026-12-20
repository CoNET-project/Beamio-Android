package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Outgoing dial: the page keeps and fills in the verified peer tag. Synthetic addresses and tags only.
class OutgoingCallTagTest {
    private val peer = "0x5555555555555555555555555555555555555555"
    private val peerB = "0x6666666666666666666666666666666666666666"
    private val peerMixed = "0xabcdef0123456789abcdef0123456789abcdef01"
    private val call = "oct-call-a"
    private val sess = "oct-sess-a"

    private fun reset() = InCallScreenModel.end()

    private fun title(): String = InCallScreenModel.titleLine("fallback")

    private fun source(path: String): String = File("src/main/java/com/beamio/app/$path").readText()

    // Same order as the dial override in MainActivity: read the prepared tag, cancel the prepared screen,
    // begin the call, write the kept tag back, then present (which begins again with an empty tag).
    private fun dialLikeMainActivity(prepareId: String, callId: String, sessionId: String, address: String) {
        val kept = InCallScreenModel.preparedTagFor(address)
        InCallScreenModel.cancelPrepared(prepareId)
        InCallScreenModel.beginOutgoing(callId, sessionId, address)
        if (kept.isNotBlank()) InCallScreenModel.updateVerifiedIdentity(callId, sessionId, kept, address)
        InCallScreenModel.begin(callId, sessionId, "", address, presentImmediately = true)
    }

    // ---- the prepared tag survives the dial ----

    @Test fun preparedTagSurvivesTheDialAndThePresent() {
        reset()
        InCallScreenModel.beginPrepared("oct-prep-1", peer)
        assertTrue(InCallScreenModel.updateVerifiedIdentity("", "", "@oct-a", peer))
        dialLikeMainActivity("oct-prep-1", call, sess, peer)
        assertEquals("@oct-a", InCallScreenModel.snapshot().tag)
        assertEquals("@oct-a", title())
        reset()
    }

    // A lookup that returns after the dial writes the tag onto the same call, by call id and session id.
    @Test fun lateLookupAfterTheDialWritesTheTag() {
        reset()
        InCallScreenModel.beginPrepared("oct-prep-2", peer)
        dialLikeMainActivity("oct-prep-2", call, sess, peer)
        assertEquals("", InCallScreenModel.snapshot().tag)
        assertEquals(peer, InCallScreenModel.snapshot().address)
        assertTrue(InCallScreenModel.updateVerifiedIdentity(call, sess, "@oct-a", peer))
        assertEquals("@oct-a", title())
        reset()
    }

    // ---- connect, timer and repaint keep the tag ----

    @Test fun answerKeepsTheTagAndTheTimer() {
        reset()
        InCallScreenModel.beginOutgoing(call, sess, peer)
        assertTrue(InCallScreenModel.updateVerifiedIdentity(call, sess, "@oct-a", peer))
        assertTrue(InCallScreenModel.markConnected(call, sess))
        val answeredAt = InCallScreenModel.snapshot().answeredAtMs
        assertTrue(answeredAt > 0L)
        // An empty merge after answer must not clear the tag and must not restart the timer.
        assertFalse(InCallScreenModel.updateVerifiedIdentity(call, sess, "", peer))
        assertEquals("@oct-a", InCallScreenModel.snapshot().tag)
        assertEquals(answeredAt, InCallScreenModel.snapshot().answeredAtMs)
        reset()
    }

    @Test fun aTagThatArrivesAfterAnswerIsShownAndTheTimerIsUnchanged() {
        reset()
        InCallScreenModel.beginOutgoing(call, sess, peer)
        assertTrue(InCallScreenModel.markConnected(call, sess))
        val answeredAt = InCallScreenModel.snapshot().answeredAtMs
        assertTrue(InCallScreenModel.updateVerifiedIdentity(call, sess, "@oct-a", peer))
        assertEquals("@oct-a", title())
        assertEquals(answeredAt, InCallScreenModel.snapshot().answeredAtMs)
        reset()
    }

    @Test fun rebuildFromTheSnapshotKeepsTheTag() {
        reset()
        InCallScreenModel.beginOutgoing(call, sess, peer)
        assertTrue(InCallScreenModel.updateVerifiedIdentity(call, sess, "@oct-a", peer))
        assertTrue(InCallScreenModel.markConnected(call, sess))
        val snap = InCallScreenModel.snapshot()
        InCallScreenModel.begin(snap.callId, snap.sessionId, snap.tag, snap.address, presentImmediately = true)
        assertEquals("@oct-a", InCallScreenModel.snapshot().tag)
        InCallScreenModel.begin(snap.callId, snap.sessionId, "", snap.address, presentImmediately = true)
        assertEquals("@oct-a", InCallScreenModel.snapshot().tag)
        assertEquals(snap.answeredAtMs, InCallScreenModel.snapshot().answeredAtMs)
        reset()
    }

    // ---- no tag: short address, never an empty title and never a bare "@" ----

    @Test fun withoutATagTheTitleFallsBackToTheShortAddress() {
        reset()
        InCallScreenModel.beginOutgoing(call, sess, peer)
        val shown = title()
        assertEquals(BeamioVoiceOfferIdentity.shortAddress(peer), shown)
        assertFalse(shown.isBlank())
        assertFalse(shown.contains("@"))
        reset()
    }

    // ---- stale and foreign writes ----

    @Test fun aLateTagForAnEarlierPeerIsRefusedOnTheNextPreparedScreen() {
        reset()
        InCallScreenModel.beginPrepared("oct-prep-a", peer)
        InCallScreenModel.beginPrepared("oct-prep-b", peerB)
        assertFalse(InCallScreenModel.updateVerifiedIdentity("", "", "@oct-a", peer))
        assertEquals("", InCallScreenModel.snapshot().tag)
        assertEquals(peerB, InCallScreenModel.snapshot().address)
        assertTrue(InCallScreenModel.updateVerifiedIdentity("", "", "@oct-b", peerB))
        assertEquals("@oct-b", InCallScreenModel.snapshot().tag)
        assertEquals(peerB, InCallScreenModel.snapshot().address)
        reset()
    }

    @Test fun aWriteForTheSamePeerInAnotherCaseIsAccepted() {
        reset()
        InCallScreenModel.beginPrepared("oct-prep-c", peerMixed)
        val upper = "0x" + peerMixed.removePrefix("0x").uppercase()
        assertTrue(InCallScreenModel.updateVerifiedIdentity("", "", "@oct-a", upper))
        assertEquals("@oct-a", InCallScreenModel.snapshot().tag)
        reset()
    }

    @Test fun preparedTagForReturnsNothingOutsideTheSamePreparedPeer() {
        reset()
        InCallScreenModel.beginPrepared("oct-prep-d", peer)
        assertTrue(InCallScreenModel.updateVerifiedIdentity("", "", "@oct-a", peer))
        assertEquals("@oct-a", InCallScreenModel.preparedTagFor(peer))
        assertEquals("", InCallScreenModel.preparedTagFor(peerB))
        assertEquals("", InCallScreenModel.preparedTagFor(""))
        InCallScreenModel.end()
        assertEquals("", InCallScreenModel.preparedTagFor(peer))
        assertTrue(InCallScreenModel.beginIncomingConnecting(call, sess, peer, "@oct-a"))
        assertEquals("", InCallScreenModel.preparedTagFor(peer))
        reset()
    }

    @Test fun lateWritesAfterTheEndOrAfterAnotherCallAreRefused() {
        reset()
        InCallScreenModel.beginPrepared("oct-prep-e", peer)
        InCallScreenModel.end()
        assertFalse(InCallScreenModel.updateVerifiedIdentity("", "", "@oct-a", peer))
        assertEquals("", InCallScreenModel.snapshot().tag)

        InCallScreenModel.beginOutgoing(call, sess, peer)
        InCallScreenModel.beginOutgoing("oct-call-b", "oct-sess-b", peerB)
        assertFalse(InCallScreenModel.updateVerifiedIdentity(call, sess, "@oct-a", peer))
        assertEquals("", InCallScreenModel.snapshot().tag)
        assertEquals(peerB, InCallScreenModel.snapshot().address)
        reset()
    }

    // ---- source assertions on the dial override (the behaviour tests above re-walk the order) ----

    private fun dialBody(): String = source("MainActivity.kt")
        .substringAfter("override fun dial(call: VoiceV4BridgeLedger.Call, peer: String, prepareId: String) {")
        .substringBefore("override fun promote(call: VoiceV4BridgeLedger.Call")

    @Test fun dialOrderIsReadCancelBeginWriteBackPresentThenLookup() {
        val body = dialBody()
        val steps = listOf(
            "InCallScreenModel.preparedTagFor(peer)",
            "InCallScreenModel.cancelPrepared(prepareId)",
            "InCallScreenModel.beginOutgoing(call.callId, call.sessionId, peer)",
            "InCallScreenModel.updateVerifiedIdentity(call.callId, call.sessionId, keptTag, peer)",
            "InCallActivity.present(this@MainActivity, call.callId, call.sessionId, \"\", peer)",
            "Thread {",
            "BeamioCallerAvatarStore.tagFor(appContext, peer)",
            "BeamioVoiceOfferIdentity.fetchExactTag(peer)",
            "InCallActivity.refreshIdentityIfShowing(call.callId, call.sessionId, tag, peer)",
        )
        var at = -1
        for (step in steps) {
            val found = body.indexOf(step)
            assertTrue("dial is missing: $step", found >= 0)
            assertTrue("dial step out of order: $step", found > at)
            at = found
        }
    }

    @Test fun localTagIsReadBeforeTheNetworkLookupAndOnlyThenFetched() {
        val body = dialBody()
        val thread = body.indexOf("Thread {")
        val local = body.indexOf("BeamioCallerAvatarStore.tagFor(appContext, peer)")
        val network = body.indexOf("BeamioVoiceOfferIdentity.fetchExactTag(peer)")
        assertTrue("lookup must run inside the background thread", thread >= 0 && local > thread)
        assertTrue("the network lookup must come after the local read", network > local)
        assertTrue("the network lookup runs only when no local tag is held", body.contains("local.ifBlank {"))
    }

    @Test fun mainThreadRechecksCallAccountAndPeerBeforeTheRefresh() {
        val body = dialBody()
        val thread = body.indexOf("Thread {")
        val refresh = body.indexOf("InCallActivity.refreshIdentityIfShowing(call.callId, call.sessionId, tag, peer)")
        assertTrue(thread >= 0 && refresh > thread)
        val back = body.substring(thread, refresh)
        assertTrue("result must be applied on the main thread", back.contains("mainHandler.post {"))
        assertTrue("same call", back.contains("voiceV4.identity(call.callId, call.sessionId) != call) return@post"))
        assertTrue("same account", back.contains("voiceV4Account() != call.eoa) return@post"))
        assertTrue("same peer", back.contains("InCallScreenModel.snapshot().address.equals(peer, ignoreCase = true)) return@post"))
    }

    @Test fun dialKeepsItsEntryCheckWritesNoRegistryAndKeepsTheBeamioName() {
        val body = dialBody()
        assertTrue(body.contains("if (voiceV4.identity(call.callId, call.sessionId) != call || voiceV4Account() != call.eoa) return@post"))
        assertFalse("the dial must not write the verified caller registry", body.contains("VerifiedCallerRegistry"))
        assertTrue(body.contains("BeamioTelecomService.startOutgoing(this@MainActivity, call.callId, \"Beamio\", call.sessionId)"))
    }

    @Test fun identityLogsRecordOnlySetOrNone() {
        for (file in listOf("InCallScreenModel.kt", "InCallActivity.kt", "MainActivity.kt")) {
            assertFalse("$file still logs a tag value", source(file).contains("ifBlank { \"-\" }"))
        }
        assertEquals(2, source("InCallScreenModel.kt").split("\"none\" else \"set\"").size - 1)
        assertEquals(1, source("InCallActivity.kt").split("\"none\" else \"set\"").size - 1)
    }
}
