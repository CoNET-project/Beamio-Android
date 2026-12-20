package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * The page-facing ring state (C3 and C4 only). It is not the shared busy function: a notification-only ring keeps
 * isBusy false. The ring is bounded by the ring window, and the state is driven with an injected clock.
 */
class BeamioPageRingStateTest {
    private val window = 60_000L
    private val keys = listOf("c1", "s1")
    private val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
    private val telecom = File("src/main/java/com/beamio/app/BeamioTelecomService.kt").readText()

    @Before
    fun resetReported() {
        BeamioNativeCallLive.record(false)
    }

    private inner class Page(val state: BeamioPageRingState) {
        val sent = mutableListOf<Boolean>()
        fun publish(busy: Boolean, now: Long) {
            BeamioNativeCallLive.publishIfChanged(state.pageLive(busy, now)) { sent += it.getBoolean("live") }
        }
    }

    /** A notification-only ring: the device is not busy, the page must still learn that a call rings. */
    @Test
    fun notificationOnlyRingSendsTrueWhileTheSharedBusyFunctionStaysFalse() {
        val page = Page(BeamioPageRingState(window))
        page.state.ringStarted(keys, now = 0)
        page.publish(busy = false, now = 0)
        assertEquals(listOf(true), page.sent)
        assertTrue(page.state.pageLive(busy = false, now = 0))
    }

    @Test
    fun wakeNotificationBeforeTelecomAndInterfaceLaterDoNotRepeat() {
        val page = Page(BeamioPageRingState(window))
        page.state.ringStarted(keys, now = 0)
        page.publish(busy = false, now = 0)
        page.publish(busy = false, now = 100) // the Telecom connection is added
        page.publish(busy = false, now = 200) // the incoming window appears
        assertEquals(listOf(true), page.sent)
    }

    @Test
    fun answeringDoesNotFlashFalse() {
        val page = Page(BeamioPageRingState(window))
        page.state.ringStarted(keys, now = 0)
        page.publish(busy = false, now = 0)
        page.state.answerTapped(keys, now = 1_000)
        page.publish(busy = false, now = 1_000) // window closes while the answer is submitted
        page.publish(busy = false, now = 2_000)
        assertEquals(listOf(true), page.sent)
        page.state.busyObserved()
        page.publish(busy = true, now = 3_000)
        assertEquals(listOf(true), page.sent)
        page.state.ringEnded(keys)
        page.publish(busy = false, now = 4_000)
        page.publish(busy = false, now = 4_001)
        assertEquals(listOf(true, false), page.sent)
    }

    @Test
    fun declineCancelAndTimeoutEachSendOneFalse() {
        val decline = Page(BeamioPageRingState(window))
        decline.state.ringStarted(keys, now = 0)
        decline.publish(busy = false, now = 0)
        decline.state.ringEnded(keys)
        decline.publish(busy = false, now = 10)
        decline.publish(busy = false, now = 11)
        assertEquals(listOf(true, false), decline.sent)

        val cancel = Page(BeamioPageRingState(window))
        cancel.state.ringStarted(keys, now = 0)
        cancel.publish(busy = false, now = 0)
        cancel.state.ringEnded(keys)
        cancel.publish(busy = false, now = 10)
        assertEquals(listOf(true, false), cancel.sent)

        val timeout = Page(BeamioPageRingState(window))
        timeout.state.ringStarted(keys, now = 0)
        timeout.publish(busy = false, now = 0)
        timeout.publish(busy = false, now = window)
        timeout.publish(busy = false, now = window + 1)
        assertEquals(listOf(true, false), timeout.sent)
    }

    @Test
    fun orphanRingExpiresToFalseAndC4AnswersFalseAfterExpiry() {
        val page = Page(BeamioPageRingState(window))
        page.state.ringStarted(keys, now = 0)
        page.publish(busy = false, now = 0)
        assertTrue(page.state.pageLive(busy = false, now = window - 1))
        page.publish(busy = false, now = window)
        assertEquals(listOf(true, false), page.sent)
        assertFalse(page.state.pageLive(busy = false, now = window))
    }

    @Test
    fun c4AnswersTrueWhileOnlyTheNotificationRings() {
        val state = BeamioPageRingState(window)
        state.ringStarted(keys, now = 0)
        assertTrue(state.pageLive(busy = false, now = 1_000))
    }

    /** The page may not be ready when the ring starts: the state waits for it and C4 still answers. */
    @Test
    fun ringStateWaitsForThePageWithoutAnyPublisher() {
        val state = BeamioPageRingState(window)
        state.ringStarted(keys, now = 0)
        val page = Page(state)
        page.publish(busy = false, now = 500)
        assertEquals(listOf(true), page.sent)
    }

    /** Ring-time triggers are centralised: start, cancel and expiry each publish through the one page entry point. */
    @Test
    fun ringStartCancelAndExpiryPublishThroughTheOnePageEntry() {
        // Each check is anchored: a missing anchor fails the test instead of matching text elsewhere in the file.
        assertTrue("armIncomingRingTimeout header missing", telecom.contains("private fun armIncomingRingTimeout("))
        val arm = telecom.substringAfter("private fun armIncomingRingTimeout(")
            .substringBefore("/** This incoming call still rings")
        // Ring start (expected red when the ring-start publish is removed): publish between the state update and the catch-up hook.
        val startFrom = arm.indexOf("pageRing.ringStarted(keys, startedAt)")
        val startTo = arm.indexOf("BeamioNativeChatHooks.startIncomingRingCatchUp(")
        assertTrue("ring-start anchors missing or out of order", startFrom >= 0 && startTo > startFrom)
        assertTrue("ring start must publish the page value between its state update and the catch-up hook",
            arm.substring(startFrom, startTo).contains("MainActivity.publishNativeCallLiveFromCallScreen()"))
        // Expiry: the timeout runnable ends the page ring, then publishes.
        val runFrom = arm.indexOf("val runnable = Runnable {")
        val runTo = arm.indexOf("val clock = IncomingRingClock")
        assertTrue("timeout runnable anchors missing or out of order", runFrom >= 0 && runTo > runFrom)
        val run = arm.substring(runFrom, runTo)
        val ended = run.indexOf("pageRing.ringEnded(keys)")
        assertTrue("timeout must end the page ring", ended >= 0)
        assertTrue("timeout must publish the page value after the ring ends",
            run.indexOf("MainActivity.publishNativeCallLiveFromCallScreen()") > ended)
        // Cancel: the page state and the clock are updated before the publish.
        assertTrue("cancelIncomingRingTimeout header missing", telecom.contains("internal fun cancelIncomingRingTimeout("))
        val cancel = telecom.substringAfter("internal fun cancelIncomingRingTimeout(")
            .substringBefore("private fun incomingRingShouldRearm(")
        val answered = cancel.indexOf("pageRing.answerTapped(keys")
        val ringEnd = cancel.indexOf("pageRing.ringEnded(keys)")
        val clear = cancel.indexOf("incomingRingHandler.removeCallbacks(clock.runnable)")
        assertTrue("cancel anchors missing or out of order", answered >= 0 && ringEnd > answered && clear > ringEnd)
        assertTrue("cancel must publish after the page state and the clock are updated",
            cancel.lastIndexOf("MainActivity.publishNativeCallLiveFromCallScreen()") > clear)
        assertTrue(cancel.contains("answering"))
    }

    /** C3 and C4 read the same page value, and that value is not the shared busy function alone. */
    @Test
    fun c3AndC4ReadThePageValue() {
        assertTrue(main.contains("fun pageLive()"))
        val c4 = main.substringAfter("\"voiceV4NativeCallLiveQuery\" ->").substringBefore("return ack.put")
        assertTrue(c4.contains("pageLive()"))
        assertFalse(c4.contains("BeamioNativeBusy.isBusy()"))
        val publish = main.substringAfter("private fun publishNativeCallLiveIfChanged(").substringBefore("/**")
        assertTrue(publish.contains("pageLive()"))
    }
}
