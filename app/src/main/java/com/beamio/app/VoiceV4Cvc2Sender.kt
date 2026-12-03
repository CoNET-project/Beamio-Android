package com.beamio.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Builds the r4 CVC2 bytes sent to a peer's receiving sid over HTTP /post. */
internal object VoiceV4Cvc2Sender {
    private val magic = "CVC2".toByteArray(Charsets.US_ASCII)
    private const val MAX_PAYLOAD = 8904
    private const val MAX_B = 8960

    fun encodeForTest(sid: String, key: String, wk: String, kind: Int, role: Int, seq: Long,
                      captureMs: Long, frameId: Long, payload: ByteArray, nonce: ByteArray): ByteArray =
        requireNotNull(tryEncode(sid, key, wk, kind, role, seq, captureMs, frameId, payload, nonce))

    fun tryEncode(sid: String, key: String, wk: String, kind: Int, role: Int, seq: Long,
                  captureMs: Long, frameId: Long, payload: ByteArray, nonce: ByteArray): ByteArray? {
      return try {
        if (!Regex("^[0-9a-f]{32}$").matches(sid) || kind !in 0..2 || role !in 0..1 ||
            seq !in 0L..0xffff_fffeL || captureMs < 0 || frameId !in 0L..0xffff_ffffL ||
            payload.size > MAX_PAYLOAD || nonce.size != 12) return null
        val locator = ByteArray(16) { sid.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun keyBytes(value: String): ByteArray? {
            val raw = Base64.getDecoder().decode(value)
            return raw.takeIf { it.size == 32 && Base64.getEncoder().encodeToString(it) == value }
        }
        val aes = keyBytes(key) ?: return null
        val hmac = keyBytes(wk) ?: return null
        val minimumPlain = 28 + payload.size
        val bucket = maxOf(256, ((minimumPlain + 28 + 255) / 256) * 256)
        if (bucket > MAX_B) return null
        val plain = ByteBuffer.allocate(bucket - 28).order(ByteOrder.BIG_ENDIAN)
        plain.put(2.toByte()).put(kind.toByte()).put(role.toByte()).put(0.toByte())
        plain.putInt(seq.toInt()).putLong(captureMs).putInt(frameId.toInt())
        plain.putShort(0.toShort()).putShort(1.toShort()).putInt(payload.size).put(payload)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aes, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(magic + locator)
        val blob = nonce + cipher.doFinal(plain.array())
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmac, "HmacSHA256"))
        mac.update(locator)
        mac.update(blob)
        magic + locator + mac.doFinal().copyOf(16) + blob
      } catch (_: Exception) { null }
    }
}
