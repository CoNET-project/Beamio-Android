package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PLAN-H46 rework r1 behaviour tests (JVM, fake clock, no sleeping, no Android). Each test drives the pure decision
 * code that the Android classes call; none of them only reads source text.
 */
class H46ReworkBehaviourTest {

    private class Clock(var t: Long = 0L) {
        fun now(): Long = t
    }

    // ---- M1: a non-pass verdict on a held cold offer ----

    @Test fun passVerdictNeverTouchesAHeldOffer() {
        assertEquals(HeldVerdictAction.Action.NONE, HeldVerdictAction.decide("pass_match", answered = false))
        assertEquals(HeldVerdictAction.Action.NONE, HeldVerdictAction.decide("pass_match", answered = true))
    }

    @Test fun untappedNonPassEndsQuietly() {
        assertEquals(HeldVerdictAction.Action.SILENT_END, HeldVerdictAction.decide("deny_mismatch", answered = false))
        assertEquals(HeldVerdictAction.Action.SILENT_END, HeldVerdictAction.decide("unconfirmed", answered = false))
    }

    @Test fun tappedMismatchIsEndedLocallyAtOnce() {
        assertEquals(HeldVerdictAction.Action.REFUSED_END, HeldVerdictAction.decide("deny_mismatch", answered = true))
    }

    @Test fun tappedUnconfirmedKeepsTheIntentAndIsNotEndedNow() {
        assertEquals(HeldVerdictAction.Action.KEEP_INTENT, HeldVerdictAction.decide("unconfirmed", answered = true))
    }

    @Test fun tappedUnconfirmedThenPassKeepsTheIntentUntouched() {
        // The accept gate re-checks; a pass verdict arriving later leaves the held tap alone.
        assertEquals(HeldVerdictAction.Action.KEEP_INTENT, HeldVerdictAction.decide("unconfirmed", answered = true))
        assertEquals(HeldVerdictAction.Action.NONE, HeldVerdictAction.decide("pass_match", answered = true))
    }

    @Test fun anUnknownVerdictFailsClosedLikeANonPassOne() {
        assertEquals(HeldVerdictAction.Action.SILENT_END, HeldVerdictAction.decide("", answered = false))
        assertEquals(HeldVerdictAction.Action.KEEP_INTENT, HeldVerdictAction.decide("garbage", answered = true))
    }

    // ---- M5: the hang-up entry wait re-reads the exclusion table ----

    @Test fun aTableThatBecomesKnownAtThreeSecondsIsUsedOnce() {
        val c = Clock()
        var polls = 0
        var sent = 0
        val entry = DeferredEntryWait.within(8_000L, 250L, c::now, { c.t += it }) {
            polls++
            if (c.t >= 3_000L) "relay-1" else null
        }
        assertEquals("relay-1", entry)
        if (entry != null) sent++
        assertEquals(1, sent)
        assertEquals(3_000L, c.t)
        assertTrue(polls >= 13)
    }

    @Test fun aTableNeverKnownWithinEightSecondsIsDroppedOnce() {
        val c = Clock()
        var attempts = 0
        val entry = DeferredEntryWait.within(8_000L, 250L, c::now, { c.t += it }) {
            attempts++
            null
        }
        assertNull(entry)
        assertEquals(8_000L, c.t)
        assertTrue("attempts run on every poll, never more than the budget allows", attempts in 30..40)
    }

    @Test fun aKnownTableIsUsedWithoutWaiting() {
        val c = Clock()
        var slept = 0L
        assertEquals("relay-0", DeferredEntryWait.within(8_000L, 250L, c::now, { slept += it }) { "relay-0" })
        assertEquals(0L, slept)
    }

    @Test fun anInterruptedWaitReturnsNullAtOnce() {
        val c = Clock()
        val entry = DeferredEntryWait.within(8_000L, 250L, c::now, { throw InterruptedException() }) { null as String? }
        assertNull(entry)
    }

    // ---- M4: the mailbox the dial looked up is kept with the call ----

    @Test fun theDialsMailboxSurvivesTheCacheExpiryWhileTheCallRings() {
        val c = Clock()
        val registry = VoiceV4DialDeadlineRegistry<String>(c::now)
        registry.start("0xcallee")
        registry.rememberMailbox("0xcallee", "mailbox-keys")
        c.t += 8_000L // the dial budget is used up; the cache entry would be gone by now
        var slept = 0L
        val got = PeerMailboxWait.awaitWithin(registry.getOrStart("0xcallee"), 250L, { slept += it },
            peek = { registry.mailboxOf("0xcallee") }, prefetch = {})
        assertEquals("mailbox-keys", got)
        assertEquals("no wait is added on the listen", 0L, slept)
    }

    @Test fun aNewDialDoesNotInheritAnEarlierMailbox() {
        val c = Clock()
        val registry = VoiceV4DialDeadlineRegistry<String>(c::now)
        registry.start("0xcallee")
        registry.rememberMailbox("0xcallee", "old-keys")
        registry.start("0xcallee")
        assertNull(registry.mailboxOf("0xcallee"))
    }

    @Test fun releasingTheCallForgetsItsMailbox() {
        val c = Clock()
        val registry = VoiceV4DialDeadlineRegistry<String>(c::now)
        registry.start("0xcallee")
        registry.rememberMailbox("0xcallee", "keys")
        registry.release("0xcallee")
        assertNull(registry.mailboxOf("0xcallee"))
    }

    // ---- Background late send: the 30 s age is checked again after a slow lookup ----

    @Test fun aLookupThatTakesLongerThanThirtySecondsSendsNothing() {
        val c = Clock()
        val gate = MailboxLaterGate(30_000L, c::now)
        var sends = 0
        val outcome = CallThreadMailbox.deliver(
            callKey = "hangup|late", issuedAtMs = 0L, gate = gate, submit = { it.run() },
            peek = { null as String? }, sendOnce = { false },
            fullLookup = { c.t = 31_000L; "keys" },
            sendRetrying = { sends++ },
        )
        assertEquals(CallThreadMailbox.Outcome.LATER, outcome)
        assertEquals(0, sends)
    }

    @Test fun aLookupWithinThirtySecondsSendsOnce() {
        val c = Clock()
        val gate = MailboxLaterGate(30_000L, c::now)
        var sends = 0
        CallThreadMailbox.deliver(
            callKey = "hangup|early", issuedAtMs = 0L, gate = gate, submit = { it.run() },
            peek = { null as String? }, sendOnce = { false },
            fullLookup = { c.t = 5_000L; "keys" },
            sendRetrying = { sends++ },
        )
        assertEquals(1, sends)
    }

    @Test fun keptTapThenAnotherUnconfirmedVerdictEndsExplicitly() {
        // The re-check failed while the tap was kept: explicit end (no silent end, no frame).
        assertEquals(HeldVerdictAction.Action.REFUSED_END, HeldVerdictAction.decide("unconfirmed", answered = true, kept = true))
        assertEquals(HeldVerdictAction.Action.NONE, HeldVerdictAction.decide("pass_match", answered = true, kept = true))
    }

    // ---- Item 2: the cold ring decision and its order (ColdRingGuard, called from VoiceV4ColdOffer) ----

    private class Probe {
        var blockedNow = false
        var reports = 0
        var cancels = 0
        var shows = 0
        fun guard(onReport: () -> Unit = {}) = ColdRingGuard("call", "sess",
            blocked = { blockedNow }, report = { reports++; onReport() }, cancel = { cancels++ })
    }

    @Test fun verdictBeforeReportReportsNothing() {
        val p = Probe()
        p.blockedNow = true
        assertFalse(p.guard().reportIfAllowed())
        assertEquals(0, p.reports)
        assertEquals(0, p.cancels)
    }

    @Test fun reportThenVerdictCancelsOnce() {
        val p = Probe()
        val g = p.guard()
        assertTrue(g.reportIfAllowed())
        assertEquals(1, p.reports)
        p.blockedNow = true
        g.verdictArrived()
        g.verdictArrived()
        assertEquals(1, p.cancels)
    }

    @Test fun verdictDuringReportCancelsAfterReportOnce() {
        val p = Probe()
        val g = p.guard(onReport = { p.blockedNow = true })
        assertFalse(g.reportIfAllowed())
        assertEquals(1, p.reports)
        assertEquals(1, p.cancels)
        g.verdictArrived()
        assertEquals(1, p.cancels)
    }

    @Test fun lateTagAfterVerdictDoesNotRingAgain() {
        val p = Probe()
        p.blockedNow = true
        assertFalse(p.guard().lateTagShown { p.shows++ })
        assertEquals(0, p.shows)
        p.blockedNow = false
        assertTrue(p.guard().lateTagShown { p.shows++ })
        assertEquals(1, p.shows)
    }
}
