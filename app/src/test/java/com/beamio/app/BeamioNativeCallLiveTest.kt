package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * C3 `voiceV4NativeCallLive` (contract): `{live}` only, sent once per change from one dispatch point. Source checks read the
 * shell files; the value rule is pure.
 */
class BeamioNativeCallLiveTest {
    private val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
    private val telecom = File("src/main/java/com/beamio/app/BeamioTelecomService.kt").readText()

    /** The event goes out only when the value changes. The state is shared, so only relative answers are asserted. */
    @Test
    fun pushesOnlyOnChange() {
        BeamioNativeCallLive.changed(true)
        assertFalse(BeamioNativeCallLive.changed(true))
        assertTrue(BeamioNativeCallLive.changed(false))
        assertFalse(BeamioNativeCallLive.changed(false))
        assertTrue(BeamioNativeCallLive.changed(true))
    }

    /** The payload is `{action, live}`: no account field (contract: C3 carries only `{live}`). */
    @Test
    fun eventCarriesOnlyActionAndLive() {
        val payload = BeamioNativeCallLive.eventPayload(true)
        assertEquals(setOf("action", "live"), payload.keys().asSequence().toSet())
        assertEquals("voiceV4NativeCallLive", payload.getString("action"))
        assertTrue(payload.getBoolean("live"))
    }

    /** One dispatch point: the event payload is built in one place only. */
    @Test
    fun onlyOneDispatchPointSendsTheEvent() {
        assertEquals(1, Regex("BeamioNativeCallLive\\.publishIfChanged\\(").findAll(main).count())
        assertTrue(main.contains("publishNativeCallLiveIfChanged(activity)"))
    }

    /** D3: a RINGING connection counts only while its window shows, so an orphan RINGING does not make the device live. */
    @Test
    fun orphanRingingNotCounted() {
        val rows = telecom.substringAfter("internal fun busyOccupants()").substringBefore("\n        }\n")
        assertTrue(rows.contains("Connection.STATE_RINGING -> connection.isIncomingCall() && IncomingCallActivity.isShowing()"))
    }

    /**
     * Ring-time sends: the value is pushed when the incoming call screen shows, and
     * again when it closes; an unchanged value is never pushed twice.
     */
    @Test
    fun ringShowSendsTrueOnceAndCloseSendsFalseOnce() {
        BeamioNativeCallLive.record(false)
        val sent = mutableListOf<Boolean>()
        fun publish(live: Boolean) = BeamioNativeCallLive.publishIfChanged(live) { sent += it.getBoolean("live") }

        publish(true) // the incoming call screen shows
        assertEquals(listOf(true), sent)
        publish(true) // another trigger while it still rings
        assertEquals(listOf(true), sent)
        publish(true) // answered: the value stays true, so nothing new is pushed
        assertEquals(listOf(true), sent)
        publish(false) // the call ends or the screen closes
        assertEquals(listOf(true, false), sent)
        publish(false)
        assertEquals(listOf(true, false), sent)
    }

    /** Decline or timeout while the screen shows: one false, after the one true. */
    @Test
    fun declineOrTimeoutSendsOneFalse() {
        BeamioNativeCallLive.record(false)
        val sent = mutableListOf<Boolean>()
        BeamioNativeCallLive.publishIfChanged(true) { sent += it.getBoolean("live") }
        BeamioNativeCallLive.publishIfChanged(false) { sent += it.getBoolean("live") }
        assertEquals(listOf(true, false), sent)
    }

    /** An orphan RINGING (no window) does not make the device live, so nothing is pushed. */
    @Test
    fun orphanRingingPushesNothing() {
        BeamioNativeCallLive.record(false)
        val sent = mutableListOf<Boolean>()
        BeamioNativeCallLive.publishIfChanged(false) { sent += it.getBoolean("live") }
        assertEquals(emptyList<Boolean>(), sent)
    }

    /** The ring-time call sites: the window opening, the window closing, and the Telecom ring connection being removed. */
    @Test
    fun callScreenTransitionsAreWiredToTheLiveEvent() {
        val incoming = File("src/main/java/com/beamio/app/IncomingCallActivity.kt").readText()
        assertEquals(2, Regex("MainActivity\\.publishNativeCallLiveFromCallScreen\\(\\)").findAll(incoming).count())
        assertTrue(telecom.contains("MainActivity.publishNativeCallLiveFromCallScreen()"))
        assertTrue(main.contains("fun publishNativeCallLiveFromCallScreen()"))
    }

    /** C4: the query answers `{live}` as its result, under the query name, and the answer also records the value reported. */
    @Test
    fun queryAnswersResult() {
        val result = BeamioNativeCallLive.queryResult(true)
        assertEquals(setOf("live"), result.keys().asSequence().toSet())
        assertTrue(result.getBoolean("live"))
        assertTrue(main.contains("\"voiceV4NativeCallLiveQuery\" ->"))
        assertTrue(main.contains("BeamioNativeCallLive.record(live)"))
    }
}
