package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch

/** A V4 media frame reads its routing material once, however many attempts or refills it makes. */
class VoiceV4FrameSnapshotTest {
    private fun relay(i: Int) = BeamioVoiceV3.Relay("ENTRY-$i", "192.0.2.$i", "armor-$i")
    private val table = (1..12).map(::relay)
    private val transportFailure = VoiceMediaPostResult.classify(null, false, "", 0)
    private val delivered = VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 5)

    private class Reads {
        var snapshot = 0
        var eligible = 0
        var excluded = 0
    }

    private fun sender(reads: Reads, excluded: Set<String> = emptySet(), candidates: List<BeamioVoiceV3.Relay> = table) =
        VoiceV4MediaEntrySender(
            eligibleEntries = { blocked ->
                reads.eligible++
                candidates.filter { it.domain.uppercase() !in blocked && it.ip !in blocked }
            },
            excludedKeys = { reads.excluded++; excluded },
            clockMs = { 1_000_000L },
            frameSnapshot = { reads.snapshot++; MediaFrameSnapshot(excluded, candidates) },
        )

    @Test fun f1_v4FrameReadsTheSnapshotOnceAndNoTableOrExclusionReads() {
        val reads = Reads()
        val result = sender(reads).sendFrame({ _, _, _ -> transportFailure }, { })
        assertEquals("three attempts must be made", 3, result.attempts)
        assertEquals("one snapshot per frame, not per attempt", 1, reads.snapshot)
        assertEquals("no candidate-table read inside a V4 frame", 0, reads.eligible)
        assertEquals("no exclusion-set read inside a V4 frame", 0, reads.excluded)
    }

    @Test fun f1_v4RefillUsesTheFrameSnapshotNotTheTable() {
        val reads = Reads()
        val result = sender(reads).sendFrame({ _, _, _ -> delivered }, { })
        assertTrue("the frame must succeed", result.ok)
        assertEquals("a pool refill inside a V4 frame must not read the table", 0, reads.eligible)
    }

    @Test fun f1_v4SnapshotExclusionsAreHonoured() {
        val excludedDomains = (1..6).map { "ENTRY-$it" }.toSet()
        val posted = ConcurrentLinkedQueue<String>()
        val sender = VoiceV4MediaEntrySender(
            eligibleEntries = { blocked -> table.filter { it.domain.uppercase() !in blocked && it.ip !in blocked } },
            excludedKeys = { emptySet() },
            clockMs = { 1_000_000L },
            frameSnapshot = { MediaFrameSnapshot(excludedDomains, table) },
        )
        repeat(20) {
            sender.sendFrame({ entry, _, _ -> posted += entry.domain.uppercase(); transportFailure }, { })
        }
        assertTrue("posts must happen", posted.isNotEmpty())
        assertFalse("an excluded relay must never be posted: $posted", posted.any { it in excludedDomains })
    }

    @Test fun f1_v4SnapshotWithoutMaterialPostsNothing() {
        val reads = Reads()
        val result = sender(reads, excluded = emptySet(), candidates = emptyList()).sendFrame({ _, _, _ -> delivered }, { })
        assertEquals("with no material in the snapshot no attempt is made", 0, result.attempts)
        assertFalse(result.ok)
    }

    /** One shared sender, eight threads: each thread's frames must read only that thread's snapshot. */
    @Test fun f1_concurrentFramesDoNotShareTheirSnapshots() {
        val low = (1..6).map(::relay)
        val high = (7..12).map(::relay)
        val lowSet = low.map { it.domain.uppercase() }.toSet()
        val violations = ConcurrentLinkedQueue<String>()
        val sender = VoiceV4MediaEntrySender(
            eligibleEntries = { blocked -> table.filter { it.domain.uppercase() !in blocked && it.ip !in blocked } },
            excludedKeys = { emptySet() },
            clockMs = { 1_000_000L },
            frameSnapshot = {
                val own = if (Thread.currentThread().name.startsWith("lo-")) low else high
                val other = if (own === low) high else low
                MediaFrameSnapshot(other.map { it.domain.uppercase() }.toSet(), own)
            },
        )
        val start = CountDownLatch(1)
        val threads = (0 until 8).map { t ->
            Thread {
                start.await()
                repeat(30) {
                    sender.sendFrame({ entry, _, _ ->
                        val isLow = entry.domain.uppercase() in lowSet
                        val expectLow = Thread.currentThread().name.startsWith("lo-")
                        if (isLow != expectLow) violations += "${Thread.currentThread().name}->${entry.domain}"
                        transportFailure
                    }, { })
                }
            }.apply { name = (if (t % 2 == 0) "lo-" else "hi-") + t; isDaemon = true; start() }
        }
        start.countDown()
        threads.forEach { it.join(10_000) }
        assertTrue("frames on concurrent threads must stay within their own snapshot: $violations", violations.isEmpty())
    }
}
