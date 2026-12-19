package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B6 §3 and §5.1: the callee's pick excludes both mailboxes (IP and armor) and never chooses a node whose domain is not one label.
 * Pair values are OpenPGP public **armors** (relayArmor), not domain labels. */
class VoiceV4CalleeRelaysTest {
    private val ownRoute = "OWN-ROUTE-ARMOR"
    private val callerRoute = "CALLER-ROUTE-ARMOR"
    private val nodes = listOf(
        BeamioVoiceV3.Relay("ALPHA", "10.0.0.1", "ARMOR-ALPHA"),
        BeamioVoiceV3.Relay("BRAVO", "10.0.0.2", ownRoute),
        BeamioVoiceV3.Relay("CHARLIE", "10.0.0.3", callerRoute),
        BeamioVoiceV3.Relay("DELTA", "10.0.0.4", "ARMOR-DELTA"),
        BeamioVoiceV3.Relay("ECHO", "10.0.0.5", "ARMOR-ECHO"),
        BeamioVoiceV3.Relay("bad.domain", "10.0.0.6", "ARMOR-BAD"),
    )
    /** DELTA sits on the callee's own mailbox IP, ECHO on the caller's mailbox IP. */
    private val excludeIps = setOf("10.0.0.4", "10.0.0.5")
    private val excludeArmors = listOf(ownRoute, callerRoute)

    /** Positive control: ALPHA is the only node that passes all four rules. */
    @Test fun onlyTheEligibleNodeRemains() {
        assertEquals(listOf("ALPHA"), VoiceV4CalleeRelays.eligible(nodes, excludeIps, excludeArmors).map { it.domain })
    }

    /** Every table IP counts as warm here, so no live probe runs: the picks come from the warm pool only. */
    private fun allWarm(table: List<BeamioVoiceV3.Relay>) = table.map { it.ip }

    /** Voice and video both get the eligible node's armor. */
    @Test fun voiceAndVideoBothComeFromTheEligiblePool() {
        assertEquals("ARMOR-ALPHA" to "ARMOR-ALPHA",
            checkNotNull(VoiceV4CalleeRelays.choose(nodes, excludeIps, excludeArmors, allWarm(nodes))))
    }

    /** With two eligible nodes, each pick is one of their armors and never an excluded one. */
    @Test fun twoEligibleNodesGiveTwoPicksFromThePool() {
        val pool = nodes + BeamioVoiceV3.Relay("ZULU", "10.0.0.9", "ARMOR-ZULU")
        val pair = checkNotNull(VoiceV4CalleeRelays.choose(pool, excludeIps, excludeArmors, allWarm(pool)))
        assertTrue(pair.first in setOf("ARMOR-ALPHA", "ARMOR-ZULU") && pair.second in setOf("ARMOR-ALPHA", "ARMOR-ZULU"))
    }

    /** Negative: when only mailbox nodes are left, no node can be chosen. B6 §3 then treats the accept as not announced. */
    @Test fun onlyMailboxNodesLeftMeansNoChoice() {
        val mailboxOnly = nodes.filter { it.domain != "ALPHA" }
        assertNull(VoiceV4CalleeRelays.choose(mailboxOnly, excludeIps, excludeArmors, allWarm(mailboxOnly)))
    }

    /** Negative: an empty table gives no choice. */
    @Test fun emptyTableMeansNoChoice() {
        assertNull(VoiceV4CalleeRelays.choose(emptyList(), excludeIps, excludeArmors, emptyList()))
    }

    /** The armor match ignores CR and surrounding spaces, so formatting cannot let a mailbox through. */
    @Test fun armorMatchIgnoresFormatting() {
        val spaced = listOf(BeamioVoiceV3.Relay("ALPHA", "10.0.0.1", " $callerRoute\r"))
        assertEquals(emptyList<String>(), VoiceV4CalleeRelays.eligible(spaced, emptySet(), listOf(callerRoute)).map { it.domain })
    }

    /** A dotted or lowercase domain is not a single uppercase label and is never chosen. */
    @Test fun nonLabelDomainIsNeverEligible() {
        val odd = listOf(BeamioVoiceV3.Relay("ALPHA.CONET", "10.0.0.1", "ARMOR-A"), BeamioVoiceV3.Relay("alpha", "10.0.0.2", "ARMOR-B"))
        assertEquals(emptyList<String>(), VoiceV4CalleeRelays.eligible(odd, emptySet(), emptyList()).map { it.domain })
    }

    /** The own mailbox IP excludes every node on that IP, whatever its domain, so the callee never picks a node sharing its mailbox. */
    @Test fun ownMailboxIpExcludesAnotherDomainOnTheSameIp() {
        val table = listOf(
            BeamioVoiceV3.Relay("OWNBOX", "10.0.0.20", ownRoute),
            BeamioVoiceV3.Relay("SHAREDIP", "10.0.0.20", "ARMOR-SHARED"),
        )
        assertNull(VoiceV4CalleeRelays.selectFor(table, ownRoute, callerRoute, null, emptyList()))
    }

    /** Positive control for the selection: a free node's armor is picked for both roles, and mailbox nodes are never picked. */
    @Test fun selectForPicksTheFreeNodeAndNeverAMailboxNode() {
        val table = listOf(
            BeamioVoiceV3.Relay("OWNBOX", "10.0.0.20", ownRoute),
            BeamioVoiceV3.Relay("SHAREDIP", "10.0.0.20", "ARMOR-SHARED"),
            BeamioVoiceV3.Relay("CALLERBOX", "10.0.0.21", callerRoute),
            BeamioVoiceV3.Relay("FREE", "10.0.0.30", "ARMOR-FREE"),
        )
        assertEquals("ARMOR-FREE" to "ARMOR-FREE", VoiceV4CalleeRelays.selectFor(table, ownRoute, callerRoute, null, allWarm(table)))
    }

    /** The callee's own mailbox IP from the chain record excludes the node on that IP even when its armor differs. */
    @Test fun calleeMailboxIpIsExcludedWhenGiven() {
        val table = listOf(
            BeamioVoiceV3.Relay("MAILIP", "10.0.0.40", "ARMOR-MAILIP"),
            BeamioVoiceV3.Relay("FREE", "10.0.0.30", "ARMOR-FREE"),
        )
        assertEquals("ARMOR-FREE" to "ARMOR-FREE", VoiceV4CalleeRelays.selectFor(table, ownRoute, callerRoute, "10.0.0.40", allWarm(table)))
    }
}
