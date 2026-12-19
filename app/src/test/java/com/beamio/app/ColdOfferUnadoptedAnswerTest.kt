package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A tapped answer the page never adopted ends locally only when its window has passed or its account differs.
 * An account that is not readable yet never ends a tapped answer before the window passes.
 */
class ColdOfferUnadoptedAnswerTest {
    private val account = "0x1111111111111111111111111111111111111111"
    private val other = "0x3333333333333333333333333333333333333333"
    private val deadline = 10_000L

    private fun offer(): JSONObject {
        val body = JSONObject().put("callId", "c1").put("sessionId", "s1").put("from", "0x2222222222222222222222222222222222222222")
        return VoiceV4ColdOfferSlot.body(body, account)
    }

    private fun slotWith(answered: Boolean): VoiceV4ColdOfferSlot {
        val slot = VoiceV4ColdOfferSlot()
        assertTrue(slot.offer(offer(), deadline) { true })
        if (answered) assertTrue(slot.answer("c1", "s1", account, 1_000L, false) == VoiceV4ColdOfferSlot.Answer.ACCEPTED)
        return slot
    }

    @Test
    fun tappedAnswerPastWindowIsTakenAndCleared() {
        val slot = slotWith(answered = true)
        val taken = slot.takeUnadoptedAnswer(account, deadline + 1)
        assertNotNull(taken)
        assertEquals("c1", taken!!.getString("callId"))
        assertEquals("s1", taken.getString("sessionId"))
        assertNull(slot.snapshot(account, deadline + 1))
    }

    /** Account briefly unreadable, window still open: nothing ends, the held answer stays for the page. */
    @Test
    fun missingAccountBeforeDeadlineEndsNothing() {
        val slot = slotWith(answered = true)
        assertNull(slot.takeUnadoptedAnswer(null, 1_000L))
        assertNotNull(slot.snapshot(account, 1_000L))
    }

    /** Account unreadable and the window has passed: ends. */
    @Test
    fun missingAccountAfterDeadlineEnds() {
        val slot = slotWith(answered = true)
        assertNotNull(slot.takeUnadoptedAnswer(null, deadline))
        assertNull(slot.snapshot(account, deadline))
    }

    /** A readable account that is not the offer's `to` ends the held answer at once. */
    @Test
    fun readableOtherAccountEndsAtOnce() {
        val slot = slotWith(answered = true)
        assertNotNull(slot.takeUnadoptedAnswer(other, 1_000L))
    }

    @Test
    fun liveTappedAnswerIsLeftForThePage() {
        val slot = slotWith(answered = true)
        assertNull(slot.takeUnadoptedAnswer(account, 1_000L))
        assertNotNull(slot.snapshot(account, 1_000L))
    }

    @Test
    fun untappedOfferIsNeverEndedHere() {
        val slot = slotWith(answered = false)
        assertNull(slot.takeUnadoptedAnswer(account, deadline + 1))
        assertNull(slot.takeUnadoptedAnswer(null, deadline + 1))
        assertTrue(slot.owns("c1", "s1"))
    }

    @Test
    fun emptySlotReturnsNothing() {
        assertNull(VoiceV4ColdOfferSlot().takeUnadoptedAnswer(account, 1_000L))
    }

    /** Busy state: the deadline ends through endHeldUnadopted → endAnswerExplicitly → endVoiceV4, which drops the Connection. */
    @Test
    fun deadlineEndPathClearsBusyThroughEndVoiceV4() {
        val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        val held = main.substringAfter("private fun endHeldUnadopted(").substringBefore("\n    }")
        assertTrue(held.contains("endAnswerExplicitly(callId, sessionId, AnswerFailure.WAIT_EXPIRED, body.optJSONObject(\"offer\"))"))
        val explicit = main.substringAfter("private fun endAnswerExplicitly(").substringBefore("\n    }")
        assertTrue(explicit.contains("BeamioTelecomService.endVoiceV4(applicationContext, callId, sessionId)"))
        val cold = File("src/main/java/com/beamio/app/VoiceV4ColdOffer.kt").readText()
        assertTrue(cold.contains("MainActivity.endExpiredUnadoptedAnswer(app)"))
        // With no account readable, the adopt path ends only through the window check, never at once.
        assertTrue(main.substringAfter("private fun adoptVoiceV4ColdOffer(").substringBefore("\n    }")
            .contains("voiceV4Account() ?: return endUnadoptedAnswer(null)"))
    }

    /** After verification the tag refreshes through the armed-identity path, off the ring path. */
    @Test
    fun verifiedTagRefreshUsesArmedIdentityPath() {
        val cold = File("src/main/java/com/beamio/app/VoiceV4ColdOffer.kt").readText()
        assertTrue(cold.contains("refreshVerifiedTag(app, callId, sessionId, signer)"))
        val body = cold.substringAfter("fun refreshVerifiedTag(").substringBefore("\n    }\n")
        assertTrue(body.contains("BeamioCallerAvatarStore.tagFor(app, caller)"))
        assertTrue(body.contains("BeamioVoiceOfferIdentity.fetchExactTag(caller)"))
        assertTrue(body.contains("IncomingCallTitle.adoptVerifiedTag(callId, sessionId, tag, ringing)"))
        assertTrue(body.contains("showIncomingCallNotification(app, callId, caller, \"\", sessionId)"))
        assertFalse(body.contains("claimedTag = tag"))
    }
}
