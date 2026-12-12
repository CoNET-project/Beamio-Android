package com.beamio.app

import java.io.File
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.beamio.app.BeamioNativeBusy.Occupant

/**
 * E1: one busy function for the incoming reject, the dial reject, the page's live event and the SDK provider.
 * Pure rule first; the source checks pin the production readers that need Telecom and the live activities.
 * Mutation notes sit beside each case (M-n); a mutation that breaks the case must turn it red.
 */
class BeamioE1BusyRejectTest {
    private val telecomSource = File("src/main/java/com/beamio/app/BeamioTelecomService.kt").readText()
    private val windowSource = File("src/main/java/com/beamio/app/IncomingCallActivity.kt").readText()
    private val busySource = File("src/main/java/com/beamio/app/BeamioNativeBusy.kt").readText()

    @After
    fun restoreSource() {
        BeamioNativeBusy.occupantSource = { emptyList() }
    }

    /**
     * M-1: with no call at all the device is not busy, for every ask. A mutation that counts an empty list as busy (busyExcluding
     * answers true on nothing, or isBusy() is true with no occupants) turns the first or the last assertion red.
     */
    @Test
    fun noCallIsNotBusy() {
        assertFalse(BeamioNativeBusy.busyExcluding(emptyList(), listOf("c2", "s2")))
        BeamioNativeBusy.occupantSource = { emptyList() }
        assertFalse(BeamioNativeBusy.isBusyExcluding(listOf("c2", "s2")))
        assertFalse(BeamioNativeBusy.isBusy())
    }

    /** E1-1: a shown window that still rings is busy for a second incoming call. M-2 drops the window occupant. */
    @Test
    fun ringingWindowShownIsBusy() {
        val window = Occupant(
            "c1", "",
            counts = BeamioNativeBusy.windowCounts(showing = true, ringing = true, heldByTelecom = false),
            identityKeys = setOf("c1"),
        )
        assertTrue(BeamioNativeBusy.busyExcluding(listOf(window), listOf("c2", "s2")))
        assertTrue(busySource.contains("BeamioTelecomService.windowOccupant()"))
    }

    /** E1-1 with the Telecom connection: an active call is busy for an incoming call. M-3 brings back anotherCallOwnsChrome. */
    @Test
    fun connectedCallIsBusyForIncoming() {
        BeamioNativeBusy.occupantSource = { listOf(Occupant("c1", "s1", counts = true)) }
        assertTrue(BeamioNativeBusy.isBusyExcluding(listOf("c2", "s2")))
        assertFalse(telecomSource.contains("anotherCallOwnsChrome"))
    }

    /** A dialing call (Telecom DIALING, no window) counts for an incoming call. M-4 removes DIALING from the counted states. */
    @Test
    fun dialingWithoutWindowIsBusyForIncoming() {
        BeamioNativeBusy.occupantSource = { listOf(Occupant("d1", "", counts = true, identityKeys = setOf("d1"))) }
        assertTrue(BeamioNativeBusy.isBusyExcluding(listOf("c2", "s2")))
        assertTrue(
            telecomSource.contains("Connection.STATE_DIALING, Connection.STATE_ACTIVE, Connection.STATE_HOLDING -> true"),
        )
    }

    /** A connection that has ended (not counted) does not block. M-5 counts the ended state. */
    @Test
    fun endedNotYetClearedIsNotBusy() {
        BeamioNativeBusy.occupantSource = { listOf(Occupant("c1", "s1", counts = false, identityKeys = setOf("c1", "s1"))) }
        assertFalse(BeamioNativeBusy.isBusyExcluding(listOf("c2", "s2")))
        assertTrue(telecomSource.contains("else -> false"))
    }

    /** E1-4: a leftover claim key alone is not a call. M-6 counts claimed keys in the occupants. */
    @Test
    fun claimKeyAloneIsNotBusy() {
        BeamioNativeBusy.occupantSource = { emptyList() }
        assertFalse(BeamioNativeBusy.isBusyExcluding(listOf("c2", "s2")))
        val rows = telecomSource.substringAfter("internal fun busyOccupants()").substringBefore("\n        }\n")
        assertFalse(rows.contains("claimedChromeKeys"))
    }

    /**
     * E1-2: a second delivery of the same call is excluded by any identity key, not only callId. M-7 compares callId only:
     * excluding by the sessionId alone must still recognise the call.
     */
    @Test
    fun sameCallRedeliveryExcludedByAnyIdentityKey() {
        val call = Occupant("c1", "", counts = true, identityKeys = setOf("c1", "s1", "orig1"))
        assertFalse(BeamioNativeBusy.busyExcluding(listOf(call), listOf("c1")))
        assertFalse(BeamioNativeBusy.busyExcluding(listOf(call), listOf("x", "s1")))
        assertFalse(BeamioNativeBusy.busyExcluding(listOf(call), listOf("orig1")))
        assertTrue(BeamioNativeBusy.busyExcluding(listOf(call), listOf("c2", "s2")))
    }

    /** E1-3: the three incoming call sites call the one function and no other busy check. M-8 switches one back. */
    @Test
    fun threeCallSitesUseOneFunction() {
        val reportIncomingSite = "if (BeamioNativeBusy.isBusyExcluding(listOf(callId, sessionId, nativeCallId)))"
        val showNotificationSite = "if (BeamioNativeBusy.isBusyExcluding(listOf(callId, sessionId, aliasCallId)))"
        val presentSite = "if (BeamioNativeBusy.isBusyExcluding(listOf(callId, sessionId)))"
        assertTrue(telecomSource.contains(reportIncomingSite))
        assertTrue(telecomSource.contains(showNotificationSite))
        assertTrue(windowSource.contains(presentSite))
        assertFalse(telecomSource.contains("anotherCallOwnsChrome"))
        assertFalse(windowSource.contains("anotherCallOwnsChrome"))
    }

    /** The busy reject still goes to the page as callBusyRejected and marks the key. Its key set is unchanged. M-9 changes the key. */
    @Test
    fun busyRejectStillEmitsCallBusyRejected() {
        assertTrue(telecomSource.contains("\"callBusyRejected\""))
        assertTrue(telecomSource.contains("if (!busyRejectKeys.add(key)) return"))
    }

    /**
     * E1-1 附加: a residual window with no Telecom connection and no claim key stops counting once its ring window ends.
     * Ringing (the ring clock) is the only thing that keeps it busy. M-10 drops the ring gate, so the window stays busy.
     */
    @Test
    fun ringWindowEndedWindowIsNotBusyAfterTimeout() {
        val expiredWindow = BeamioNativeBusy.windowCounts(showing = true, ringing = false, heldByTelecom = false)
        assertFalse(expiredWindow)
        BeamioNativeBusy.occupantSource = {
            listOf(Occupant("c1", "", counts = expiredWindow, identityKeys = setOf("c1")))
        }
        assertFalse(BeamioNativeBusy.isBusyExcluding(listOf("c2", "s2")))
        assertTrue(telecomSource.contains("keys.forEach { incomingRingClocks.remove(it) }"))
        assertTrue(telecomSource.contains("isIncomingRinging(it, \"\")"))
    }

    /**
     * The provider and the page answer both come from the one rule (G1, C3).
     * M-11: a provider that ignores the excluded ids, or keeps a rule of its own that does not exclude the caller's call, turns the
     * two provider assertions red (the own-call assertion first).
     */
    @Test
    fun providerAndPageAnswerShareOneRule() {
        BeamioNativeBusy.occupantSource = { listOf(Occupant("c1", "s1", counts = true)) }
        assertTrue(BeamioNativeBusy.provider()("c2", "s2"))
        assertFalse(BeamioNativeBusy.provider()("c1", "s1"))
        assertTrue(BeamioNativeBusy.isBusy())
        assertTrue(busySource.contains("fun busyExcluding("))
    }

    /**
     * E1-1 residual window, before the ring timeout: a shown window with no Telecom connection and no claim key counts while its
     * ring clock runs. M-12 drops the ring term from windowCounts (showing && heldByTelecom), which turns the busy assertions red.
     */
    @Test
    fun residualWindowBusyBeforeTimeout() {
        val counts = BeamioNativeBusy.windowCounts(showing = true, ringing = true, heldByTelecom = false)
        assertTrue(counts)
        BeamioNativeBusy.occupantSource = {
            listOf(Occupant("r1", "", counts = counts, identityKeys = setOf("r1")))
        }
        assertTrue(BeamioNativeBusy.isBusyExcluding(listOf("c2", "s2")))
        assertTrue(BeamioNativeBusy.isBusy())
    }

    /**
     * E1-1 residual window, after the ring timeout: the ring clock is gone, so the window stops counting. The reclaim is decided
     * before the timeout path runs and closes the window after it, when no Telecom connection and no claim key holds it.
     * M-13 removes the close from the timeout path, which turns the last assertion red.
     */
    @Test
    fun residualWindowReclaimedAfterTimeout() {
        assertFalse(BeamioNativeBusy.windowCounts(showing = true, ringing = false, heldByTelecom = false))
        BeamioNativeBusy.occupantSource = {
            listOf(Occupant("r1", "", counts = false, identityKeys = setOf("r1")))
        }
        assertFalse(BeamioNativeBusy.isBusyExcluding(listOf("c2", "s2")))
        val arm = telecomSource.substringAfter("private fun armIncomingRingTimeout(")
            .substringBefore("/** This incoming call still rings")
        val decided = arm.indexOf("isResidualIncomingWindow(callId, sessionId)")
        val timedOut = arm.indexOf("completeIncomingUserAction(")
        assertTrue(decided >= 0 && decided < timedOut)
        assertTrue(arm.contains("IncomingCallActivity.finishIfMatching(callId, sessionId)"))
    }

    /**
     * E1-1 reclaim must leave a window that a Telecom connection or a claim key still holds. The pure rule is false for either.
     * The decision reads the live connections and claim keys and passes both flags to the rule. M-14 passes false for both at that
     * call site (or drops the connection and claim reads), which turns the call-site assertions red.
     */
    @Test
    fun windowWithConnectionOrClaimKeyNotReclaimed() {
        assertFalse(BeamioNativeBusy.isResidualWindow(heldByTelecom = true, claimed = false))
        assertFalse(BeamioNativeBusy.isResidualWindow(heldByTelecom = false, claimed = true))
        assertTrue(BeamioNativeBusy.isResidualWindow(heldByTelecom = false, claimed = false))
        val decide = telecomSource.substringAfter("private fun isResidualIncomingWindow(").substringBefore("\n        }\n")
        assertTrue(decide.contains("BeamioNativeBusy.isResidualWindow(heldByTelecom = heldByTelecom, claimed = claimed)"))
        assertTrue(decide.contains("claimedChromeKeys.contains(it)"))
        assertTrue(decide.contains("conn.isIncomingCall() && conn.identityKeys().any { ids.contains(it) }"))
    }
}
