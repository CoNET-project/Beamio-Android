package com.beamio.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Node pool, shell side: a relay is never chosen from a node that shares a mailbox's route key ID
 * (its domain), even when that node sits on another IP. Warm sets are passed explicitly, so no probe runs here.
 */
class NodePoolShellSelectionTest {
    private val ownRoute = "OWN-ROUTE-ARMOR"
    private val callerRoute = "CALLER-ROUTE-ARMOR"
    private val nodes = listOf(
        BeamioVoiceV3.Relay("ALPHA", "10.0.0.1", "ARMOR-ALPHA"),
        BeamioVoiceV3.Relay("BRAVO", "10.0.0.2", ownRoute),
        BeamioVoiceV3.Relay("CHARLIE", "10.0.0.3", callerRoute),
        // Same key ID as the caller's mailbox (CHARLIE), another IP and another armor: must not be picked.
        BeamioVoiceV3.Relay("CHARLIE", "10.0.0.30", "ARMOR-CHARLIE-SECOND"),
        BeamioVoiceV3.Relay("DELTA", "10.0.0.4", "ARMOR-DELTA"),
    )
    private val warm = nodes.map { it.ip }

    /** Negative: the caller's key ID excludes CHARLIE on every IP. Repeated, so a random pick cannot hide a leak. */
    @Test fun mailboxKeyIdExcludesTheSameDomainOnAnotherIp() {
        repeat(50) {
            val picked = checkNotNull(VoiceV4CalleeRelays.selectFor(nodes, ownRoute, callerRoute, null, warm))
            assertFalse(picked.first == "ARMOR-CHARLIE-SECOND" || picked.second == "ARMOR-CHARLIE-SECOND")
        }
    }

    /**
     * Positive control: with the key-ID rule the only two legal armors are ALPHA's and DELTA's. Voice and video are two
     * independent random picks, so one pair proves little: sample many times, every pick is legal, and both legal armors
     * show up across the samples.
     */
    @Test fun selectionStaysWithinTheTwoLegalNodes() {
        val legal = setOf("ARMOR-ALPHA", "ARMOR-DELTA")
        val seen = mutableSetOf<String>()
        repeat(200) {
            val picked = checkNotNull(VoiceV4CalleeRelays.selectFor(nodes, ownRoute, callerRoute, null, warm))
            assertTrue(picked.first in legal && picked.second in legal)
            seen += picked.first
            seen += picked.second
        }
        assertEquals(legal, seen)
    }

    /** Positive control: a warm node is the only media candidate, so a frame never probes a cold node. */
    @Test fun mediaCandidatesAreWarmNodesOnly() {
        val all = listOf(BeamioVoiceV3.Relay("ALPHA", "10.0.0.1", "ARMOR-A"), BeamioVoiceV3.Relay("BRAVO", "10.0.0.2", "ARMOR-B"))
        assertEquals(listOf("BRAVO"), warmMediaCandidates(all, emptySet(), setOf("10.0.0.2")).map { it.domain })
    }

    /** Negative: nothing warm means no media candidate; the frame then has no entry and asks for a refresh. */
    @Test fun mediaCandidatesEmptyWhenNothingIsWarm() {
        val all = listOf(BeamioVoiceV3.Relay("ALPHA", "10.0.0.1", "ARMOR-A"))
        assertEquals(emptyList<BeamioVoiceV3.Relay>(), warmMediaCandidates(all, emptySet(), emptySet()))
    }

    /** Negative: a blocked IP stays out even when it is warm. */
    @Test fun mediaCandidatesDropBlockedIpsEvenWhenWarm() {
        val all = listOf(BeamioVoiceV3.Relay("ALPHA", "10.0.0.1", "ARMOR-A"), BeamioVoiceV3.Relay("BRAVO", "10.0.0.2", "ARMOR-B"))
        assertEquals(listOf("BRAVO"), warmMediaCandidates(all, setOf("10.0.0.1"), setOf("10.0.0.1", "10.0.0.2")).map { it.domain })
    }

    /** A verified row without a route key, or with a non-label domain, never becomes a relay. */
    @Test fun verifiedRowsWithoutKeyOrWithBadDomainAreNotRelays() {
        val rows = listOf(
            network.conet.chat.BeamioChatPgpStore.SiNode("10.0.0.1", "alpha", "", "-----BEGIN PGP PUBLIC KEY BLOCK-----\nx"),
            network.conet.chat.BeamioChatPgpStore.SiNode("10.0.0.2", "BRAVO", "", ""),
            network.conet.chat.BeamioChatPgpStore.SiNode("10.0.0.3", "bad_domain", "", "-----BEGIN PGP PUBLIC KEY BLOCK-----\nx"),
        )
        assertEquals(listOf("ALPHA"), BeamioVoiceV3.RelayNodes.relaysFrom(rows).map { it.domain })
    }

    /**
     * Hangup delivery: the snapshot taken under the call lock probes nothing; the sender picks its entry when it runs on
     * the terminal worker (warm first, then one probe). Behaviour is checked in VoiceV4HangupDeliveryTest.
     */
    @Test fun hangupDeliverySnapshotProbesNothingUnderTheLock() {
        val port = File("src/main/java/com/beamio/app/VoiceV4HttpPort.kt").readText()
        val delivery = port.substringAfter("override fun endDelivery(").substringBefore("override fun media(")
        assertTrue(delivery.contains("routing.entryPick(target)"))
        assertFalse(delivery.contains("routing.entry("))
        assertFalse(delivery.contains("routing.warmEntry("))
        assertFalse(delivery.contains("getRandomNode("))
        assertTrue(delivery.contains("pick.warm() ?: pick.probe()"))
    }
}
