package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A protocol 3 offer is declined directly with its own keys. It is never cached and never rung.
 * The frame is the existing `voice_call_reject_v1` decline frame; only the offer source differs.
 */
class VoiceProto3DeclineTest {
    private val armor = "-----BEGIN PGP PUBLIC KEY BLOCK-----\nfixture\n-----END PGP PUBLIC KEY BLOCK-----"
    private val local = "0x" + "a".repeat(40)
    private val caller = "0x" + "b".repeat(40)
    private val now = 1796256001000L

    private fun offer(proto: Int = 3) = BeamioVoiceOfferIdentity.ResolvedIdentity(
        callerEoa = caller,
        beamioTag = null,
        shortAddress = "",
        callId = "call-mv3",
        sessionId = "sess-mv3",
        to = local,
        proto = proto,
        callerPgpArmored = armor,
        callerRouteArmored = armor,
        verified = true,
    )

    @Test fun protocolThreeOffersAreDeclinedDirectly() {
        assertEquals(OfferRoute.DECLINE_DIRECTLY, offerRouteFor(3))
    }

    @Test fun otherProtocolsKeepTheirRoute() {
        assertEquals(OfferRoute.CONTINUE, offerRouteFor(4))
        assertEquals(OfferRoute.CONTINUE, offerRouteFor(0))
    }

    @Test fun rejectFrameKeepsTheExistingFieldsAndHasNoProtoKey() {
        val frame = BeamioNativeVoiceSignaling.declineFrame(local, offer(), "", now)
        assertEquals("voice_call_reject_v1", frame.getString("type"))
        assertEquals("declined", frame.getString("reason"))
        assertEquals(
            setOf("type", "callId", "sessionId", "from", "to", "reason", "createdAt", "timestamp"),
            frame.keys().asSequence().toSet(),
        )
        assertFalse(frame.has("proto"))
        // Same key set and values as the chained JSONObject below; the byte-level golden is in rejectFrameIsByteIdenticalToThePreChangeBuilder.
        val expected = JSONObject()
            .put("type", "voice_call_reject_v1")
            .put("callId", "call-mv3")
            .put("sessionId", "sess-mv3")
            .put("from", local)
            .put("to", caller)
            .put("reason", "declined")
            .put("createdAt", now)
            .put("timestamp", now)
            .toString()
        assertEquals(expected, frame.toString())
    }

    /**
     * Golden string captured by running the pre-change builder: the inline statement chain of the
     * decline path at 93236ed, app/src/main/java/com/beamio/app/BeamioNativeVoiceSignaling.kt lines 1009-1017,
     * with the same inputs as this file (callId call-mv3, sessionId sess-mv3, reason blank, nowMs = now).
     * The addresses are the fixture values above.
     * The key order of the golden string is the hash order of org.json 20240303 on the JVM test classpath. Android's org.json on the
     * device keeps insertion order; the order is the same before and after the change, so the conclusion does not depend on it.
     */
    @Test fun rejectFrameIsByteIdenticalToThePreChangeBuilder() {
        val golden = """{"callId":"call-mv3","reason":"declined","createdAt":1796256001000,"from":"$local","sessionId":"sess-mv3","to":"$caller","type":"voice_call_reject_v1","timestamp":1796256001000}"""
        assertEquals(golden, BeamioNativeVoiceSignaling.declineFrame(local, offer(), "", now).toString())
    }

    @Test fun directDeclinePostsOnceWithNoPushAndCachesNothing() {
        val posted = ArrayList<Pair<String, Boolean>>()
        val ok = BeamioNativeVoiceSignaling.sendDeclineFrameDirectly(local, offer(), "declined", now) {
                text, _, _, _, noPush ->
            posted.add(text to noPush)
            true
        }
        assertTrue(ok)
        assertEquals(1, posted.size)
        assertTrue(posted[0].second)
        assertEquals("voice_call_reject_v1", JSONObject(posted[0].first).getString("type"))
        assertNull(BeamioNativeVoiceSignaling.cachedOffer("call-mv3", "sess-mv3"))
    }
}
