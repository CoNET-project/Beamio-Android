package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceCvc2V4Test {
    @Test fun frozenBigEndianHeadersAndReplay() {
        val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/lifecycle/cvc2-header.json"))
        val cases = JSONObject(bytes.bufferedReader().readText()).getJSONArray("cases")
        val seen = VoiceCvc2V4.SeenSeq()
        for (i in 0 until cases.length()) {
            val row = cases.getJSONObject(i)
            if (row.getLong("seq") == 4_294_967_295L) {
                assertThrows(IllegalArgumentException::class.java) {
                    VoiceCvc2V4.header(VoiceCvc2V4.Meta(0, 0, row.getLong("seq"), 1796256000000L, 7, 0, 1))
                }
                continue
            }
            val header = VoiceCvc2V4.header(VoiceCvc2V4.Meta(0, 0, row.getLong("seq"), 1796256000000L, 7, 0, 1))
            assertEquals(row.getString("headerHex"), header.joinToString("") { "%02x".format(it) })
            val opened = VoiceCvc2V4.readHeader(header)
            assertEquals(row.getLong("seq"), opened.seq)
            assertEquals(i != 2, seen.accept(opened.seq))
        }
        assertFalse(seen.accept(4_294_967_295L))
    }

    @Test fun encryptedEnvelopeHidesSequenceAndRejectsMacTamper() {
        val key = ByteArray(32) { 1 }
        val wk = ByteArray(32) { 2 }
        val locator = ByteArray(16) { 3 }
        val meta = VoiceCvc2V4.Meta(2, 0, 1, 1796256000000L, 7, 0, 1)
        val blob = VoiceCvc2V4.seal(locator, key, wk, meta, "voice_end_v1".toByteArray())
        assertEquals("CVC2", String(blob.copyOfRange(0, 4)))
        assertEquals(0, (blob.size - 36) % 256)
        assertFalse(blob.copyOfRange(0, 36).toList().windowed(4).any { it == byteArrayOf(0, 0, 0, 1).toList() })
        assertEquals("voice_end_v1", String(VoiceCvc2V4.open(blob, key, wk, locator).data))
        blob[22] = (blob[22].toInt() xor 1).toByte()
        assertThrows(IllegalArgumentException::class.java) { VoiceCvc2V4.open(blob, key, wk, locator) }
    }

    @Test fun payloadLengthPreservesTrailingZeroAndBindsLocatorInMac() {
        val key = ByteArray(32) { 1 }
        val wk = ByteArray(32) { 2 }
        val locator = ByteArray(16) { 3 }
        val payload = byteArrayOf(7, 0, 0)
        val meta = VoiceCvc2V4.Meta(0, 1, 0, 1796256000000L, 1, 0, 1)
        val blob = VoiceCvc2V4.seal(locator, key, wk, meta, payload)
        assertArrayEquals(payload, VoiceCvc2V4.open(blob, key, wk, locator).data)
        assertEquals(0, (blob.size - 36) % 256)
        val wrongLocator = locator.clone().also { it[0] = 4 }
        val forged = blob.clone()
        System.arraycopy(wrongLocator, 0, forged, 4, 16)
        assertThrows(IllegalArgumentException::class.java) { VoiceCvc2V4.open(forged, key, wk, wrongLocator) }
    }

    @Test fun outOfOrderArrivalDoesNotEvictAStillValidSequence() {
        val seen = VoiceCvc2V4.SeenSeq(3)
        assertTrue(seen.accept(2))
        assertTrue(seen.accept(3))
        assertTrue(seen.accept(1))
        assertTrue(seen.accept(4))
        assertFalse(seen.accept(2))
    }
}
