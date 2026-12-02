package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceV4BridgeReplyTest {
    @Test fun prepareReturnsChannelOnceAndForgetReturnsEmptyResult() {
        val channel = JSONObject().put("sid", "1".repeat(32))
        val prepare = VoiceV4BridgeReply.result("voiceEphemeralPrepare", JSONObject().put("ok", true).put("channel", channel))
        assertEquals(channel.toString(), prepare!!.getJSONObject("channel").toString())
        assertFalse(prepare.has("ok"))
        val forget = VoiceV4BridgeReply.result("voiceEphemeralForget", JSONObject().put("ok", true))
        assertEquals(0, forget!!.length())
    }

    @Test fun malformedSdkSuccessFailsClosed() {
        val malformed = VoiceV4BridgeReply.result("voiceEphemeralPrepare", JSONObject().put("ok", true))
        assertTrue(malformed == null)
    }
}
