package com.beamio.app

import org.junit.Assert.*
import org.junit.Test

class VoiceV4SseParserTest {
    @Test fun relayAdmissionRequiresMatchingReadyInsteadOfAnHttpSuccessOrMediaBlob() {
        val gate = VoiceV4ListenReadyGate()
        val parser = VoiceV4SseParser("a".repeat(32))
        assertFalse(gate.ready)
        val blob = java.util.Base64.getEncoder().encodeToString(ByteArray(256) { it.toByte() })
        parser.feed("data: {\"t\":\"c\",\"d\":\"$blob\"}\n\n").forEach(gate::observe)
        assertFalse(gate.ready)
        parser.feed("data: {\"ok\":true,\"type\":\"voice_ready\",\"listen\":3,\"v\":2,\"sessionId\":\"${"b".repeat(32)}\"}\n\n")
            .forEach(gate::observe)
        assertFalse(gate.ready)
        parser.feed("data: {\"ok\":true,\"type\":\"voice_ready\",\"listen\":3,\"v\":2,\"sessionId\":\"${"a".repeat(32)}\"}\n\n")
            .forEach(gate::observe)
        assertTrue(gate.ready)
    }

    @Test fun fragmentedReadyAndBlobAreBoundToTheExpectedSid() {
        val parser = VoiceV4SseParser("a".repeat(32))
        assertTrue(parser.feed("data: {\"ok\":true,\"type\":\"voice_ready\",").isEmpty())
        val ready = parser.feed("\"listen\":3,\"v\":2,\"sessionId\":\"${"a".repeat(32)}\"}\n\n")
        assertEquals(VoiceV4SseParser.Event.Ready, ready.single())
        val data = ByteArray(256) { it.toByte() }
        val encoded = java.util.Base64.getEncoder().encodeToString(data)
        val blob = parser.feed("data: {\"t\":\"c\",\"d\":\"$encoded\"}\r\n\r\n")
        assertArrayEquals(data, (blob.single() as VoiceV4SseParser.Event.Blob).bytes)
        assertTrue(parser.feed("data: {\"ok\":true,\"type\":\"voice_ready\",\"listen\":\"3\",\"v\":2,\"sessionId\":\"${"a".repeat(32)}\"}\n\n").isEmpty())
        assertTrue(parser.feed("data: {\"ok\":true,\"type\":\"voice_ready\",\"listen\":3,\"v\":2,\"sessionId\":\"${"b".repeat(32)}\"}\n\n").isEmpty())
    }

    @Test fun malformedAndOversizedBlocksAreIgnored() {
        val parser = VoiceV4SseParser("a".repeat(32))
        assertTrue(parser.feed("data: {}\n\n").isEmpty())
        assertTrue(parser.feed("data: {\"t\":\"c\",\"d\":\"***\"}\n\n").isEmpty())
        assertTrue(parser.feed("x".repeat(70_000)).isEmpty())
        assertTrue(VoiceV4SseParser("a".repeat(32)).feed(
            "data: {\"t\":\"c\",\"d\":\"${"A".repeat(70_000)}\"}\n\n"
        ).isEmpty())
        assertTrue(VoiceV4SseParser("a".repeat(32)).feed(
            "data: {\"t\":\"c\",\"d\":\"${"A".repeat(12_000)}\"}\n\n"
        ).isEmpty()) // Decodes above the contractual 8,960-byte B limit.
    }
}
