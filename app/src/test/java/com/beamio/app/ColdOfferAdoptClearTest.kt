package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The cold slot lets a call go only when the host session holds that exact call, and loses no tapped answer. */
class ColdOfferAdoptClearTest {
    private val account = "0x" + "a".repeat(40)
    private val caller = "0x" + "b".repeat(40)
    private val deadline = 60_000L

    private fun slot(rung: Boolean = true) = VoiceV4ColdOfferSlot().apply {
        val offer = JSONObject().put("callId", "c1").put("sessionId", "s1").put("from", caller)
        assertTrue(offer(VoiceV4ColdOfferSlot.body(offer, account), deadline) { true })
        if (rung) markRung("c1", "s1")
    }

    @Test fun releaseEmptiesTheSlotForTheExactCall() {
        val slot = slot()
        assertEquals(false, slot.releaseToHost("c1", "s1"))
        assertFalse(slot.owns("c1", "s1"))
        assertNull(slot.snapshot(account, 1L))
        assertNull(slot.peerFor("c1", "s1"))
        assertEquals(VoiceV4ColdOfferSlot.Answer.NOT_PENDING, slot.answer("c1", "s1", account, 1L, ended = false))
        assertNull("a second release finds nothing", slot.releaseToHost("c1", "s1"))
    }

    @Test fun anotherCallOrSessionReleasesNothing() {
        val slot = slot()
        assertNull(slot.releaseToHost("c2", "s1"))
        assertNull(slot.releaseToHost("c1", "s2"))
        assertNull("the session id alone is not the pair", slot.releaseToHost("s1", "s1"))
        assertNotNull(slot.snapshot(account, 1L))
    }

    /** The page may take the call over before the slot's ring was posted: the ring must still find the call. */
    @Test fun aCallThatHasNotRungStaysUntilItRings() {
        val slot = slot(rung = false)
        assertNull(slot.releaseToHost("c1", "s1"))
        assertTrue(slot.canRing("c1", "s1", account, 1L))
        slot.markRung("c2", "s2")
        assertNull(slot.releaseToHost("c1", "s1"))
        slot.markRung("c1", "s1")
        assertEquals(false, slot.releaseToHost("c1", "s1"))
    }

    @Test fun anAnswerTappedBeforeTheReleaseIsHandedOver() {
        val slot = slot()
        assertEquals(VoiceV4ColdOfferSlot.Answer.ACCEPTED, slot.answer("c1", "s1", account, 1L, ended = false))
        assertEquals("the tapped answer must go to the host", true, slot.releaseToHost("c1", "s1"))
        assertNull(slot.takeUnadoptedAnswer(account, deadline))
    }

    @Test fun aNewCallFitsAfterTheRelease() {
        val slot = slot()
        slot.releaseToHost("c1", "s1")
        val next = JSONObject().put("callId", "c2").put("sessionId", "s2").put("from", caller)
        assertTrue(slot.offer(VoiceV4ColdOfferSlot.body(next, account), deadline) { true })
        assertNull("a new call has not rung yet", slot.releaseToHost("c2", "s2"))
    }

    private val activity = File("src/main/java/com/beamio/app/MainActivity.kt").readText()

    /** Both refusals return before the release; the accepted takeover always reaches it. */
    @Test fun aRefusedTakeoverKeepsTheSlotAndAnAcceptedOneReleasesIt() {
        val adopt = activity.substringAfter("private fun adoptVoiceV4ColdOffer() {").substringBefore("\n    }\n")
        val incoming = adopt.indexOf("val adoptError = voiceV4.incoming(body)")
        val notReady = adopt.indexOf("if (adoptError == \"runtime_unavailable\") {")
        val refused = adopt.indexOf("if (adoptError != null) {")
        val release = adopt.indexOf("mainHandler.post { releaseAdoptedColdOffer(callId, sessionId) }")
        val unanswered = adopt.indexOf("if (!answered || voiceV4.answerWaiting(callId, sessionId)) return")
        assertTrue("order incoming, not ready, refused, release, unanswered return",
            incoming in 0 until notReady && notReady < refused && refused < release && release < unanswered)
        assertTrue(adopt.substring(notReady, refused).contains("return"))
        assertTrue(adopt.substring(refused, release).contains("            return\n        }"))
        assertFalse("a refused takeover must not clear the slot", adopt.contains("VoiceV4ColdOffer.clear("))
        assertEquals(2, activity.split("releaseAdoptedColdOffer(").size - 1)
    }

    /** The released answer continues in the host unless the host already registered it; another owner releases nothing. */
    @Test fun theReleaseRegistersATappedAnswerOnce() {
        val release = activity.substringAfter("private fun releaseAdoptedColdOffer(").substringBefore("\n    }\n")
        val owner = release.indexOf("if (!voiceV4.owns(callId, sessionId)) return")
        val taken = release.indexOf("VoiceV4ColdOffer.releaseToHost(callId, sessionId) ?: return")
        val once = release.indexOf("if (!tapped || voiceV4.answerRegistered(callId, sessionId)) return")
        val answer = release.indexOf("if (voiceV4.systemAnswer(callId, sessionId)) afterAnswerRegistered(callId, sessionId)")
        assertTrue(owner in 0 until taken && taken < once && once < answer)
        val hot = activity.substringAfter("VoiceV4ColdOfferSlot.Answer.NOT_PENDING -> {")
            .substringBefore("VoiceV4ColdOfferSlot.Answer.DUPLICATE -> Unit")
        assertTrue("a repeated tap of a registered answer must do nothing",
            hot.contains("!activity.voiceV4.answerRegistered(callId, sessionId)"))
    }

    /** The prepared decline outlives the release (the call still rings) and goes with the call. */
    @Test fun thePreparedDeclineStaysUntilTheCallEnds() {
        val cold = File("src/main/java/com/beamio/app/VoiceV4ColdOffer.kt").readText()
        val line = cold.lines().single { it.contains("fun releaseToHost(") && it.contains("slot.releaseToHost(") }
        assertFalse(line.contains("forget"))
        val disconnect = activity.substringAfter("override fun disconnectTelecom(").substringBefore("\n            }")
        assertTrue(disconnect.contains("VoiceV4PreconnectRejects.forget(call.callId, call.sessionId)"))
        val retain = cold.substringAfter("private fun retain(").substringBefore("main.postDelayed")
        val rung = retain.indexOf("slot.markRung(callId, sessionId)")
        assertTrue(rung > retain.indexOf("BeamioTelecomService.reportIncoming("))
        assertTrue(rung in 0 until retain.indexOf("MainActivity.adoptColdVoiceV4()"))
    }
}
