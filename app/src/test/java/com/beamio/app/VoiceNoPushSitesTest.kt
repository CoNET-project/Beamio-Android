package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** noPush at the three F5 post sites: the reject report, the decline frame, and the dialer end frame. */
class VoiceNoPushSitesTest {
    private val report = VoiceV4PreparedReject(
        text = "armored-report",
        localEoa = "0x" + "d".repeat(40),
        callerUserPgp = "pgp-user",
        callerRoute = "pgp-route",
    )

    @Test
    fun preconnectRejectReportIsPostedWithoutOfflinePush() {
        var seen: Boolean? = null
        val ok = postRejectReport(report) { r, noPush ->
            seen = noPush
            assertEquals("armored-report", r.text)
            true
        }
        assertTrue(ok)
        assertEquals(true, seen)
    }

    @Test
    fun declineFrameRejectIsPostedWithoutOfflinePush() {
        val frame = JSONObject().put("type", "voice_call_reject_v1").put("callId", "c")
        var seen: Boolean? = null
        val ok = postDeclineFrame(frame, "0xeoa", "pgp-user", "pgp-route") { text, eoa, pgp, route, noPush ->
            seen = noPush
            assertEquals(frame.toString(), text)
            assertEquals("0xeoa", eoa)
            assertEquals("pgp-user", pgp)
            assertEquals("pgp-route", route)
            true
        }
        assertTrue(ok)
        assertEquals(true, seen)
    }

    @Test
    fun declineFrameOfAnotherTypeKeepsOfflinePush() {
        val frame = JSONObject().put("type", "voice_call_timeout_v1")
        var seen: Boolean? = null
        postDeclineFrame(frame, "0xeoa", "pgp-user", "pgp-route") { _, _, _, _, noPush ->
            seen = noPush
            true
        }
        assertEquals(false, seen)
    }

    @Test
    fun dialerEndFrameIsWrappedWithoutOfflinePush() {
        var seen: Boolean? = null
        var wrapped: String? = null
        wrapDialerFrame(
            "voice_end_v1", "user-armor", "route-key",
            wrap = { armor, route, noPush, cb ->
                seen = noPush
                assertEquals("user-armor", armor)
                assertEquals("route-key", route)
                cb(Result.success("wrapped-armor"))
            },
        ) { wrapped = it.getOrNull() }
        assertEquals(true, seen)
        assertEquals("wrapped-armor", wrapped)
    }

    @Test
    fun dialerTimeoutFrameKeepsOfflinePush() {
        var seen: Boolean? = null
        wrapDialerFrame(
            "voice_call_timeout_v1", "user-armor", "route-key",
            wrap = { _, _, noPush, cb ->
                seen = noPush
                cb(Result.success("wrapped-armor"))
            },
        ) { }
        assertEquals(false, seen)
    }
}
