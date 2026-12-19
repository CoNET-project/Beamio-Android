package com.beamio.app

import android.content.Context
import android.content.ContextWrapper
import network.conet.chat.BeamioChatPgpStore
import network.conet.chat.BeamioEntryPool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Shell node table refresh (stale-while-revalidate): a stale table is answered at once, one background
 * refresh runs at a time, and the published table is served while a refresh loads.
 * Also the media warm-request gate (at most one pass per second). Synthetic rows only; nothing is probed.
 */
class NodePoolShellRefreshTest {
    private class AppCtx(private val files: File) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
    }

    companion object {
        /**
         * One monotonic clock for the whole class. RelayNodes is a process singleton, so the table published by one test
         * outlives it; every test moves this clock forward first (see setUp), so an earlier table is always past its TTL.
         */
        private val sharedNow = AtomicLong(1_000_000L)
        /** Domain sequence for marker tables: each publish uses a domain no earlier table had. */
        private val markerSeq = AtomicInteger(0)
    }

    private lateinit var dir: File
    private val now = sharedNow

    private fun row(ip: String, domain: String) = BeamioChatPgpStore.SiNode(
        ip, domain, "", "-----BEGIN PGP PUBLIC KEY BLOCK-----\n$domain",
    )
    private val tableA = listOf(row("10.0.0.1", "alpha"))
    private val tableB = listOf(row("10.0.0.2", "bravo"))
    private val tableC = listOf(row("10.0.0.3", "charlie"))
    private val tableOld = listOf(row("10.0.0.9", "oldnode"))

    @Before fun setUp() {
        dir = Files.createTempDirectory("node-table-refresh").toFile()
        now.addAndGet(3_600_000L)
        BeamioVoiceV3.RelayNodes.clock = { now.get() }
        BeamioVoiceV3.RelayNodes.loader = { tableA }
        BeamioVoiceV3.RelayNodes.attach(AppCtx(dir))
    }

    @After fun tearDown() {
        BeamioVoiceV3.RelayNodes.loader = null
        BeamioVoiceV3.RelayNodes.clock = System::currentTimeMillis
        dir.deleteRecursively()
    }

    private fun expected(nodes: List<BeamioChatPgpStore.SiNode>) = BeamioVoiceV3.RelayNodes.relaysFrom(nodes)

    /**
     * Polls [BeamioVoiceV3.RelayNodes.all] until it shows [nodes]; each stale poll may start the one refresh. With
     * [bumpOnStall], every 500 ms without [nodes] moves the clock 30 s on, so a refresh that an earlier test left
     * recording an old table as fresh is answered by a new one.
     */
    private fun awaitTable(
        nodes: List<BeamioChatPgpStore.SiNode>,
        timeoutMs: Long = 5_000L,
        bumpOnStall: Boolean = false,
    ): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        var nextBump = System.currentTimeMillis() + 500L
        while (System.currentTimeMillis() < end) {
            if (BeamioVoiceV3.RelayNodes.all() == expected(nodes)) return true
            val nowMs = System.currentTimeMillis()
            if (bumpOnStall && nowMs >= nextBump) {
                now.addAndGet(30_000L)
                nextBump = nowMs + 500L
            }
            Thread.sleep(10)
        }
        return false
    }

    /**
     * Publishes [nodes] and proves it is the table now served. A marker table with a domain no earlier table had goes
     * first: it can only be shown after a refresh of this call, never an old table left by an earlier test. Then the
     * loader returns [nodes] and the clock moves 30 s, so the next read refreshes to [nodes]. The clock is not moved
     * during the wait for [nodes].
     */
    private fun publish(nodes: List<BeamioChatPgpStore.SiNode>) {
        val marker = listOf(row("10.0.1.1", "mark${markerSeq.incrementAndGet()}"))
        BeamioVoiceV3.RelayNodes.loader = { marker }
        now.addAndGet(30_000L)
        assertTrue("marker table was not shown", awaitTable(marker, bumpOnStall = true))
        BeamioVoiceV3.RelayNodes.loader = { nodes }
        now.addAndGet(30_000L)
        assertTrue(awaitTable(nodes))
    }

    /** Positive control: a stale table is answered at once while the load blocks; the new table follows. */
    @Test fun expiredTableIsReturnedAtOnceWithoutASyncLoad() {
        publish(tableA)
        now.addAndGet(30_000L)
        val gate = CountDownLatch(1)
        BeamioVoiceV3.RelayNodes.loader = { gate.await(5, TimeUnit.SECONDS); tableB }
        val started = System.nanoTime()
        val got = BeamioVoiceV3.RelayNodes.all()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(expected(tableA), got)
        assertTrue("all() waited for the load: ${elapsedMs}ms", elapsedMs < 2_000L)
        gate.countDown()
        assertTrue(awaitTable(tableB))
    }

    /** Negative: sixteen readers at once on a stale table start exactly one load. */
    @Test fun concurrentStaleReadersStartOneRefresh() {
        publish(tableA)
        now.addAndGet(30_000L)
        val calls = AtomicInteger(0)
        BeamioVoiceV3.RelayNodes.loader = { calls.incrementAndGet(); Thread.sleep(300); tableB }
        val readers = (1..16).map { Thread { BeamioVoiceV3.RelayNodes.all() } }
        readers.forEach { it.start() }
        readers.forEach { it.join() }
        assertTrue(awaitTable(tableB))
        assertEquals(1, calls.get())
    }

    /**
     * Positive: once the table is past its TTL, reads that come while the refresh load is blocked return the old table at
     * once, and do not start a second load. The new table follows when the load returns.
     */
    @Test fun staleTableIsServedAtOnceWhileTheLoadBlocks() {
        publish(tableA)
        now.addAndGet(30_000L)
        val calls = AtomicInteger(0)
        val gate = CountDownLatch(1)
        BeamioVoiceV3.RelayNodes.loader = { calls.incrementAndGet(); gate.await(5, TimeUnit.SECONDS); tableB }
        val started = System.nanoTime()
        assertEquals(expected(tableA), BeamioVoiceV3.RelayNodes.all())
        assertEquals(expected(tableA), BeamioVoiceV3.RelayNodes.all())
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("all() waited for the load: ${elapsedMs}ms", elapsedMs < 2_000L)
        gate.countDown()
        assertTrue(awaitTable(tableB))
        assertEquals(1, calls.get())
    }

    /**
     * Clock went back (time change): a table loaded at a later clock time reads as expired. The old table is served at
     * once, one refresh starts, and the next read shows the new table.
     */
    @Test fun clockRewindExpiresTheTableAndReadsTheNewOne() {
        publish(tableA)
        BeamioVoiceV3.RelayNodes.loader = { tableB }
        now.addAndGet(-60_000L)
        assertEquals(expected(tableA), BeamioVoiceV3.RelayNodes.all())
        assertTrue(awaitTable(tableB))
    }

    /** Clock went back: an empty table loaded at a later clock time is expired as well, not kept for hours. */
    @Test fun clockRewindExpiresAnEmptyTableToo() {
        publish(emptyList())
        BeamioVoiceV3.RelayNodes.loader = { tableB }
        now.addAndGet(-1_000L)
        assertEquals(emptyList<BeamioVoiceV3.Relay>(), BeamioVoiceV3.RelayNodes.all())
        assertTrue(awaitTable(tableB))
    }

    /** Negative: an empty table is not kept as a normal one; it is retried after one second, not thirty (first install). */
    @Test fun emptyTableIsRetriedAfterOneSecondNotThirtySeconds() {
        publish(emptyList())
        BeamioVoiceV3.RelayNodes.loader = { tableA }
        now.addAndGet(999L)
        assertEquals(emptyList<BeamioVoiceV3.Relay>(), BeamioVoiceV3.RelayNodes.all())
        now.addAndGet(1L)
        assertTrue(awaitTable(tableA))
    }

    /** Positive control and negative: one pass per second; requests inside the window do not reach the SDK. */
    @Test fun warmRequestsPassAtMostOncePerSecond() {
        val at = AtomicLong(System.currentTimeMillis() + 3_600_000L)
        val passed = AtomicInteger(0)
        VoiceEntryWarmGate.clock = { at.get() }
        VoiceEntryWarmGate.sink = { passed.incrementAndGet() }
        try {
            assertTrue(VoiceEntryWarmGate.request())
            at.addAndGet(500L)
            assertFalse(VoiceEntryWarmGate.request())
            at.addAndGet(499L)
            assertFalse(VoiceEntryWarmGate.request())
            at.addAndGet(1L)
            assertTrue(VoiceEntryWarmGate.request())
            assertEquals(2, passed.get())
        } finally {
            VoiceEntryWarmGate.clock = System::currentTimeMillis
            VoiceEntryWarmGate.sink = { BeamioEntryPool.warmNow() }
        }
    }
}
