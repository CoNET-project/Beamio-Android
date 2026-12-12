package com.beamio.app.opus

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [BeamioOpusCodec] policy locks. Native is replaced by an injectable fake
 * so host tests never load libbeamio_opus.so.
 */
class BeamioOpusCodecTest {

    @Test
    fun clampsRejectsBitrateOutside16to24() {
        assertThrows(IllegalArgumentException::class.java) {
            BeamioOpusCodec(bitrateBps = 15_000, native = RecordingFakeNative())
        }
        assertThrows(IllegalArgumentException::class.java) {
            BeamioOpusCodec(bitrateBps = 25_000, native = RecordingFakeNative())
        }
    }

    @Test
    fun defaultBitrateIs20kbpsAndAppliesLockedCtl() {
        val fake = RecordingFakeNative()
        BeamioOpusCodec(native = fake).use { codec ->
            assertEquals(20_000, codec.bitrateBps)
            assertEquals(listOf(20_000), fake.bitrates)
            assertEquals(listOf(1), fake.fecEnables)
            assertEquals(listOf(10), fake.plpValues)
            assertEquals(48_000, fake.encoderSampleRate)
            assertEquals(1, fake.encoderChannels)
            assertEquals(48_000, fake.decoderSampleRate)
            assertEquals(1, fake.decoderChannels)
            assertEquals(312, codec.encoderLookahead())
        }
        assertTrue(fake.encoderDestroyed)
        assertTrue(fake.decoderDestroyed)
    }

    @Test
    fun expectedCbrPacketBytesMatchParams() {
        assertEquals(120, BeamioOpusCodec.expectedCbrPacketBytes(16_000))
        assertEquals(150, BeamioOpusCodec.expectedCbrPacketBytes(20_000))
        assertEquals(180, BeamioOpusCodec.expectedCbrPacketBytes(24_000))
    }

    @Test
    fun encodeUsesMax200AndReturnsPacket() {
        val fake = RecordingFakeNative(encodeBytes = 150)
        BeamioOpusCodec(native = fake).use { codec ->
            val pcm = ShortArray(BeamioOpusCodec.FRAME_SAMPLES) { (it % 200).toShort() }
            val packet = codec.encode(pcm)
            assertEquals(150, packet.size)
            assertEquals(BeamioOpusCodec.FRAME_SAMPLES, fake.lastEncodeFrameSamples)
            assertEquals(200, fake.lastEncodeMaxOut)
        }
    }

    @Test
    fun decodeNormalFecAndPlcPaths() {
        val fake = RecordingFakeNative()
        BeamioOpusCodec(native = fake).use { codec ->
            val normal = codec.decode(ByteArray(150) { 1 }, decodeFec = false)
            assertEquals(BeamioOpusCodec.FRAME_SAMPLES, normal.size)
            assertEquals(0, fake.lastDecodeFec)
            assertEquals(150, fake.lastDecodeLen)

            val fec = codec.decode(ByteArray(150) { 2 }, decodeFec = true)
            assertEquals(BeamioOpusCodec.FRAME_SAMPLES, fec.size)
            assertEquals(1, fake.lastDecodeFec)

            val plc = codec.decode(null, decodeFec = false)
            assertEquals(BeamioOpusCodec.FRAME_SAMPLES, plc.size)
            assertEquals(0, fake.lastDecodeLen)
            assertTrue(fake.lastDecodeDataWasNull)
        }
    }

    @Test
    fun closeIsIdempotentAndThreadSafeEnoughForRepeatedCalls() {
        val fake = RecordingFakeNative()
        val codec = BeamioOpusCodec(native = fake)
        codec.close()
        codec.close()
        assertEquals(1, fake.encoderDestroyCount)
        assertEquals(1, fake.decoderDestroyCount)
        assertThrows(OpusCodecException::class.java) {
            codec.encode(ShortArray(BeamioOpusCodec.FRAME_SAMPLES))
        }
    }

    @Test
    fun alignForSnrSkipsLookaheadOnReference() {
        val fake = RecordingFakeNative(lookahead = 4)
        BeamioOpusCodec(native = fake).use { codec ->
            val ref = shortArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            val dec = shortArrayOf(10, 20, 30, 40)
            val (a, b) = codec.alignForSnr(ref, dec)
            assertArrayEquals(shortArrayOf(5, 6, 7, 8), a)
            assertArrayEquals(shortArrayOf(10, 20, 30, 40), b)
        }
    }

    /**
     * Records ctl calls. Encode returns a fixed-size CBR-like packet filled with zeros.
     */
    private class RecordingFakeNative(
        private val encodeBytes: Int = 150,
        private val lookahead: Int = 312,
    ) : BeamioOpusNativeApi {
        var encoderSampleRate = 0
        var encoderChannels = 0
        var decoderSampleRate = 0
        var decoderChannels = 0
        val bitrates = mutableListOf<Int>()
        val fecEnables = mutableListOf<Int>()
        val plpValues = mutableListOf<Int>()
        var lastEncodeFrameSamples = 0
        var lastEncodeMaxOut = 0
        var lastDecodeFec = -1
        var lastDecodeLen = -1
        var lastDecodeDataWasNull = false
        var encoderDestroyed = false
        var decoderDestroyed = false
        var encoderDestroyCount = 0
        var decoderDestroyCount = 0
        private var nextEnc = 1L
        private var nextDec = 100L

        override fun encoderCreate(sampleRateHz: Int, channels: Int, errorOut: IntArray): Long {
            encoderSampleRate = sampleRateHz
            encoderChannels = channels
            errorOut[0] = 0
            return nextEnc++
        }

        override fun encoderDestroy(handle: Long) {
            encoderDestroyed = true
            encoderDestroyCount++
        }

        override fun encoderSetBitrate(handle: Long, bitrateBps: Int): Int {
            bitrates += bitrateBps
            return 0
        }

        override fun encoderSetInbandFec(handle: Long, enable: Int): Int {
            fecEnables += enable
            return 0
        }

        override fun encoderSetPacketLossPerc(handle: Long, percent: Int): Int {
            plpValues += percent
            return 0
        }

        override fun encoderGetLookahead(handle: Long, lookaheadOut: IntArray): Int {
            lookaheadOut[0] = lookahead
            return 0
        }

        override fun encode(
            handle: Long,
            pcm: ShortArray,
            frameSamples: Int,
            out: ByteArray,
            maxOutBytes: Int,
        ): Int {
            lastEncodeFrameSamples = frameSamples
            lastEncodeMaxOut = maxOutBytes
            val n = minOf(encodeBytes, maxOutBytes, out.size)
            for (i in 0 until n) out[i] = 0
            return n
        }

        override fun decoderCreate(sampleRateHz: Int, channels: Int, errorOut: IntArray): Long {
            decoderSampleRate = sampleRateHz
            decoderChannels = channels
            errorOut[0] = 0
            return nextDec++
        }

        override fun decoderDestroy(handle: Long) {
            decoderDestroyed = true
            decoderDestroyCount++
        }

        override fun decode(
            handle: Long,
            data: ByteArray?,
            dataLen: Int,
            pcm: ShortArray,
            frameSamples: Int,
            decodeFec: Int,
        ): Int {
            lastDecodeDataWasNull = data == null
            lastDecodeLen = dataLen
            lastDecodeFec = decodeFec
            for (i in 0 until frameSamples) pcm[i] = 0
            return frameSamples
        }
    }
}
