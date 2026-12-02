package com.beamio.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** V4 CVC2. The only media seq is bytes 4–7 of the 24-byte decrypted header (§8.2 pending). */
object VoiceCvc2V4 {
    private val magic = "CVC2".toByteArray(Charsets.US_ASCII)
    private const val HEADER_BYTES = 24
    private const val ENVELOPE_BYTES = 4 + 16 + 16
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    const val MAX_BLOB_BYTES = 9_000
    const val MAX_SEQ = 4_294_967_295L
    private val random = SecureRandom()

    data class Meta(val kind: Int, val role: Int, val seq: Long, val captureMs: Long, val frameId: Long, val fragIdx: Int, val fragCnt: Int)
    data class Opened(val meta: Meta, val data: ByteArray)

    fun header(m: Meta): ByteArray {
        require(m.kind in 0..2 && m.role in 0..1 && m.seq in 0..MAX_SEQ && m.captureMs >= 0 &&
            m.frameId in 0..MAX_SEQ && m.fragCnt in 1..65535 && m.fragIdx in 0 until m.fragCnt)
        return ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
            .put(2).put(m.kind.toByte()).put(m.role.toByte()).put(0)
            .putInt(m.seq.toInt()).putLong(m.captureMs).putInt(m.frameId.toInt())
            .putShort(m.fragIdx.toShort()).putShort(m.fragCnt.toShort()).array()
    }

    fun readHeader(bytes: ByteArray): Meta {
        require(bytes.size >= HEADER_BYTES && bytes[0].toInt() == 2 && bytes[3].toInt() == 0)
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val kind = bytes[1].toInt() and 0xff
        val role = bytes[2].toInt() and 0xff
        val seq = b.getInt(4).toLong() and MAX_SEQ
        val captureMs = b.getLong(8)
        val frameId = b.getInt(16).toLong() and MAX_SEQ
        val idx = b.getShort(20).toInt() and 0xffff
        val cnt = b.getShort(22).toInt() and 0xffff
        return Meta(kind, role, seq, captureMs, frameId, idx, cnt).also { header(it) }
    }

    fun seal(locator: ByteArray, key: ByteArray, wk: ByteArray, meta: Meta, data: ByteArray): ByteArray {
        require(locator.size == 16 && key.size == 32 && wk.size == 32)
        require(ENVELOPE_BYTES + NONCE_BYTES + HEADER_BYTES + data.size + TAG_BYTES <= MAX_BLOB_BYTES)
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(magic + locator)
        val aes = nonce + cipher.doFinal(header(meta) + data)
        val tag = hmac(wk, aes)
        return magic + locator + tag + aes
    }

    fun open(packet: ByteArray, key: ByteArray, wk: ByteArray, expectedLocator: ByteArray): Opened {
        require(key.size == 32 && wk.size == 32 && expectedLocator.size == 16 &&
            packet.size in (ENVELOPE_BYTES + NONCE_BYTES + HEADER_BYTES + TAG_BYTES)..MAX_BLOB_BYTES)
        require(packet.copyOfRange(0, 4).contentEquals(magic))
        val locator = packet.copyOfRange(4, 20)
        require(locator.contentEquals(expectedLocator))
        val aes = packet.copyOfRange(ENVELOPE_BYTES, packet.size)
        require(MessageDigest.isEqual(packet.copyOfRange(20, 36), hmac(wk, aes)))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, aes, 0, NONCE_BYTES))
        cipher.updateAAD(magic + locator)
        val plain = cipher.doFinal(aes, NONCE_BYTES, aes.size - NONCE_BYTES)
        return Opened(readHeader(plain), plain.copyOfRange(HEADER_BYTES, plain.size))
    }

    private fun hmac(wk: ByteArray, aes: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(wk, "HmacSHA256"))
        doFinal(aes).copyOf(16)
    }

    /** A bounded receive replay window. Nonduplicate out-of-order media is accepted. */
    class SeenSeq(private val keep: Int = 4096) {
        private val seen = LinkedHashSet<Long>()
        private var highest = -1L
        @Synchronized fun accept(seq: Long): Boolean {
            if (seq !in 0..MAX_SEQ || (highest >= keep && seq < highest - keep) || !seen.add(seq)) return false
            if (seq > highest) highest = seq
            if (highest >= keep) seen.removeIf { it < highest - keep }
            return true
        }
    }
}
