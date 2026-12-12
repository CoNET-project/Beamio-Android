package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceV4MediaEntrySenderTest {
    private fun relay(i: Int) = BeamioVoiceV3.Relay("ENTRY-$i", "192.0.2.$i", "armor-$i")
    private val table = (1..12).map(::relay)
    private var now = 1_000_000L
    private val tried = mutableListOf<String>()

    private fun sender(excluded: Set<String> = emptySet()) = VoiceV4MediaEntrySender(
        eligibleEntries = { blocked -> table.filter { it.domain.uppercase() !in blocked && it.ip !in blocked } },
        excludedKeys = { excluded },
        clockMs = { now },
    )

    @Test
    fun a1_postOutcomeMapping_classifiesBusinessVsTransport() {
        val ok = VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 31)
        assertTrue(ok.ok)
        assertNull(ok.businessError)
        val business = VoiceMediaPostResult.classify(200, true, "{\"ok\":false,\"error\":\"pool_full\"}", 12)
        assertEquals("pool_full", business.businessError)
        listOf("", "not-json", "{\"ok\":false,\"error\":\" \"}", "{\"ok\":false,\"error\":null}").forEach { body ->
            val result = VoiceMediaPostResult.classify(200, true, body, 0)
            assertFalse(result.ok)
            assertNull(result.businessError)
        }
        listOf(403, 503).forEach { status ->
            val result = VoiceMediaPostResult.classify(status, true, "{\"ok\":true}", 0)
            assertFalse(result.ok)
            assertNull(result.businessError)
        }
        val disconnected = VoiceMediaPostResult.classify(null, false, "", 0)
        assertFalse(disconnected.ok)
        assertNull(disconnected.businessError)
    }

    @Test
    fun a1_ineligibleEntryDisqualifiedWithoutCount() {
        val candidate = relay(1)
        var tableReads = 0
        val sender = VoiceV4MediaEntrySender(
            eligibleEntries = { blocked ->
                tableReads++
                val current = if (tableReads == 2) emptyList() else listOf(candidate)
                current.filter { it.domain.uppercase() !in blocked }
            },
            excludedKeys = { emptySet() },
            clockMs = { now },
        )
        val result = sender.sendFrame { _, _, _ ->
            throw AssertionError("an entry that left the current table must not be posted")
        }
        assertEquals(0, result.attempts)
        assertFalse(result.ok)
        assertTrue(tableReads >= 2)
        // Once disqualified, returning the node in the live table later must not make it usable again.
        val later = sender.sendFrame { _, _, _ ->
            throw AssertionError("disqualified entry must not be posted on a later frame")
        }
        assertEquals(0, later.attempts)
    }

    @Test
    fun a1_sameFrameOtherSuccess_countsAndDropsAtThree() {
        val sender = sender()
        var bad: String? = null
        var badFailures = 0
        for (index in 0 until 250) {
            now += 3_001L
            var badSeenThisFrame = false
            sender.sendFrame { node, _, _ ->
                if (bad == null) bad = node.domain
                if (node.domain == bad) {
                    badSeenThisFrame = true
                    badFailures++
                    VoiceMediaPostResult.classify(503, true, "", 0)
                } else {
                    VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
                }
            }
            if (badFailures >= 3) break
            if (!badSeenThisFrame) now += 1L
        }
        assertEquals("three same-frame transport failures should be observed", 3, badFailures)
        val selectedAfterDrop = mutableListOf<String>()
        repeat(40) {
            now += 3_001L
            sender.sendFrame { node, _, _ ->
                selectedAfterDrop += node.domain
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
            }
        }
        assertFalse("failed entry must be dropped for this call", selectedAfterDrop.contains(bad))
    }

    @Test
    fun a1_allFailSameFrame_coolsOnlyNeverDrops() {
        val sender = sender()
        repeat(8) {
            now += 3_001L
            val result = sender.sendFrame { _, _, _ -> VoiceMediaPostResult.classify(503, true, "", 0) }
            assertEquals("one frame is capped at three serial POSTs", 3, result.attempts)
        }
        // The entire eligible table remains usable after each transport cooldown; a frame with no
        // other-entry success must not accumulate a drop count.
        now += 3_001L
        val afterCooldown = sender.sendFrame { _, _, _ -> VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20) }
        assertTrue(afterCooldown.ok)
        assertEquals(1, afterCooldown.attempts)
    }

    @Test
    fun a1_c2_targetNotFoundStopsFrameImmediately() {
        val result = sender().sendFrame { node, _, _ ->
            tried += node.domain
            VoiceMediaPostResult.classify(200, true,
                "{\"ok\":false,\"error\":\"target_voice_session_not_found\"}", 0)
        }
        assertEquals(1, result.attempts)
        assertEquals(1, tried.size)
        assertFalse(result.ok)
        assertFalse(result.terminal)
    }

    @Test
    fun a1_c2_unknownBusinessErrorStopsFrameWithoutCallFail() {
        val result = sender().sendFrame { node, _, _ ->
            tried += node.domain
            VoiceMediaPostResult.classify(200, true, "{\"ok\":false,\"error\":\"new_code\"}", 0)
        }
        assertEquals(1, result.attempts)
        assertFalse(result.terminal)
    }

    @Test
    fun a1_voiceTempReusedTerminatesWithoutRetry() {
        val result = sender().sendFrame { node, _, _ ->
            tried += node.domain
            VoiceMediaPostResult.classify(200, true, "{\"ok\":false,\"error\":\"voice_temp_reused\"}", 0)
        }
        assertEquals(1, result.attempts)
        assertTrue(result.terminal)
    }

    @Test
    fun a1_retryableBusinessResultsChangeEntryAndBoundTheFrame() {
        val codes = listOf("pool_full", "session_conflict", "")
        val result = sender().sendFrame { node, _, _ ->
            tried += node.domain
            val code = codes.getOrNull(tried.lastIndex).orEmpty()
            if (tried.size == 3) VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 40)
            else VoiceMediaPostResult.classify(200, true, "{\"ok\":false,\"error\":\"$code\"}", 0)
        }
        assertTrue(result.ok)
        assertEquals(3, result.attempts)
        assertEquals(3, tried.distinct().size)
    }

    @Test
    fun a1_mediaPoolRefillUsesCurrentEligibleTable() {
        val firstTable = (1..6).map(::relay)
        val secondTable = (7..12).map(::relay)
        var live = firstTable
        val used = mutableListOf<String>()
        val mediaSender = VoiceV4MediaEntrySender(
            eligibleEntries = { blocked -> live.filter { it.domain.uppercase() !in blocked && it.ip !in blocked } },
            excludedKeys = { emptySet() },
            clockMs = { now },
        )
        val initial = mediaSender.sendFrame { node, _, _ ->
            used += node.domain
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 10)
        }
        assertTrue(initial.ok)
        live = secondTable
        repeat(3) {
            now += 3_001L
            mediaSender.sendFrame { node, _, _ ->
                used += node.domain
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 10)
            }
        }
        assertTrue("pool refill should use the current table, not just its initial snapshot", used.any { it in secondTable.map { n -> n.domain } })
    }

    @Test
    fun a1_poolExcludesBothMailboxesAndFourRelays() {
        val excluded = setOf("192.0.2.1", "MAIL-A", "192.0.2.2", "MAIL-B",
            "192.0.2.3", "RELAY-A", "192.0.2.4", "RELAY-B",
            "192.0.2.5", "RELAY-C", "192.0.2.6", "RELAY-D")
        val result = sender(excluded).sendFrame { node, _, _ ->
            tried += node.domain
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
        }
        assertTrue(result.ok)
        assertFalse(tried.any { it in excluded })
    }

    @Test
    fun a1_callEndDiscardsPool_andThreeFailsDoNotResetPool() {
        val candidates = listOf(relay(1), relay(2))
        var callNow = now
        fun newCallSender() = VoiceV4MediaEntrySender(
            eligibleEntries = { blocked -> candidates.filter { it.domain.uppercase() !in blocked && it.ip !in blocked } },
            excludedKeys = { emptySet() },
            clockMs = { callNow },
        )

        val currentCall = newCallSender()
        var bad: String? = null
        var badFailures = 0
        repeat(500) {
            if (badFailures >= 3) return@repeat
            callNow += 3_001L
            currentCall.sendFrame { node, _, _ ->
                if (bad == null) bad = node.domain
                if (node.domain == bad) {
                    badFailures++
                    VoiceMediaPostResult.classify(503, true, "", 0)
                } else {
                    VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
                }
            }
        }
        assertEquals("three transport failures with other-entry frame success drop the bad entry", 3, badFailures)

        val beforeThreeFullFailures = mutableListOf<String>()
        repeat(40) {
            callNow += 3_001L
            currentCall.sendFrame { node, _, _ ->
                beforeThreeFullFailures += node.domain
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
            }
        }
        assertFalse("dropped entry must stay out during the current call", beforeThreeFullFailures.contains(bad))

        repeat(3) {
            callNow += 3_001L
            val allFailed = currentCall.sendFrame { _, _, _ -> VoiceMediaPostResult.classify(503, true, "", 0) }
            assertFalse(allFailed.ok)
            assertTrue("a full-failure frame must attempt an entry", allFailed.attempts > 0)
        }

        val afterThreeFullFailures = mutableListOf<String>()
        callNow += 3_001L
        repeat(40) {
            currentCall.sendFrame { node, _, _ ->
                afterThreeFullFailures += node.domain
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
            }
            callNow += 3_001L
        }
        assertFalse("three wholly failed frames must not recreate the current call pool", afterThreeFullFailures.contains(bad))

        val nextCall = newCallSender()
        val nextCallSelections = mutableListOf<String>()
        repeat(40) {
            nextCall.sendFrame { node, _, _ ->
                nextCallSelections += node.domain
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
            }
            callNow += 3_001L
        }
        assertTrue("a new call gets a fresh pool and can warm the formerly dropped entry", nextCallSelections.contains(bad))
    }

    @Test
    fun p52_firstAttemptGetsConnect800Read1200() {
        val observed = mutableListOf<Pair<Int, Int>>()
        val result = sender().sendFrame { _, connectMs, readMs ->
            observed += connectMs to readMs
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
        }

        assertTrue(result.ok)
        assertEquals(1, result.attempts)
        assertEquals(listOf(800 to 1_200), observed)
    }

    @Test
    fun p52_preparationTimeCountsTowardFrameBudget() {
        var posts = 0
        val result = sender().sendFrame(
            post = { _, _, _ ->
                posts++
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
            },
            prepare = { now += 1_500L },
        )

        assertFalse(result.ok)
        assertEquals(0, result.attempts)
        assertEquals(0, posts)
    }

    @Test
    fun p52_laterAttemptUsesOnlyRemainingBudget() {
        val observed = mutableListOf<Pair<Int, Int>>()
        val result = sender().sendFrame { _, connectMs, readMs ->
            observed += connectMs to readMs
            if (observed.size == 1) {
                now += 1_000L
                VoiceMediaPostResult.classify(503, true, "", 1_000)
            } else {
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
            }
        }

        assertTrue(result.ok)
        assertEquals(2, result.attempts)
        assertEquals(800 to 1_200, observed[0])
        assertEquals(400 to 600, observed[1])
        assertTrue(observed[1].first + observed[1].second <= 1_000)
    }

    @Test
    fun p52_noNewAttemptBelowMinimumBudget() {
        var attempts = 0
        val result = sender().sendFrame { _, _, _ ->
            attempts++
            now += 1_500L
            VoiceMediaPostResult.classify(503, true, "", 1_500)
        }

        assertFalse(result.ok)
        assertEquals(1, result.attempts)
        assertEquals(1, attempts)
    }

    @Test
    fun p52_frameNeverExceedsBudget() {
        val startedAt = now
        val remainingAtAttempt = mutableListOf<Long>()
        val budgetAtAttempt = mutableListOf<Int>()
        val result = sender().sendFrame { _, connectMs, readMs ->
            val remaining = VoiceV4MediaEntrySender.FRAME_BUDGET_MS - (now - startedAt).toInt()
            remainingAtAttempt += remaining.toLong()
            budgetAtAttempt += connectMs + readMs
            assertTrue("each attempt must start with at least the minimum budget", remaining >= 600)
            assertTrue("phase timeouts must fit the remaining frame budget", connectMs + readMs <= remaining)
            now += (connectMs + readMs).toLong()
            VoiceMediaPostResult.classify(503, true, "", (connectMs + readMs).toLong())
        }

        assertFalse(result.ok)
        assertTrue("the entire frame must stay within 2 seconds", now - startedAt <= 2_000L)
        assertTrue(result.attempts <= VoiceV4MediaEntrySender.MAX_MEDIA_ATTEMPTS_PER_FRAME)
        if (remainingAtAttempt.size >= 3) assertTrue(remainingAtAttempt[2] >= 600L)
        assertEquals(remainingAtAttempt.size, budgetAtAttempt.size)
    }

    @Test
    fun p52_budgetTruncatedFinalAttemptCoolsOnlyNeverDrops() {
        val bad = relay(99)
        val onlyBad = VoiceV4MediaEntrySender(
            eligibleEntries = { blocked -> listOf(bad).filter { it.domain.uppercase() !in blocked && it.ip !in blocked } },
            excludedKeys = { emptySet() },
            clockMs = { now },
        )
        val observed = mutableListOf<Pair<Int, Int>>()
        repeat(3) {
            now += 3_001L
            val result = onlyBad.sendFrame(
                post = { _, connectMs, readMs ->
                    observed += connectMs to readMs
                    now += connectMs.toLong()
                    VoiceMediaPostResult.classify(null, false, "", connectMs.toLong())
                },
                prepare = { now += 1_200L },
            )
            assertEquals(1, result.attempts)
            assertFalse(result.ok)
            assertEquals(320 to 480, observed.last())
        }

        val selectedAfterCooldown = mutableListOf<String>()
        repeat(10) {
            now += 3_001L
            onlyBad.sendFrame { node, _, _ ->
                selectedAfterCooldown += node.domain
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
            }
        }
        assertTrue("a budget-truncated final timeout must never drop the only entry", selectedAfterCooldown.contains(bad.domain))
    }

    @Test
    fun p52_shortenedConnectTimeoutCountsAndDropsWhenSameFrameSucceeds() {
        val mediaSender = sender()
        var bad: String? = null
        var badFailures = 0
        repeat(500) {
            if (badFailures >= 3) return@repeat
            now += 3_001L
            var badSeenThisFrame = false
            var framePrepared = false
            val result = mediaSender.sendFrame(
                post = { node, connectMs, _ ->
                    if (bad == null) bad = node.domain
                    if (node.domain == bad) {
                        badSeenThisFrame = true
                        assertTrue("bad entry must receive a shortened but eligible connect timeout", connectMs in 400..799)
                        now += connectMs.toLong()
                        VoiceMediaPostResult.classify(null, false, "", connectMs.toLong())
                    } else {
                        now += 20L
                        VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
                    }
                },
                prepare = {
                    if (!framePrepared) {
                        now += 500L
                        framePrepared = true
                    }
                },
            )
            if (badSeenThisFrame) {
                assertTrue("same frame must succeed through another entry", result.ok)
                assertEquals(2, result.attempts)
                badFailures++
            }
        }
        assertEquals("three shortened-connect timeouts followed by same-frame successes count for C1a", 3, badFailures)

        val selectedAfterDrop = mutableListOf<String>()
        repeat(100) {
            now += 3_001L
            mediaSender.sendFrame { node, _, _ ->
                selectedAfterDrop += node.domain
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
            }
        }
        assertFalse("three qualifying failures must drop the bad entry for this call", selectedAfterDrop.contains(bad))
    }

    @Test
    fun p52_threeBudgetedAttemptsFitWithinTwoSeconds() {
        assertTrue("at least four eligible entries are required to prove the three-attempt cap", table.size >= 4)
        val startedAt = now
        val observed = mutableListOf<Pair<Int, Int>>()
        val result = sender().sendFrame { _, connectMs, readMs ->
            observed += connectMs to readMs
            when (observed.size) {
                1 -> {
                    now += 500L
                    VoiceMediaPostResult.classify(503, true, "", 500)
                }
                2 -> {
                    now += 300L
                    VoiceMediaPostResult.classify(503, true, "", 300)
                }
                3 -> {
                    now += 200L
                    VoiceMediaPostResult.classify(503, true, "", 200)
                }
                else -> {
                    now += 10L
                    VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 10)
                }
            }
        }

        assertEquals(3, result.attempts)
        assertEquals(listOf(800 to 1_200, 600 to 900, 480 to 720), observed)
        assertTrue("third attempt must leave at least the minimum budget", VoiceV4MediaEntrySender.FRAME_BUDGET_MS - (now - startedAt).toInt() >= 600)
        assertTrue("all attempt work must fit within the two-second frame budget", now - startedAt <= 2_000L)
    }
}
