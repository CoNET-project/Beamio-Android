package com.beamio.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** When the call screen of a tapped answer opens, and that it opens once and only for its own call. */
class DeferredAnswerScreenTest {
    private val call = DeferredAnswerScreen.Call("c1", "s1", "0x" + "a".repeat(40), 7L)
    private val key = listOf("AAAA000000000001", "AAAA000000000002")

    private fun armed() = DeferredAnswerScreen().apply { arm(call, key) }

    private fun mayDefer(
        host: Boolean = true, page: Boolean = true, visible: Boolean = true, locked: Boolean? = false,
        ids: List<String> = key,
    ) = DeferredAnswerScreen.mayDefer(host, page, visible, locked, ids)

    @Test fun onlyAHotAnswerInTheVisibleUnlockedAppWaits() {
        assertTrue(mayDefer())
        assertFalse("locked", mayDefer(locked = true))
        assertFalse("lock state unknown", mayDefer(locked = null))
        assertFalse("background", mayDefer(visible = false))
        assertFalse("cold answer", mayDefer(host = false))
        assertFalse("page not ready", mayDefer(page = false))
        assertFalse("accept cannot be recognised", mayDefer(ids = emptyList()))
    }

    @Test fun thisCallsAcceptOpensItOnce() {
        val screen = armed()
        assertTrue(screen.isWaiting())
        assertEquals(call, screen.onPageSend(listOf("AAAA000000000002")))
        assertFalse(screen.isWaiting())
        assertNull(screen.onPageSend(key))
        assertNull(screen.onActive("c1", "s1"))
        assertNull(screen.onWaitOver())
    }

    @Test fun anotherSendDoesNotOpenIt() {
        val screen = armed()
        assertNull("a send sealed to another key is not this call's accept", screen.onPageSend(listOf("BBBB000000000001")))
        assertNull("a send with no readable recipient is not this call's accept", screen.onPageSend(emptyList()))
        assertTrue(screen.isWaiting())
        assertEquals(call, screen.onWaitOver())
    }

    @Test fun activeOpensItOnceForItsOwnCall() {
        val screen = armed()
        assertNull(screen.onActive("c2", "s2"))
        assertNull(screen.onActive("c1", "s2"))
        assertEquals(call, screen.onActive("c1", "s1"))
        assertNull(screen.onWaitOver())
        assertNull(screen.onPageSend(key))
    }

    @Test fun theLimitOrLeavingTheScreenOpensItOnce() {
        val screen = armed()
        assertEquals(call, screen.onWaitOver())
        assertNull(screen.onWaitOver())
        assertNull(screen.onActive("c1", "s1"))
        assertEquals(1_800L, DeferredAnswerScreen.MAX_WAIT_MS)
    }

    @Test fun itsEndCancelsItAndAnotherCallsEndDoesNot() {
        val screen = armed()
        assertFalse(screen.cancel("c2", "s2"))
        assertTrue(screen.isWaiting())
        assertTrue(screen.cancel("c1", "s1"))
        assertNull(screen.onWaitOver())
        screen.arm(call, key)
        screen.cancelAll()
        assertNull(screen.onPageSend(key))
    }

    @Test fun aNewCallReplacesTheWaitingOne() {
        val screen = armed()
        val next = call.copy(callId = "c2", sessionId = "s2")
        screen.arm(next, listOf("CCCC000000000001"))
        assertNull(screen.onPageSend(key))
        assertNull(screen.onActive("c1", "s1"))
        assertEquals(next, screen.onPageSend(listOf("CCCC000000000001")))
    }

    /** The state, timer, tag and address begin at the tap; opening later repeats nothing and loses nothing. */
    @Test fun theIdentityOfTheWaitingCallIsKept() {
        val peer = "0x" + "b".repeat(40)
        assertTrue(InCallScreenModel.beginIncomingConnecting("h23-c1", "h23-s1", peer, "alice"))
        val before = InCallScreenModel.snapshot()
        assertTrue("no return pill while the screen waits", InCallScreenModel.isPresented())
        InCallScreenModel.updateVerifiedIdentity("h23-c1", "h23-s1", "", peer)
        InCallScreenModel.begin(before.callId, before.sessionId, before.tag, before.address)
        assertEquals(before, InCallScreenModel.snapshot())
        assertTrue(InCallScreenModel.isIncomingConnecting())
        assertFalse(InCallScreenModel.isConnected())
    }

    @After fun endScreen() {
        InCallScreenModel.end()
    }

    private val activity = File("src/main/java/com/beamio/app/MainActivity.kt").readText()

    private fun body(head: String, end: String) = activity.substringAfter(head, "").substringBefore(end)

    @Test fun theStateBeginsBeforeTheWindowMayWaitAndAColdAnswerNeverWaits() {
        val present = body("internal fun presentIncomingConnecting(", "\n        }")
        val begin = present.indexOf("InCallScreenModel.beginIncomingConnecting(callId, sessionId, peer, tag)")
        val wait = present.indexOf("if (!cold && activeInstance?.deferAnswerScreen(callId, sessionId) == true) return")
        val open = present.indexOf("InCallActivity.present(context, callId, sessionId, tag, peer)")
        assertTrue(begin in 0 until wait && wait < open)
        val accepted = body("VoiceV4ColdOfferSlot.Answer.ACCEPTED -> {", "VoiceV4ColdOfferSlot.Answer.NOT_PENDING -> {")
        assertTrue(accepted.contains("presentIncomingConnecting(context, callId, sessionId, cold = true)"))
    }

    @Test fun theWaitReadsTheRealScreenLockAndAcceptKey() {
        val defer = body("private fun deferAnswerScreen(", "\n    }\n")
        assertTrue(defer.contains("appVisible = uiVisible && !isFinishing"))
        assertTrue(defer.contains("deviceLocked = locked"))
        assertTrue(defer.contains("BeamioTelecomService.isDeviceKeyguardLocked(this)"))
        assertTrue(defer.contains("optJSONObject(\"cv\")?.optString(\"tempPgpArmor\")"))
        assertTrue(defer.contains("mainHandler.postDelayed(deferredAnswerTimeout, DeferredAnswerScreen.MAX_WAIT_MS)"))
    }

    @Test fun everyTriggerAndEveryCancelIsWired() {
        assertTrue(body("override fun onStop() {", "\n    }").contains(
            "showDeferredAnswerScreen(deferredAnswerScreen.onWaitOver(), \"hidden\")"))
        val promote = body("override fun promote(call: VoiceV4BridgeLedger.Call", "InCallScreenModel.markConnected(")
        val matched = promote.substringAfter("if (InCallScreenModel.matches(call.callId, call.sessionId)) {").substringBefore("} else {")
        assertTrue(matched.contains("showDeferredAnswerScreen(deferredAnswerScreen.onActive(call.callId, call.sessionId), \"active\")"))
        val command = activity.substringAfter("private fun handleChatCommand(").substringBefore("\n    }\n")
        val noted = command.indexOf("notePageSend(body)")
        assertTrue(noted in 0 until command.indexOf("BeamioConetChatModule.handleCommand("))
        assertTrue(noted > command.indexOf("otherCommandRequestKeyFields(body)"))
        assertTrue(body("private fun notePageSend(", "\n    }\n").contains(
            "mainHandler.post { showDeferredAnswerScreen(call, \"sent\") }"))
        assertTrue(body("override fun markEnded(", "\n            }").contains("cancelDeferredAnswerScreen(call.callId, call.sessionId)"))
        assertTrue(body("private fun endAnswerExplicitly(", "\n    }").contains("cancelDeferredAnswerScreen(callId, sessionId)"))
        assertTrue(body("override fun onDestroy() {", "\n    }").contains("deferredAnswerScreen.cancelAll()"))
        assertTrue(body("private fun showInCallReturnPill() {", "\n    }").contains("if (deferredAnswerScreen.isWaiting()) return"))
    }

    /** Opening checks call, account, page generation and the live model again; a change drops the screen. */
    @Test fun openingChecksTheCallAccountAndPageAgain() {
        val show = body("private fun showDeferredAnswerScreen(", "\n    }\n")
        val drop = show.substringBefore("InCallActivity.present(")
        assertTrue(drop.contains("voiceV4.identity(call.callId, call.sessionId)?.eoa != call.account"))
        assertTrue(drop.contains("account != null && account != call.account"))
        assertTrue(drop.contains("voiceV4PageEpoch != call.pageEpoch"))
        assertTrue(drop.contains("!InCallScreenModel.matches(call.callId, call.sessionId)"))
        assertTrue(drop.contains("if (InCallActivity.isShowing() || !InCallScreenModel.isPresented()) return"))
    }
}
