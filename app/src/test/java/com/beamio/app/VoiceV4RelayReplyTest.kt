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

    /**
     * TS and Rust SI answer every voice refusal code with HTTP 200 and ok:false.
     * A non-2xx body that carries a code is not classified; it stays Unknown.
     */
    @Test fun refusalCodesAreClassifiedOnlyFromA2xxResponse() {
        assertEquals(VoiceV4RelayReply.SessionConflict, VoiceV4RelayReply.parse(200, "{\"ok\":false,\"error\":\"session_conflict\"}"))
        assertEquals(VoiceV4RelayReply.PoolFull, VoiceV4RelayReply.parse(200, "{\"ok\":false,\"error\":\"pool_full\"}"))
        assertEquals(VoiceV4RelayReply.TempReused, VoiceV4RelayReply.parse(200, "{\"ok\":false,\"error\":\"voice_temp_reused\"}"))
        assertEquals(VoiceV4RelayReply.Unknown, VoiceV4RelayReply.parse(503, "{\"ok\":false,\"error\":\"session_conflict\"}"))
        assertEquals(VoiceV4RelayReply.Unknown, VoiceV4RelayReply.parse(503, "{\"ok\":false,\"error\":\"pool_full\"}"))
        assertEquals(VoiceV4RelayReply.Unknown, VoiceV4RelayReply.parse(400, "{\"ok\":false,\"error\":\"voice_temp_reused\"}"))
    }
}
