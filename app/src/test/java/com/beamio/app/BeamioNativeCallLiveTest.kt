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
        assertEquals(1, Regex("BeamioNativeCallLive\\.eventPayload\\(").findAll(main).count())
        assertTrue(main.contains("publishNativeCallLiveIfChanged(activity)"))
    }

    /** D3: a RINGING connection counts only while its window shows, so an orphan RINGING does not make the device live. */
    @Test
    fun orphanRingingNotCounted() {
        val rows = telecom.substringAfter("internal fun busyOccupants()").substringBefore("\n        }\n")
        assertTrue(rows.contains("Connection.STATE_RINGING -> connection.isIncomingCall() && IncomingCallActivity.isShowing()"))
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
