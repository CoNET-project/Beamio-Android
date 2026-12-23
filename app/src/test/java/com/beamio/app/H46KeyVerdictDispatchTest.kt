package com.beamio.app

import network.conet.chat.VoiceV4Wire as SdkVoiceV4Wire
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import java.io.File

/**
 * RULING-H46 R1: the observer's own decision ([BeamioNativeChatHooks.onCallKeyVerdict]) against a real host session,
 * cold slot, hand-over record and submit gate, for every way a call reaches its holder.
 */
class H46KeyVerdictDispatchTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    /** The shell around one host session. Its quiet and refused ends do what MainActivity does with the host session. */
    private class Shell(session: VoiceV4HostSession, val verdicts: ColdOfferVerdictGate = ColdOfferVerdictGate()) {
        val slot = VoiceV4ColdOfferSlot()
        val handed = HandedCalls()
        val gate = AnswerSubmitGate()
        val coldSeen = ArrayList<String>()
        val quiet = ArrayList<String>()
        val refused = ArrayList<String>()
        val dismissed = ArrayList<String>()
        val ports = BeamioNativeChatHooks.KeyVerdictPorts(
            coldTapped = { c, s -> slot.answeredFor(c, s) },
            handedToHost = { c, s -> handed.contains(c, s) },
            hostHoldsIncoming = { c, s -> session.holdsIncoming(c, s) },
            hostAnswerRegistered = { c, s -> session.answerRegistered(c, s) },
            submitGate = gate,
            coldSlot = { c, s, v ->
                coldSeen.add(v)
                verdicts.record(c, s, v, 0L)
            },
            endQuietly = { c, s ->
                quiet.add(c)
                session.endRefusedIncoming(c, s, "local_hangup")
            },
            endRefused = { c, s ->
                refused.add(c)
                session.endRefusedIncoming(c, s, AnswerFailure.INCOMING_REJECTED.cause)
            },
            dismissWindow = { c, _ -> dismissed.add(c) },
        )

        fun verdict(offer: JSONObject, verdict: String) = BeamioNativeChatHooks.onCallKeyVerdict(
            ports, offer.getString("callId"), offer.getString("sessionId"), verdict)

        fun beginSubmit(offer: JSONObject) =
            gate.begin(AnswerSubmitGate.keyOf(offer.getString("callId"), offer.getString("sessionId")))

        fun succeedSubmit(offer: JSONObject) =
            gate.succeed(AnswerSubmitGate.keyOf(offer.getString("callId"), offer.getString("sessionId")))
    }

    private fun body(offer: JSONObject, me: String) = VoiceV4ColdOfferSlot.body(offer, me)

    /** The path "page report": the host holds the call from `reportIncomingSystemCall`, nothing in the cold slot. */
    private fun pageReported(): VoiceV4HostAcceptTest.Rig {
        val rig = VoiceV4HostAcceptTest.Rig()
        check(rig.session.ready(rig.me))
        assertNull(rig.session.incoming(body(rig.offer, rig.me)))
        return rig
    }

    /** A second caller's offer with its own identifiers, signed like the fixture. */
    private fun nextOffer(rig: VoiceV4HostAcceptTest.Rig): JSONObject {
        val key = "0x" + "11".repeat(32)
        val offer = JSONObject(rig.offer.toString()).put("callId", "c3".repeat(16)).put("sessionId", "d4".repeat(16))
        for (role in listOf("cv", "cV")) {
            val channel = offer.getJSONObject(role)
            channel.getJSONObject("auth").put("sig", BeamioNativeEthSigner.signEip191(key,
                SdkVoiceV4Wire.authCanonical(offer.getString("callId"), offer.getString("sessionId"), role, channel)))
        }
        return offer.put("sig", BeamioNativeEthSigner.signEip191(key, SdkVoiceV4Wire.offerCanonical(offer)))
    }

    /** Puts the offer through the cold slot to the host; [tapped] answers it on the slot first. */
    private fun coldTakeover(rig: VoiceV4HostAcceptTest.Rig, shell: Shell, tapped: Boolean, release: Boolean) {
        val callId = rig.offer.getString("callId")
        val sessionId = rig.offer.getString("sessionId")
        check(rig.session.ready(rig.me))
        check(shell.slot.offer(body(rig.offer, rig.me), rig.created + 60_000L) { true })
        if (tapped) assertEquals(VoiceV4ColdOfferSlot.Answer.ACCEPTED,
            shell.slot.answer(callId, sessionId, rig.me, rig.now, false))
        shell.slot.markRung(callId, sessionId)
        assertNull(rig.session.incoming(body(rig.offer, rig.me)))
        if (release) {
            assertEquals(tapped, shell.slot.releaseToHost(callId, sessionId))
            shell.handed.add(callId, sessionId)
        }
    }

    private fun assertNothingSent(rig: VoiceV4HostAcceptTest.Rig) {
        rig.advanceTo(rig.now + 10_000L)
        assertEquals("no frame to the caller", emptyList<List<String>>(), rig.mailboxEnds)
    }

    @Test fun pageReportedRingingCallIsClearedAndTheNextCallRings() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        shell.verdict(rig.offer, "unconfirmed")
        assertEquals(listOf(rig.offer.getString("callId")), shell.quiet)
        assertEquals(emptyList<String>(), shell.dismissed)
        assertNull("the busy slot is free at once", rig.session.busyCall())
        val next = nextOffer(rig)
        assertNull("the next call is not refused as busy", rig.session.incoming(body(next, rig.me)))
        assertEquals(listOf(rig.offer.getString("callId"), next.getString("callId")), rig.rings)
        assertNothingSent(rig)
    }

    @Test fun pageReportedUnansweredMismatchIsClearedQuietly() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        shell.verdict(rig.offer, "deny_mismatch")
        assertEquals(1, shell.quiet.size)
        assertEquals(emptyList<String>(), shell.refused)
        assertNull(rig.session.busyCall())
        assertNothingSent(rig)
    }

    @Test fun pageReportedTappedUnconfirmedKeepsTheCall() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        shell.beginSubmit(rig.offer)
        check(rig.tap())
        shell.verdict(rig.offer, "unconfirmed")
        assertEquals("a kept call keeps its system window", emptyList<String>(), shell.dismissed)
        assertEquals(emptyList<String>(), shell.quiet)
        assertEquals(emptyList<String>(), shell.refused)
        assertNotNull(rig.session.busyCall())
        assertEquals(emptyList<String>(), rig.terminals())
    }

    @Test fun pageReportedTappedMismatchEndsOnce() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        shell.beginSubmit(rig.offer)
        check(rig.tap())
        shell.succeedSubmit(rig.offer)
        shell.verdict(rig.offer, "deny_mismatch")
        assertEquals(listOf(rig.offer.getString("callId")), shell.refused)
        assertEquals(emptyList<String>(), shell.quiet)
        assertNull(rig.session.busyCall())
        assertEquals("the page never took it over, so it is told", listOf("connection_lost"), rig.terminals())
        assertNothingSent(rig)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(0, rig.unadopted.size)
    }

    @Test fun aSubmitInProgressAloneCountsAsAnswered() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        shell.beginSubmit(rig.offer)
        shell.verdict(rig.offer, "unconfirmed")
        assertEquals("a kept call keeps its system window", emptyList<String>(), shell.dismissed)
        assertEquals(emptyList<String>(), shell.quiet)
        assertNotNull(rig.session.busyCall())
    }

    @Test fun aRegisteredAnswerAloneCountsAsAnswered() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        check(rig.tap())
        shell.verdict(rig.offer, "unconfirmed")
        assertEquals("a kept call keeps its system window", emptyList<String>(), shell.dismissed)
        assertEquals(emptyList<String>(), shell.quiet)
        assertNotNull(rig.session.busyCall())
    }

    @Test fun handedColdCallNotTappedIsCleared() {
        val rig = VoiceV4HostAcceptTest.Rig()
        val shell = Shell(rig.session)
        coldTakeover(rig, shell, tapped = false, release = true)
        shell.verdict(rig.offer, "unconfirmed")
        assertEquals(1, shell.quiet.size)
        assertNull(rig.session.busyCall())
        assertNothingSent(rig)
    }

    @Test fun handedColdCallTappedIsKeptThenEndsOnMismatch() {
        val rig = VoiceV4HostAcceptTest.Rig()
        val shell = Shell(rig.session)
        coldTakeover(rig, shell, tapped = true, release = true)
        check(rig.tap())
        shell.verdict(rig.offer, "unconfirmed")
        assertNotNull(rig.session.busyCall())
        shell.verdict(rig.offer, "deny_mismatch")
        assertEquals(1, shell.refused.size)
        assertNull(rig.session.busyCall())
        assertNothingSent(rig)
    }

    @Test fun heldByBothTheSlotAndTheHostFollowsTheSameRule() {
        val tapped = VoiceV4HostAcceptTest.Rig()
        val tappedShell = Shell(tapped.session)
        coldTakeover(tapped, tappedShell, tapped = true, release = false)
        tappedShell.verdict(tapped.offer, "unconfirmed")
        assertEquals(listOf("unconfirmed"), tappedShell.coldSeen)
        assertEquals(emptyList<String>(), tappedShell.quiet)
        assertNotNull(tapped.session.busyCall())

        val ringing = VoiceV4HostAcceptTest.Rig()
        val ringingShell = Shell(ringing.session)
        coldTakeover(ringing, ringingShell, tapped = false, release = false)
        ringingShell.verdict(ringing.offer, "unconfirmed")
        assertEquals(1, ringingShell.quiet.size)
        assertNull(ringing.session.busyCall())
    }

    @Test fun aTapHeldOnlyByTheColdSlotIsLeftToTheSlot() {
        val rig = VoiceV4HostAcceptTest.Rig()
        val shell = Shell(rig.session)
        check(shell.slot.offer(body(rig.offer, rig.me), rig.created + 60_000L) { true })
        shell.slot.answer(rig.offer.getString("callId"), rig.offer.getString("sessionId"), rig.me, rig.now, false)
        shell.verdict(rig.offer, "unconfirmed")
        assertEquals(listOf("unconfirmed"), shell.coldSeen)
        assertEquals(emptyList<String>(), shell.quiet)
        assertEquals(emptyList<String>(), shell.refused)
        assertEquals(emptyList<String>(), shell.dismissed)
    }

    @Test fun aCallNeitherHolderHasClosesItsWindowAsBefore() {
        val rig = VoiceV4HostAcceptTest.Rig()
        val shell = Shell(rig.session)
        shell.verdict(rig.offer, "unconfirmed")
        assertEquals(listOf(rig.offer.getString("callId")), shell.dismissed)
        assertEquals(emptyList<String>(), shell.quiet)
    }

    @Test fun anotherCallsVerdictLeavesThisOneRinging() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        shell.verdict(nextOffer(rig), "deny_mismatch")
        assertEquals(emptyList<String>(), shell.quiet)
        assertNotNull(rig.session.busyCall())
    }

    @Test fun aPassVerdictChangesNothing() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        shell.verdict(rig.offer, "pass_same")
        assertEquals(emptyList<String>(), shell.quiet)
        assertEquals(emptyList<String>(), shell.dismissed)
        assertNotNull(rig.session.busyCall())
    }

    @Test fun anOutgoingCallIsNeverEndedByAVerdict() {
        val rig = VoiceV4SetupTerminalReportTest.CallerRig()
        check(rig.session.ready(rig.me))
        val created = rig.session.createOffer(1L, JSONObject().put("eoa", rig.me).put("to", rig.peer))
        assertEquals(created.toString(), true, created.opt("ok"))
        val offer = created.getJSONObject("result").getJSONObject("offer")
        assertFalse(rig.session.holdsIncoming(offer.getString("callId"), offer.getString("sessionId")))
        val shell = Shell(rig.session)
        shell.verdict(offer, "deny_mismatch")
        assertEquals(emptyList<String>(), shell.quiet)
        assertEquals(emptyList<String>(), shell.refused)
        assertFalse(rig.session.endRefusedIncoming(offer.getString("callId"), offer.getString("sessionId"), "local_hangup"))
        assertNotNull(rig.session.busyCall())
    }

    @Test fun aVerdictRecordedBeforeTheHostHeldTheCallDoesNotLeaveItHeld() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        assertTrue(BeamioNativeChatHooks.endUnringable(
            shell.ports, rig.offer.getString("callId"), rig.offer.getString("sessionId")))
        assertNull(rig.session.busyCall())
        assertEquals("the recorded verdict is not handed to the cold slot again", emptyList<String>(), shell.coldSeen)
        assertNothingSent(rig)
    }

    @Test fun anAnsweredCallIsNotEndedBeforeRing() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        check(rig.tap())
        assertFalse(BeamioNativeChatHooks.endUnringable(
            shell.ports, rig.offer.getString("callId"), rig.offer.getString("sessionId")))
        assertNotNull(rig.session.busyCall())
    }

    /**
     * The SDK does not announce a re-check that passes at create: the record stays unconfirmed. The call that was built
     * must stay, through the ring check, the kept-tap deadline and the call's own deadline.
     */
    @Test fun firstUnconfirmedThenPassedRecheckKeepsTheCall() {
        val verdicts = ColdOfferVerdictGate()
        val rig = VoiceV4HostAcceptTest.Rig(verdictOf = { c, s -> verdicts.lastVerdict(c, s) })
        val shell = Shell(rig.session, verdicts)
        val callId = rig.offer.getString("callId")
        val sessionId = rig.offer.getString("sessionId")
        check(rig.session.ready(rig.me))
        assertNull(rig.session.incoming(body(rig.offer, rig.me)))
        shell.beginSubmit(rig.offer)
        check(rig.tap())
        shell.verdict(rig.offer, "unconfirmed")
        assertEquals("a kept call keeps its system window", emptyList<String>(), shell.dismissed)
        rig.nativeAllowed = true
        rig.session.replayUnlock()
        rig.bothListens()
        assertEquals("create passed: the accept left", 1, rig.nativeSends.size)
        rig.activeCb!!.invoke()
        shell.succeedSubmit(rig.offer)
        assertEquals("unconfirmed", verdicts.lastVerdict(callId, sessionId))
        assertFalse(BeamioNativeChatHooks.endUnringable(shell.ports, callId, sessionId))
        assertEquals(HeldDeadlineAction.Action.NONE,
            HeldDeadlineAction.decide(kept = true, passSeen = false, hostHolds = rig.session.owns(callId, sessionId)))
        rig.advanceTo(rig.created + 60_000L)
        assertTrue(rig.session.isActive(callId, sessionId))
        assertEquals(emptyList<String>(), rig.terminals())
        assertEquals(emptyList<String>(), shell.quiet)
        assertEquals(emptyList<String>(), shell.refused)
    }

    /** The one end the page is not told about: it may have sent its accept and would answer a loss with a cancel. */
    @Test fun aTakenOverCallThatIsNotConnectedEndsWithoutTellingThePage() {
        val rig = VoiceV4HostAcceptTest.Rig()
        val shell = Shell(rig.session)
        shell.beginSubmit(rig.offer)
        rig.answerAndResume()
        shell.verdict(rig.offer, "deny_mismatch")
        assertEquals(1, shell.refused.size)
        assertNull(rig.session.busyCall())
        assertEquals(emptyList<String>(), rig.terminals())
        assertNothingSent(rig)
        assertEquals(emptyList<String>(), rig.terminals())
    }

    /** The native accept is out but its send result is unknown: the host must not follow it with a cancel. */
    @Test fun aNativeAcceptThatMayBeOutIsNotFollowedByACancel() {
        val rig = VoiceV4HostAcceptTest.Rig()
        val shell = Shell(rig.session)
        rig.sendResult = false
        rig.nativelyAnswered()
        shell.verdict(rig.offer, "deny_mismatch")
        assertNull(rig.session.busyCall())
        assertNothingSent(rig)
    }

    @Test fun aConnectedCallWithAMismatchTellsThePage() {
        val rig = VoiceV4HostAcceptTest.Rig()
        val shell = Shell(rig.session)
        shell.beginSubmit(rig.offer)
        rig.answerAndResume()
        rig.bothListens()
        rig.activeCb!!.invoke()
        shell.verdict(rig.offer, "deny_mismatch")
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertNull(rig.session.busyCall())
        assertNothingSent(rig)
    }

    @Test fun anAccountSwitchEndsAKeptHostCallWithoutAFrame() {
        val rig = pageReported()
        val shell = Shell(rig.session)
        check(rig.tap())
        shell.verdict(rig.offer, "unconfirmed")
        assertNotNull("the call is still held when the account changes", rig.session.busyCall())
        val other = "0x" + "9".repeat(40)
        rig.switchedTo = other
        check(rig.session.ready(other))
        assertNull(rig.session.busyCall())
        assertNothingSent(rig)
    }

    @Test fun anAccountSwitchEndsAKeptColdTapAsRefused() {
        val rig = VoiceV4HostAcceptTest.Rig()
        val slot = VoiceV4ColdOfferSlot()
        val callId = rig.offer.getString("callId")
        val sessionId = rig.offer.getString("sessionId")
        check(slot.offer(body(rig.offer, rig.me), rig.created + 60_000L) { true })
        slot.answer(callId, sessionId, rig.me, rig.now, false)
        slot.markKept(callId, sessionId)
        val kept = slot.keptNow()
        assertNotNull(slot.takeUnadoptedAnswer("0x" + "9".repeat(40), rig.now))
        assertEquals(HeldDeadlineAction.Action.REFUSED_END,
            HeldDeadlineAction.decide(kept, passSeen = false, hostHolds = false))
        val activity = source("MainActivity.kt")
        val path = activity.substringAfter("private fun endUnadoptedAnswer(").substringBefore("\n    }")
        assertTrue(path.contains("HeldDeadlineAction.decide(kept, passSeen = false, hostHolds)"))
        assertTrue(path.indexOf("endRefusedAnswer(") in 0 until path.indexOf("endHeldUnadopted("))
        val refused = activity.substringAfter("internal fun endRefusedAnswer(").substringBefore("\n        }")
        assertFalse("the refused end sends nothing", refused.contains("callerUnadoptedNotice"))
    }

    @Test fun theKeptTapDeadlineLeavesAHostHeldCall() {
        assertEquals(HeldDeadlineAction.Action.NONE,
            HeldDeadlineAction.decide(kept = true, passSeen = false, hostHolds = true))
        val expiry = source("MainActivity.kt").substringAfter("internal fun endExpiredUnadoptedAnswer(")
            .substringBefore("\n        }\n")
        assertTrue(expiry.contains("HeldDeadlineAction.decide(kept, passSeen, hostHolds)"))
    }

    /** Source check only: the shell is wired to the decision and to the host session ends. */
    @Test fun theShellIsWiredToTheDecision() {
        val hooks = source("BeamioNativeChatHooks.kt")
        val observer = hooks.substringAfter("BeamioConetChatModule.callKeyVerdictObserver = {").substringBefore("\n        }")
        assertTrue(observer.contains("onCallKeyVerdict(verdictPorts, callId, sessionId, verdict)"))
        assertTrue(hooks.contains("hostHoldsIncoming = { c, s -> MainActivity.holdsIncomingVoiceV4(c, s) }"))
        assertTrue(hooks.contains("endQuietly = { c, s -> MainActivity.endHandedUnanswered(app, c, s) }"))
        val activity = source("MainActivity.kt")
        val quiet = activity.substringAfter("internal fun endHandedUnanswered(").substringBefore("\n        }")
        assertTrue(quiet.contains("endRefusedIncoming(callId, sessionId, \"local_hangup\")"))
        val refused = activity.substringAfter("internal fun endHandedRefused(").substringBefore("\n        }")
        val host = refused.indexOf("endRefusedIncoming(callId, sessionId, AnswerFailure.INCOMING_REJECTED.cause)")
        assertTrue(host in 0 until refused.indexOf("activity.endAnswerExplicitly("))
        val ring = activity.substringAfter("override fun ring(call: VoiceV4BridgeLedger.Call, peer: String)")
            .substringBefore("override fun dial(")
        assertTrue(ring.contains("BeamioNativeChatHooks.endUnringable(applicationContext, call.callId, call.sessionId)"))
        val report = activity.substringAfter("val error = voiceV4.incoming(c.args)").substringBefore("return if (error == null)")
        assertTrue(report.contains("error == \"busy\" &&"))
        assertTrue(report.contains("!VoiceV4ColdOffer.verdictBlocks("))
    }

    private fun source(name: String) = File("src/main/java/com/beamio/app/$name").readText()
}
