package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceV4RelayReplyTest {
    @Test fun onlyExplicitOkTrueConfirmsTargetSid() {
        assertEquals(VoiceV4RelayReply.Accepted, VoiceV4RelayReply.parse(200, "{\"ok\":true}"))
        assertEquals(VoiceV4RelayReply.Unknown, VoiceV4RelayReply.parse(200, ""))
        assertEquals(VoiceV4RelayReply.Unknown, VoiceV4RelayReply.parse(200, "{}"))
        assertEquals(VoiceV4RelayReply.Unknown, VoiceV4RelayReply.parse(200, "not-json"))
        assertEquals(VoiceV4RelayReply.TargetMissing, VoiceV4RelayReply.parse(200,
            "{\"ok\":false,\"error\":\"target_voice_session_not_found\"}"))
        assertEquals(VoiceV4RelayReply.Unknown, VoiceV4RelayReply.parse(502, "{\"ok\":true}"))
    }
}
