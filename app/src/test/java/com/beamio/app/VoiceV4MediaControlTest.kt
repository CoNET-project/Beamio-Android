package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unsigned kind 2 media controls: the exact type set, the send-side size rule and the receive-side field rules. */
class VoiceV4MediaControlTest {
    private val call = "a".repeat(32)
    private val session = "b".repeat(32)
    private val peer = "0x" + "a".repeat(40)
    private val now = 1796256000000L

    private fun frame(type: String, extra: Map<String, Any> = emptyMap()): JSONObject {
        val o = JSONObject().put("type", type).put("callId", call).put("sessionId", session).put("from", peer).put("at", now)
        for ((k, v) in extra) o.put(k, v)
        return o
    }

    private fun accepts(o: JSONObject, bytes: Int = o.toString().toByteArray(Charsets.UTF_8).size): Boolean =
        VoiceV4MediaControl.accepts(o, bytes, call, session, peer, now)

    /** A JSON object of exactly [total] bytes whose type is the PLI control. */
    private fun padded(total: Int): String {
        val prefix = "{\"type\":\"voice_video_pli_v1\",\"pad\":\""
        val suffix = "\"}"
        return prefix + "x".repeat(total - prefix.length - suffix.length) + suffix
    }

    @Test fun typeSetIsExactlyTheThreeMediaControls() {
        assertTrue(VoiceV4MediaControl.isType("voice_video_pli_v1"))
        assertTrue(VoiceV4MediaControl.isType("voice_video_enable_v1"))
        assertTrue(VoiceV4MediaControl.isType("voice_video_disable_v1"))
        assertFalse(VoiceV4MediaControl.isType("voice_media_caps_v1"))
        assertFalse(VoiceV4MediaControl.isType("voice_video_pli_v2"))
        assertFalse(VoiceV4MediaControl.isType(""))
        assertFalse(VoiceV4MediaControl.isType(null))
    }

    @Test fun sendSideAcceptsAJsonControlOfExactlyOneKilobyte() {
        assertTrue(VoiceV4MediaControl.isFrame(padded(1024).toByteArray(Charsets.UTF_8)))
    }

    @Test fun sendSideRejectsAControlOfOneByteMoreThanOneKilobyte() {
        assertFalse(VoiceV4MediaControl.isFrame(padded(1025).toByteArray(Charsets.UTF_8)))
    }

    @Test fun sendSideRejectsEmptyAndNonJsonPayloads() {
        assertFalse(VoiceV4MediaControl.isFrame(ByteArray(0)))
        assertFalse(VoiceV4MediaControl.isFrame("[]".toByteArray(Charsets.UTF_8)))
        assertFalse(VoiceV4MediaControl.isFrame("not json".toByteArray(Charsets.UTF_8)))
    }

    @Test fun sendSideRejectsMediaCapsAsAControl() {
        val caps = """{"type":"voice_media_caps_v1"}""".toByteArray(Charsets.UTF_8)
        assertFalse(VoiceV4MediaControl.isFrame(caps))
    }

    @Test fun validPliIsAccepted() {
        assertTrue(accepts(frame("voice_video_pli_v1")))
    }

    @Test fun peerAddressMatchesIgnoringCase() {
        assertTrue(accepts(frame("voice_video_pli_v1", mapOf("from" to "0x" + "A".repeat(40)))))
    }

    @Test fun uppercaseCallIdIsRejected() {
        assertFalse(accepts(frame("voice_video_pli_v1", mapOf("callId" to "A".repeat(32)))))
    }

    @Test fun shortSessionIdIsRejected() {
        assertFalse(accepts(frame("voice_video_pli_v1", mapOf("sessionId" to "b".repeat(31)))))
    }

    @Test fun otherCallIsRejected() {
        assertFalse(accepts(frame("voice_video_pli_v1", mapOf("callId" to "c".repeat(32)))))
    }

    @Test fun otherSessionIsRejected() {
        assertFalse(accepts(frame("voice_video_pli_v1", mapOf("sessionId" to "d".repeat(32)))))
    }

    @Test fun otherPeerIsRejected() {
        assertFalse(accepts(frame("voice_video_pli_v1", mapOf("from" to "0x" + "2".repeat(40)))))
    }

    @Test fun atWindowIsSixtySecondsBackAndFiveSecondsForward() {
        assertTrue(accepts(frame("voice_video_pli_v1", mapOf("at" to now - 60_000L))))
        assertFalse(accepts(frame("voice_video_pli_v1", mapOf("at" to now - 60_001L))))
        assertTrue(accepts(frame("voice_video_pli_v1", mapOf("at" to now + 5_000L))))
        assertFalse(accepts(frame("voice_video_pli_v1", mapOf("at" to now + 5_001L))))
    }

    @Test fun atMustBeAnIntegerNotAString() {
        assertFalse(accepts(frame("voice_video_pli_v1", mapOf("at" to now.toString()))))
    }

    @Test fun enableNeedsVideoVersionTwoOrThree() {
        assertTrue(accepts(frame("voice_video_enable_v1", mapOf("v" to 2))))
        assertTrue(accepts(frame("voice_video_enable_v1", mapOf("v" to 3))))
        assertFalse(accepts(frame("voice_video_enable_v1", mapOf("v" to 4))))
        assertFalse(accepts(frame("voice_video_enable_v1")))
        assertFalse(accepts(frame("voice_video_enable_v1", mapOf("v" to "2"))))
    }

    @Test fun disableNeedsNoVideoVersion() {
        assertTrue(accepts(frame("voice_video_disable_v1")))
    }

    @Test fun receiveSideRejectsAControlOfOneByteMoreThanOneKilobyte() {
        assertFalse(accepts(frame("voice_video_pli_v1"), bytes = 1025))
    }

    @Test fun receiveSideRejectsAnUnknownControlType() {
        assertFalse(accepts(frame("voice_video_other_v1")))
    }

    @Test fun pliBuildsExactlyFiveFieldsWithAnIntegerAt() {
        val pli = VoiceV4MediaControl.pli(call, session, peer, now)
        val keys = mutableSetOf<String>()
        val it = pli.keys()
        while (it.hasNext()) keys += it.next()
        assertEquals(setOf("type", "callId", "sessionId", "from", "at"), keys)
        assertEquals("voice_video_pli_v1", pli.getString("type"))
        assertEquals(now, pli.getLong("at"))
        assertTrue(pli.get("at") is Long)
    }

    @Test fun pliBuiltHereIsAcceptedByTheReceiveRule() {
        val pli = VoiceV4MediaControl.pli(call, session, peer, now)
        assertTrue(accepts(pli))
    }
}
