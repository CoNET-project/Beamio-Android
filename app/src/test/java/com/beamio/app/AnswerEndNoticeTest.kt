package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Offline rules for the caller notice after a failed answer.
 * Pair matching is a pure function. The host-managed skip is a shape assertion on MainActivity.endAnswerExplicitly.
 * Duplicate-send dedupe is covered by CallerUnadoptedNoticeTest.
 */
class AnswerEndNoticeTest {

    private fun offer(callId: String, sessionId: String) = JSONObject()
        .put("callId", callId).put("sessionId", sessionId)
        .put("from", "0x2222222222222222222222222222222222222222")
        .put("to", "0x1111111111111111111111111111111111111111")

    @Test fun currentCallOfferIsUsed() {
        val held = offer("c-now", "s-now")
        assertSame(held, AnswerEndNotice.offerOf(listOf(null, held, null), "c-now", "s-now"))
    }

    @Test fun otherCallOfferInColdSlotIsNeverUsed() {
        val other = offer("c-other", "s-other")
        assertNull(AnswerEndNotice.offerOf(listOf(null, null, other), "c-now", "s-now"))
    }

    @Test fun sessionOnlyMatchIsRejected() {
        val sameSession = offer("c-other", "s-now")
        assertNull(AnswerEndNotice.offerOf(listOf(sameSession), "c-now", "s-now"))
    }

    @Test fun noCandidateGivesNoNotice() {
        assertNull(AnswerEndNotice.offerOf(listOf(null, null), "c-now", "s-now"))
    }

    @Test fun blankIdentifiersGiveNoNotice() {
        val held = offer("", "")
        assertNull(AnswerEndNotice.offerOf(listOf(held), "", ""))
    }

    private val activity = File("src/main/java/com/beamio/app/MainActivity.kt").readText()

    /** A host-managed call is skipped by hostEnded, which is read before failAnswer; the notice runs only when hostEnded is false. */
    @Test fun hostManagedCallIsSkippedBeforeFailAnswer() {
        val body = activity.substringAfter("private fun endAnswerExplicitly(").substringBefore("\n    }\n")
        val hostEnded = body.indexOf("val hostEnded = managesVoiceV4(callId, sessionId) || voiceV4.hasTerminated(callId, sessionId)")
        val fail = body.indexOf("voiceV4.failAnswer(callId, sessionId, failure)")
        assertTrue(hostEnded >= 0)
        assertTrue(fail > hostEnded)
        assertTrue(body.contains("if (!hostEnded) callerOffer?.let"))
    }
}
