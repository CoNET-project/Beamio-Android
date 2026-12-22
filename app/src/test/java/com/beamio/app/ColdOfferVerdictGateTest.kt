package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure gate for a non-pass key verdict on an incoming call. NOT RUN under Gradle (no Android SDK here). */
class ColdOfferVerdictGateTest {
    private val call = "call-1"
    private val session = "sess-1"
    private val t0 = 1_000_000L

    /** A non-pass verdict that arrives before the offer is held (or before it rings) blocks the ring. */
    @Test fun nonpass_before_report_closes_or_never_rings() {
        val gate = ColdOfferVerdictGate()
        assertFalse(gate.blocks(call, session, t0))
        assertTrue(gate.record(call, session, "deny_mismatch", t0))
        assertTrue(gate.blocks(call, session, t0 + 1))
    }

    /** A later pass verdict removes the block for the same call. */
    @Test fun passAfterNonpassRemovesTheBlock() {
        val gate = ColdOfferVerdictGate()
        gate.record(call, session, "unconfirmed", t0)
        assertFalse(gate.record(call, session, "pass_same", t0 + 1))
        assertFalse(gate.blocks(call, session, t0 + 2))
    }

    /** Every pass form is a pass; anything else is non-pass (fail closed). */
    @Test fun unknownVerdictFailsClosedAndPassFormsDoNot() {
        assertTrue(ColdOfferVerdictGate.isPass("pass_first_contact"))
        assertTrue(ColdOfferVerdictGate.isPass("pass_changed"))
        assertFalse(ColdOfferVerdictGate.isPass("unknown_new_verdict"))
        val gate = ColdOfferVerdictGate()
        assertTrue(gate.record(call, session, "unknown_new_verdict", t0))
        assertTrue(gate.blocks(call, session, t0))
    }

    /** The block lapses after the TTL, and never affects another call. */
    @Test fun blockExpiresAndIsScopedToOneCall() {
        val gate = ColdOfferVerdictGate(ttlMs = 1_000L)
        gate.record(call, session, "deny_mismatch", t0)
        assertFalse(gate.blocks(call, session, t0 + 1_000L))
        gate.record(call, session, "deny_mismatch", t0)
        assertFalse(gate.blocks("other", session, t0 + 1))
    }

    /** The table is bounded: the oldest entry is dropped first. */
    @Test fun tableIsBounded() {
        val gate = ColdOfferVerdictGate(maxEntries = 2)
        gate.record("a", session, "deny_mismatch", t0)
        gate.record("b", session, "deny_mismatch", t0)
        gate.record("c", session, "deny_mismatch", t0)
        assertFalse(gate.blocks("a", session, t0))
        assertTrue(gate.blocks("c", session, t0))
    }
}
