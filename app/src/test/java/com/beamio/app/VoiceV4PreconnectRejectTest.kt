package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceV4PreconnectRejectTest {
    private val callId = "a".repeat(32)
    private val sessionId = "b".repeat(32)
    private val createdAt = 1_000_000L
    private val expiresAt = createdAt + 120_000L

    private fun offer(
        callId: String = this.callId,
        sessionId: String = this.sessionId,
    ): JSONObject = JSONObject()
        .put("proto", 4)
        .put("callId", callId)
        .put("sessionId", sessionId)
        .put("from", "0x" + "c".repeat(40))
        .put("to", "0x" + "d".repeat(40))
        .put("createdAt", createdAt)
        .put("expiresAt", expiresAt)

    private val report = VoiceV4PreparedReject(
        text = "armored-report",
        localEoa = "0x" + "d".repeat(40),
        callerUserPgp = "pgp-user",
        callerRoute = "pgp-route",
    )

    /** Sender with a counting prepare and deliver, and a pause that never blocks the test. */
    private class Harness(
        val prepareResult: (String) -> VoiceV4PreparedReject? = { _ -> null },
        val deliverResults: MutableList<Boolean> = mutableListOf(),
    ) {
        val prepareReasons = mutableListOf<String>()
        var delivered = 0
        val sender = VoiceV4DeclineSender(
            prepare = { _, reason ->
                prepareReasons += reason
                prepareResult(reason)
            },
            deliver = {
                delivered += 1
                if (deliverResults.isEmpty()) true else deliverResults.removeAt(0)
            },
            pause = { _ -> },
        )
    }

    @Test fun userDeclineDeliversOneReportAndTheSecondAttemptIsDropped() {
        val h = Harness(prepareResult = { report })
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertFalse(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(1, h.delivered)
        assertEquals(listOf("declined"), h.prepareReasons)
    }

    @Test fun prelealedDeclineIsUsedOnceAndNotPreparedAgain() {
        val h = Harness(prepareResult = { report })
        h.sender.preseal(offer())
        assertEquals(listOf("declined"), h.prepareReasons)
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(1, h.delivered)
        assertEquals(1, h.prepareReasons.size)
    }

    @Test fun busyReplyIsPreparedWithBusyReasonAndIgnoresADeclineSeal() {
        val h = Harness(prepareResult = { report })
        h.sender.preseal(offer())
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.BUSY))
        assertEquals(listOf("declined", "busy"), h.prepareReasons)
        assertEquals(1, h.delivered)
    }

    @Test fun reasonOutsideTheClosedSetSendsNothing() {
        val h = Harness(prepareResult = { report })
        assertFalse(h.sender.sendOnce(offer(), "cancelled"))
        assertFalse(h.sender.sendOnce(offer(), "timeout"))
        assertEquals(0, h.prepareReasons.size)
        assertEquals(0, h.delivered)
    }

    @Test fun offerWithoutCallOrSessionIdentifiersSendsNothing() {
        val h = Harness(prepareResult = { report })
        assertFalse(h.sender.sendOnce(offer(callId = ""), VoiceV4RejectReason.DECLINED))
        assertFalse(h.sender.sendOnce(offer(sessionId = " "), VoiceV4RejectReason.DECLINED))
        assertEquals(0, h.delivered)
    }

    @Test fun failedPrepareSendsNothingAndReleasesTheClaimForALaterAttempt() {
        var ready: VoiceV4PreparedReject? = null
        val h = Harness(prepareResult = { ready })
        assertFalse(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(0, h.delivered)
        ready = report
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(1, h.delivered)
    }

    @Test fun allAttemptsFailingReleasesTheClaimSoTheCallCanStillBeSent() {
        val h = Harness(prepareResult = { report }, deliverResults = mutableListOf(false, false, false, false))
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(4, h.delivered)
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(5, h.delivered)
    }

    @Test fun aRetrySucceedingKeepsTheCallClaimed() {
        val h = Harness(prepareResult = { report }, deliverResults = mutableListOf(false, true))
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(2, h.delivered)
        assertFalse(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(2, h.delivered)
    }

    @Test fun forgetDropsThePreparedDeclineOfAnEndedCall() {
        val h = Harness(prepareResult = { report })
        h.sender.preseal(offer())
        h.sender.forget(callId, sessionId)
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(listOf("declined", "declined"), h.prepareReasons)
    }

    @Test fun callsWithDifferentIdsAreRejectedSeparately() {
        val h = Harness(prepareResult = { report })
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.BUSY))
        assertTrue(h.sender.sendOnce(offer(callId = "e".repeat(32)), VoiceV4RejectReason.BUSY))
        assertEquals(2, h.delivered)
    }

    @Test fun timedOutOfferIsNeverRejected() {
        val ringEnd = createdAt + 60_000L
        assertFalse(VoiceV4DeclineTiming.timedOut(offer(), ringEnd - 1))
        assertTrue(VoiceV4DeclineTiming.timedOut(offer(), ringEnd))
        assertTrue(VoiceV4DeclineTiming.timedOut(offer(), ringEnd + 5_000L))
    }

    @Test fun ringWindowIsTheEarlierOfOwnExpiryAndSixtySeconds() {
        val short = JSONObject().put("createdAt", createdAt).put("expiresAt", createdAt + 30_000L)
        assertEquals(createdAt + 30_000L, VoiceV4DeclineTiming.deadline(short))
        assertEquals(createdAt + 60_000L, VoiceV4DeclineTiming.deadline(offer()))
    }

    @Test fun offerWithoutItsTimesIsTreatedAsTimedOut() {
        assertTrue(VoiceV4DeclineTiming.timedOut(JSONObject(), 1L))
    }

    /** The user's decline (declineByUser) and the process-restart decline (declineHeldBlocking) share one sender per process. */
    @Test fun userDeclineThenRestartDeclineOfTheSameCallDeliversOnce() {
        val h = Harness(prepareResult = { report })
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertFalse(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(1, h.delivered)
    }

    /** The busy reply (rejectBusy) and a later user decline of the same call deliver one reject between them. */
    @Test fun busyReplyThenUserDeclineOfTheSameCallDeliversOnce() {
        val h = Harness(prepareResult = { report })
        assertTrue(h.sender.sendOnce(offer(), VoiceV4RejectReason.BUSY))
        assertFalse(h.sender.sendOnce(offer(), VoiceV4RejectReason.DECLINED))
        assertEquals(1, h.delivered)
        assertEquals(listOf("busy"), h.prepareReasons)
    }
}
