package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for PeerMailboxWait and MailboxLaterGate (pure logic, fake clock, no sleeping, no Android).
 * Status: 未运行 (not run). Written 2026-12-22; the compile slot is held by C11, so Gradle and standalone kotlinc have not run this file.
 */
class VoiceV4WaitGatesTest {

    /** A fake clock: sleep advances it, so a wait's total time can be read directly. */
    private class Clock {
        var t = 0L
        val sleeps = mutableListOf<Long>()
        fun now() = t
        fun sleep(ms: Long) {
            sleeps += ms
            t += ms
        }
    }

    // ---------- PeerMailboxWait: the listen-side wait, 8 s bound on a background worker ----------

    @Test fun cachedValueReturnsAtOnceWithoutPrefetchOrSleep() {
        val c = Clock()
        var prefetches = 0
        val got = PeerMailboxWait.await(8_000L, 250L, c::now, c::sleep, peek = { "keys" }, prefetch = { prefetches++ })
        assertEquals("keys", got)
        assertEquals(0, prefetches)
        assertTrue(c.sleeps.isEmpty())
        assertEquals(0L, c.t)
    }

    @Test fun missPrefetchesOnceAndReturnsWhenTheCacheFills() {
        val c = Clock()
        var prefetches = 0
        var cachedAt = 1_000L
        val got = PeerMailboxWait.await(8_000L, 250L, c::now, c::sleep,
            peek = { if (c.t >= cachedAt) "keys" else null },
            prefetch = { prefetches++ })
        assertEquals("keys", got)
        assertEquals(1, prefetches)
        assertEquals(1_000L, c.t)
    }

    @Test fun neverCachedGivesUpAtExactlyTheBudget() {
        val c = Clock()
        var prefetches = 0
        val got = PeerMailboxWait.await(8_000L, 250L, c::now, c::sleep, peek = { null as String? }, prefetch = { prefetches++ })
        assertNull(got)
        assertEquals("total wait must be the 8 s budget", 8_000L, c.t)
        assertEquals("prefetch once, not per poll", 1, prefetches)
        assertTrue("no sleep beyond the budget", c.sleeps.all { it <= 250L })
    }

    @Test fun interruptedWaitReturnsNullAtOnce() {
        val c = Clock()
        val got = PeerMailboxWait.await(8_000L, 250L, c::now,
            sleep = { throw InterruptedException() }, peek = { null as String? }, prefetch = {})
        assertNull(got)
        assertEquals(0L, c.t)
    }

    // ---------- MailboxLaterGate: hang-up and F7 late sends ----------

    /** Records submitted tasks; the test runs them when it chooses, so "not on the calling thread" is observable. */
    private class Submitter {
        val tasks = mutableListOf<Runnable>()
        fun submit(r: Runnable) {
            tasks += r
        }
        fun runAll() = tasks.forEach { it.run() }
    }

    @Test fun offerReturnsAtOnceAndRunsNothingOnTheCallingThread() {
        var jobRuns = 0
        val s = Submitter()
        val gate = MailboxLaterGate(clock = { 0L })
        assertTrue(gate.offer("hangup|c1|s1", 0L, s::submit) { jobRuns++ })
        assertEquals("no job before the worker runs it", 0, jobRuns)
        assertEquals(1, s.tasks.size)
    }

    @Test fun sameCallKeyIsSentOnlyOnce() {
        var jobRuns = 0
        val s = Submitter()
        val gate = MailboxLaterGate(clock = { 0L })
        assertTrue(gate.offer("hangup|c1|s1", 0L, s::submit) { jobRuns++ })
        assertFalse(gate.offer("hangup|c1|s1", 0L, s::submit) { jobRuns++ })
        s.runAll()
        assertEquals(1, jobRuns)
        assertEquals("a second offer submits nothing", 1, s.tasks.size)
    }

    @Test fun differentCallKeysAreIndependent() {
        var jobRuns = 0
        val s = Submitter()
        val gate = MailboxLaterGate(clock = { 0L })
        gate.offer("hangup|c1|s1", 0L, s::submit) { jobRuns++ }
        gate.offer("f7|c2|s2", 0L, s::submit) { jobRuns++ }
        s.runAll()
        assertEquals(2, jobRuns)
    }

    @Test fun withinThirtySecondsTheJobRuns() {
        var jobRuns = 0
        var now = 0L
        val s = Submitter()
        val gate = MailboxLaterGate(clock = { now })
        gate.offer("hangup|c1|s1", 0L, s::submit) { jobRuns++ }
        now = 30_000L
        s.runAll()
        assertEquals("exactly 30 s is still allowed", 1, jobRuns)
    }

    @Test fun afterThirtySecondsTheJobIsDropped() {
        var jobRuns = 0
        var now = 0L
        val s = Submitter()
        val gate = MailboxLaterGate(clock = { now })
        gate.offer("hangup|c1|s1", 0L, s::submit) { jobRuns++ }
        now = 30_001L
        s.runAll()
        assertEquals("a frame more than 30 s old is never sent", 0, jobRuns)
    }
}
