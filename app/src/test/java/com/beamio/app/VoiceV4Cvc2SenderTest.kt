package com.beamio.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceV4Cvc2SenderTest {
    private fun fixture(name: String): JSONObject = JSONObject(checkNotNull(
        javaClass.classLoader?.getResourceAsStream("voice-v4/$name")
    ).bufferedReader().readText())
    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun bytes(value: ByteArray): String = value.joinToString("") { "%02x".format(it) }

    @Test fun exactFrozenCvc2LiteralsInAllFourDirectionsAndBuckets() {
        val vector = fixture("vectors/lifecycle/cvc2-bytes.json")
        val wire = fixture("vectors/wire/offer-accept.json")
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val cases = vector.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val role = c.getString("channel")
            val channel = (if (role == "cv" || role == "cV") offer else accept).getJSONObject(role)
            val header = ByteBuffer.wrap(hex(c.getString("headerHex"))).order(ByteOrder.BIG_ENDIAN)
            val payload = hex(c.getString("payloadHex"))
            val literal = VoiceV4Cvc2Sender.encodeForTest(
                channel.getString("sid"), channel.getString("key"), channel.getString("wk"),
                c.getInt("kind"), if (c.getString("direction").startsWith("caller")) 0 else 1,
                c.getLong("seq"), header.getLong(8), header.getInt(16).toLong() and 0xffff_ffffL,
                payload, hex(c.getString("nonceHex")),
            )
            assertEquals(c.getString("id"), c.getString("literalHex"), bytes(literal))
        }
    }

    @Test fun invalidSendInputsFailBeforeEncryption() {
        val wire = fixture("vectors/wire/offer-accept.json")
        val channel = wire.getJSONObject("accept").getJSONObject("ev")
        val sid = channel.getString("sid")
        val key = channel.getString("key")
        val wk = channel.getString("wk")
        val nonce = ByteArray(12)
        assertNull(VoiceV4Cvc2Sender.tryEncode(sid, key, wk, 0, 0, 0xffff_ffffL, 1L, 1L, byteArrayOf(1), nonce))
        assertNull(VoiceV4Cvc2Sender.tryEncode(sid, key, wk, 0, 0, 0L, 1L, 1L, ByteArray(8905), nonce))
        assertNull(VoiceV4Cvc2Sender.tryEncode(sid, key, wk, 0, 0, 0L, 1L, 1L, byteArrayOf(1), ByteArray(11)))
    }
}
