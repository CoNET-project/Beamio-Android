package com.beamio.app

import network.conet.chat.VoiceV4Cvc2Codec
import network.conet.chat.VoiceV4Cvc2Header
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The host's pinned AAR must decode the same r3 bytes before a live receive path is enabled. */
class VoiceV4SdkInboundTest {
    private fun fixture(name: String): JSONObject = JSONObject(checkNotNull(
        javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/$name")
    ).bufferedReader().readText())

    private fun bytes(hex: String): ByteArray = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun sdkDecodesAllFourDirectionsAndRejectsMutatedLiterals() {
        val wire = fixture("wire/offer-accept.json")
        val sample = fixture("lifecycle/cvc2-bytes.json")
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        fun channel(role: String): JSONObject =
            (if (role.startsWith("c")) offer else accept).getJSONObject(role)
        val cases = sample.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val row = cases.getJSONObject(i)
            val role = row.getString("channel")
            val ch = channel(role)
            val senderRole = if (role.startsWith("c")) 1 else 0
            val decoded = VoiceV4Cvc2Codec.decode(
                bytes(row.getString("literalHex")), ch.getString("sid"), ch.getString("key"),
                ch.getString("wk"), senderRole,
            )
            assertNotNull(row.getString("id"), decoded)
            assertEquals(row.getLong("seq"), decoded!!.header.seq)
            assertArrayEquals(bytes(row.getString("payloadHex")), decoded.payload)
            assertNotNull(VoiceV4Cvc2Codec.decodeSseBlob(
                bytes(row.getString("blobHex")), ch.getString("sid"), ch.getString("key"), senderRole,
            ))
        }
        val ev = channel("ev")
        val malformed = sample.getJSONArray("malformed")
        for (i in 0 until malformed.length()) {
            val row = malformed.getJSONObject(i)
            assertNull(row.getString("id"), VoiceV4Cvc2Codec.decode(
                bytes(row.getString("literalHex")), ev.getString("sid"), ev.getString("key"),
                ev.getString("wk"), 0,
            ))
        }
    }

    @Test fun sdkWindowHasExactly64PositionsAndBadHighDoesNotAdvance() {
        val seen = VoiceV4Cvc2Header.SeenSequences()
        assertTrue(seen.admit(100))
        assertTrue(seen.admit(37))
        assertFalse(seen.admit(36))
        assertFalse(seen.admit(37))
        assertTrue(seen.admit(101))
        assertFalse(seen.admit(37))
        assertTrue(seen.admit(38))
        assertFalse(seen.admit(0xffff_ffffL))
        assertFalse(seen.admit(0))
    }
}
