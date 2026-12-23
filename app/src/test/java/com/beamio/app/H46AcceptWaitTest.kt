package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** RULING-H46-android-r3 §二: the answer's route and verdict wait share one 8 s deadline; the held-tap deadline decision. */
class H46AcceptWaitTest {
    /** Fake clock: each sleep advances it by the slept time, so the wait is deterministic without real delay. */
    private class Clock {
        var t = 0L
        val now: () -> Long = { t }
        val sleep: (Long) -> Unit = { t += it; Thread.sleep(1) }
    }

    @Test fun passAt7_5SecondsGoesOnToTheAccept() {
        val c = Clock()
        var seenAt = -1L
        val out = AcceptRouteWait<String>(c.now, c.sleep).run(
            route = { "route" },
            verdict = { if (c.t >= 7_500L) { if (seenAt < 0) seenAt = c.t; "pass_ok" } else null },
            cancelled = { false })
        assertEquals("route", out.route)
        assertEquals("pass_ok", out.verdict)
        assertFalse(out.cancelled)
        assertEquals("the pass is taken at 7.5 s, not later", 7_500L, seenAt)
    }

    @Test fun unconfirmedAtOneSecondGoesOnAtOnce() {
        val c = Clock()
        var seenAt = -1L
        val out = AcceptRouteWait<String>(c.now, c.sleep).run(
            route = { "route" },
            verdict = { if (c.t >= 1_000L) { if (seenAt < 0) seenAt = c.t; "unconfirmed" } else null },
            cancelled = { false })
        assertEquals("unconfirmed", out.verdict)
        assertEquals("route", out.route)
        assertEquals("unconfirmed is taken at once, not at the deadline", 1_000L, seenAt)
    }

    @Test fun noVerdictGoesOnAtTheEightSecondDeadline() {
        val c = Clock()
        val out = AcceptRouteWait<String>(c.now, c.sleep).run(
            route = { "route" },
            verdict = { null },
            cancelled = { false })
        assertNull(out.verdict)
        assertEquals("route", out.route)
        assertTrue("the wait lasts to the 8 s deadline: ${c.t}", c.t >= AcceptRouteWait.BUDGET_MS)
    }

    @Test fun aSlowRouteIsNotCutShortByTheDeadline() {
        // Real clock, a 200 ms budget and a 400 ms route: the route is still awaited, its result is used.
        val out = AcceptRouteWait<String>(budgetMs = 200L).run(
            route = { Thread.sleep(400L); "late-but-used" },
            verdict = { null },
            cancelled = { false })
        assertEquals("late-but-used", out.route)
        assertNull(out.verdict)
        assertFalse(out.cancelled)
    }

    @Test fun hangUpDuringTheWaitStopsAtOnce() {
        val started = System.currentTimeMillis()
        val out = AcceptRouteWait<String>(budgetMs = 8_000L).run(
            route = { Thread.sleep(5_000L); "dropped" },
            verdict = { null },
            cancelled = { System.currentTimeMillis() - started >= 300L })
        assertTrue(out.cancelled)
        assertNull("a cancelled wait returns no route", out.route)
        assertTrue("returned without waiting for the route: ${System.currentTimeMillis() - started} ms",
            System.currentTimeMillis() - started < 2_000L)
    }

    @Test fun aRouteThatFailsIsNoRouteNotACrash() {
        val out = AcceptRouteWait<String>().run(
            route = { throw IllegalStateException("boom") },
            verdict = { "pass_ok" },
            cancelled = { false })
        assertNull(out.route)
        assertEquals("pass_ok", out.verdict)
    }

    @Test fun heldDeadlineEndsAKeptTapWithNoPass() {
        assertEquals(HeldDeadlineAction.Action.REFUSED_END, HeldDeadlineAction.decide(kept = true, passSeen = false))
    }

    @Test fun heldDeadlineLeavesAKeptTapWithAPassAlone() {
        assertEquals(HeldDeadlineAction.Action.NONE, HeldDeadlineAction.decide(kept = true, passSeen = true))
    }

    @Test fun heldDeadlineLeavesAnUnkeptTapToTheExistingPath() {
        assertEquals(HeldDeadlineAction.Action.NONE, HeldDeadlineAction.decide(kept = false, passSeen = false))
        assertEquals(HeldDeadlineAction.Action.NONE, HeldDeadlineAction.decide(kept = false, passSeen = true))
    }

    @Test fun theGateRemembersTheLastVerdictIncludingAPass() {
        val gate = ColdOfferVerdictGate()
        assertNull(gate.lastVerdict("c", "s"))
        gate.record("c", "s", "unconfirmed", 0L)
        assertEquals("unconfirmed", gate.lastVerdict("c", "s"))
        gate.record("c", "s", "pass_ok", 1L)
        assertEquals("pass_ok", gate.lastVerdict("c", "s"))
        assertFalse(gate.blocks("c", "s", 2L))
    }
}
