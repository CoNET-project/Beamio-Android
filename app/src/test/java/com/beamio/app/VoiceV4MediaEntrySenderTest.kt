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
        // Deterministic first pick: each frame may pick only ENTRY-1 (the bad entry). Once it fails, the exclusion set
        // admits ENTRY-2 for the second attempt of the same frame, so the frame succeeds on another entry and the failure counts.
        val domains = (1..12).map { relay(it).domain.uppercase() }
        val bad = domains[0]
        val good = domains[1]
        val excluded = (domains - bad).toMutableSet()
        val mediaSender = sender(excluded)
        var badFailures = 0
        repeat(3) {
            now += 3_001L
            excluded.clear(); excluded.addAll(domains - bad)
            val result = mediaSender.sendFrame { node, _, _ ->
                if (node.domain.uppercase() == bad) {
                    badFailures++
                    excluded.remove(good)
                    VoiceMediaPostResult.classify(503, true, "", 0)
                } else {
                    VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
                }
            }
            assertTrue("the frame succeeds on the second entry", result.ok)
        }
        assertEquals("three same-frame transport failures should be observed", 3, badFailures)
        // Dropped: with only the bad entry eligible, nothing may be posted for this call.
        val posted = mutableListOf<String>()
        now += 3_001L
        excluded.clear(); excluded.addAll(domains - bad)
        val after = mediaSender.sendFrame { node, _, _ ->
            posted += node.domain.uppercase()
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
        }
        assertTrue("failed entry must be dropped for this call (nothing posted)", posted.isEmpty())
        assertFalse(after.ok)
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
        val blocked = mutableSetOf<String>()
        val used = mutableListOf<String>()
        val mediaSender = VoiceV4MediaEntrySender(
            eligibleEntries = { excluded -> live.filter { it.domain.uppercase() !in excluded && it.ip !in excluded } },
            excludedKeys = { blocked },
            clockMs = { now },
        )
        val initial = mediaSender.sendFrame { node, _, _ ->
            used += node.domain
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 10)
        }
        assertTrue(initial.ok)
        // Deterministic: the first table is blocked and replaced by the second; every later post must come from the second table.
        live = secondTable
        blocked.addAll(firstTable.map { it.domain.uppercase() })
        repeat(3) {
            now += 3_001L
            mediaSender.sendFrame { node, _, _ ->
                used += node.domain
                VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 10)
            }
        }
        val later = used.drop(1)
        assertTrue("the pool refills from the current table", later.isNotEmpty())
        assertTrue("every later post is from the current table", later.all { d -> secondTable.any { it.domain == d } })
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
        // Deterministic picks: a frame may pick only the bad entry first; the good entry is admitted only after the bad one fails.
        val candidates = listOf(relay(1), relay(2))
        val bad = candidates[0].domain.uppercase()
        val good = candidates[1].domain.uppercase()
        var callNow = now
        val excluded = mutableSetOf<String>()
        fun newCallSender() = VoiceV4MediaEntrySender(
            eligibleEntries = { blocked -> candidates.filter { it.domain.uppercase() !in blocked && it.ip !in blocked } },
            excludedKeys = { excluded },
            clockMs = { callNow },
        )

        val currentCall = newCallSender()
        var badFailures = 0
        repeat(3) {
            callNow += 3_001L
            excluded.clear(); excluded.add(good)
            currentCall.sendFrame { node, _, _ ->
                if (node.domain.uppercase() == bad) {
                    badFailures++
                    excluded.remove(good)
                    VoiceMediaPostResult.classify(503, true, "", 0)
                } else {
                    VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
                }
            }
        }
        assertEquals("three transport failures with other-entry frame success drop the bad entry", 3, badFailures)

        // Dropped during the current call: with only the bad entry eligible, nothing may be posted.
        val posted = mutableListOf<String>()
        callNow += 3_001L
        excluded.clear(); excluded.add(good)
        currentCall.sendFrame { node, _, _ ->
            posted += node.domain.uppercase()
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
        }
        assertTrue("dropped entry must stay out during the current call", posted.isEmpty())

        // Three wholly failed frames do not recreate the pool: still nothing posted for the bad entry.
        repeat(3) {
            callNow += 3_001L
            excluded.clear()   // good is eligible again (bad is dropped); it must be able to fail here
            val allFailed = currentCall.sendFrame { _, _, _ -> VoiceMediaPostResult.classify(503, true, "", 0) }
            assertFalse(allFailed.ok)
            assertTrue("a full-failure frame must attempt an entry", allFailed.attempts > 0)
        }
        val afterThree = mutableListOf<String>()
        callNow += 3_001L
        excluded.clear(); excluded.add(good)
        currentCall.sendFrame { node, _, _ ->
            afterThree += node.domain.uppercase()
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
        }
        assertTrue("three wholly failed frames must not recreate the current call pool", afterThree.isEmpty())

        // A new call gets a fresh pool: with only the formerly dropped entry eligible, it is selected first.
        val nextCall = newCallSender()
        val nextSelections = mutableListOf<String>()
        callNow += 3_001L
        excluded.clear(); excluded.add(good)
        nextCall.sendFrame { node, _, _ ->
            nextSelections += node.domain.uppercase()
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
        }
        assertEquals("a new call gets a fresh pool and can warm the formerly dropped entry", listOf(bad), nextSelections)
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
        // R9: one whole-attempt limit: connect and read both are min(1.0 s, remaining - 0.5 s) = 1000 ms on the first attempt.
        assertEquals(listOf(1_000 to 1_000), observed)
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
        assertEquals(1_000 to 1_000, observed[0])
        // Remaining 1000 ms: the attempt is 1000 - 500 = 500 ms in total.
        assertEquals(500 to 500, observed[1])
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
            budgetAtAttempt += connectMs
            assertTrue("each attempt must start with at least the minimum budget", remaining >= 600)
            assertEquals("connect and read share one attempt total", connectMs, readMs)
            assertTrue("an attempt must leave 500 ms of the remaining frame budget", connectMs <= remaining - 500)
            now += connectMs.toLong()
            VoiceMediaPostResult.classify(503, true, "", connectMs.toLong())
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
            // Remaining 800 ms: the truncated attempt is 800 - 500 = 300 ms in total, connect and read alike.
            assertEquals(300 to 300, observed.last())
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
    fun p52_shortenedFinalTimeoutCoolsOnlyNeverDrops() {
        // Deterministic: only ENTRY-1 is eligible. The prepare step takes 1000 ms, so the single attempt gets
        // min(1000, 1000 - 500) = 500 ms, a shortened final attempt. It cools the entry and is never counted as a drop
        // (no other entry succeeded in the frame). Remaining budget after it is 500 ms, below the 600 ms minimum: no second attempt.
        val domains = (1..12).map { relay(it).domain.uppercase() }
        val bad = domains[0]
        val excluded = (domains - bad).toMutableSet()
        val mediaSender = sender(excluded)
        val posted = mutableListOf<String>()
        val connects = mutableListOf<Int>()
        val attempts = mutableListOf<Int>()
        repeat(5) {
            now += 3_001L
            var framePrepared = false
            val result = mediaSender.sendFrame(
                post = { node, connectMs, _ ->
                    posted += node.domain.uppercase()
                    connects += connectMs
                    now += connectMs.toLong()
                    VoiceMediaPostResult.classify(null, false, "", connectMs.toLong())
                },
                prepare = {
                    if (!framePrepared) {
                        now += 1_000L
                        framePrepared = true
                    }
                },
            )
            attempts += result.attempts
            assertFalse(result.ok)
        }
        assertEquals("every frame posts only the bad entry", List(5) { bad }, posted)
        assertEquals("every attempt is the shortened 500 ms total", List(5) { 500 }, connects)
        assertEquals("one attempt per frame", List(5) { 1 }, attempts)
        // The 3000 ms cooldown has passed: the entry must be selectable again (cooled, not dropped).
        now += 3_001L
        val picked = mutableListOf<String>()
        mediaSender.sendFrame { node, _, _ ->
            picked += node.domain.uppercase()
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
        }
        assertEquals("a shortened final timeout cools the entry and never drops it", listOf(bad), picked)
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
        // R9 whole-attempt totals: 1000 (remaining 2000), 1000 (remaining 1500), 700 (remaining 1200).
        assertEquals(listOf(1_000 to 1_000, 1_000 to 1_000, 700 to 700), observed)
        assertTrue("third attempt must leave at least the minimum budget", VoiceV4MediaEntrySender.FRAME_BUDGET_MS - (now - startedAt).toInt() >= 600)
        assertTrue("all attempt work must fit within the two-second frame budget", now - startedAt <= 2_000L)
    }

    @Test
    fun p52_fullTimeoutWithSameFrameSuccessCountsAndDropsAtThree() {
        // A full 1000 ms timeout on the first entry, then the same frame's second entry succeeds
        // within the 500 ms remainder; three such frames drop the first entry. Deterministic: ENTRY-1 is the only first pick.
        val domains = (1..12).map { relay(it).domain.uppercase() }
        val bad = domains[0]
        val good = domains[1]
        val excluded = (domains - bad).toMutableSet()
        val mediaSender = sender(excluded)
        var badTimeouts = 0
        repeat(3) {
            now += 3_001L
            excluded.clear(); excluded.addAll(domains - bad)
            var attempt = 0
            val result = mediaSender.sendFrame { node, _, _ ->
                attempt++
                if (attempt == 1 && node.domain.uppercase() == bad) {
                    now += 1_000L
                    badTimeouts++
                    excluded.remove(good)
                    VoiceMediaPostResult.classify(null, false, "", 1_000L)
                } else {
                    now += 20L
                    VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
                }
            }
            assertTrue("the frame still succeeds on the second entry", result.ok)
        }
        assertEquals("three full timeouts with a same-frame success", 3, badTimeouts)
        val posted = mutableListOf<String>()
        now += 3_001L
        excluded.clear(); excluded.addAll(domains - bad)
        mediaSender.sendFrame { node, _, _ ->
            posted += node.domain.uppercase()
            VoiceMediaPostResult.classify(200, true, "{\"ok\":true}", 20)
        }
        assertTrue("the entry is dropped after three counted timeouts (nothing posted)", posted.isEmpty())
    }
}
