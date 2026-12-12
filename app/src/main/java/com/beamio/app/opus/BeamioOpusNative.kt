package com.beamio.app.opus

/**
 * JNI trampolines for [libbeamio_opus] + shell-built [libbeamio_opus_jni].
 * Encode policy (CBR, complexity, VoIP) lives in the pinned C wrapper; this
 * class only marshals Java arrays to [beamio_opus_*] symbols.
 */
interface BeamioOpusNativeApi {
    fun encoderCreate(sampleRateHz: Int, channels: Int, errorOut: IntArray): Long
    fun encoderDestroy(handle: Long)
    fun encoderSetBitrate(handle: Long, bitrateBps: Int): Int
    fun encoderSetInbandFec(handle: Long, enable: Int): Int
    fun encoderSetPacketLossPerc(handle: Long, percent: Int): Int
    fun encoderGetLookahead(handle: Long, lookaheadOut: IntArray): Int
    fun encode(handle: Long, pcm: ShortArray, frameSamples: Int, out: ByteArray, maxOutBytes: Int): Int
    fun decoderCreate(sampleRateHz: Int, channels: Int, errorOut: IntArray): Long
    fun decoderDestroy(handle: Long)
    fun decode(
        handle: Long,
        data: ByteArray?,
        dataLen: Int,
        pcm: ShortArray,
        frameSamples: Int,
        decodeFec: Int,
    ): Int
}

object BeamioOpusNative : BeamioOpusNativeApi {
    @Volatile
    private var loaded = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            // Load the pinned C API first, then the shell JNI trampoline.
            System.loadLibrary("beamio_opus")
            System.loadLibrary("beamio_opus_jni")
            loaded = true
        }
    }

    override fun encoderCreate(sampleRateHz: Int, channels: Int, errorOut: IntArray): Long {
        ensureLoaded()
        return nativeEncoderCreate(sampleRateHz, channels, errorOut)
    }

    override fun encoderDestroy(handle: Long) {
        ensureLoaded()
        nativeEncoderDestroy(handle)
    }

    override fun encoderSetBitrate(handle: Long, bitrateBps: Int): Int {
        ensureLoaded()
        return nativeEncoderSetBitrate(handle, bitrateBps)
    }

    override fun encoderSetInbandFec(handle: Long, enable: Int): Int {
        ensureLoaded()
        return nativeEncoderSetInbandFec(handle, enable)
    }

    override fun encoderSetPacketLossPerc(handle: Long, percent: Int): Int {
        ensureLoaded()
        return nativeEncoderSetPacketLossPerc(handle, percent)
    }

    override fun encoderGetLookahead(handle: Long, lookaheadOut: IntArray): Int {
        ensureLoaded()
        return nativeEncoderGetLookahead(handle, lookaheadOut)
    }

    override fun encode(
        handle: Long,
        pcm: ShortArray,
        frameSamples: Int,
        out: ByteArray,
        maxOutBytes: Int,
    ): Int {
        ensureLoaded()
        return nativeEncode(handle, pcm, frameSamples, out, maxOutBytes)
    }

    override fun decoderCreate(sampleRateHz: Int, channels: Int, errorOut: IntArray): Long {
        ensureLoaded()
        return nativeDecoderCreate(sampleRateHz, channels, errorOut)
    }

    override fun decoderDestroy(handle: Long) {
        ensureLoaded()
        nativeDecoderDestroy(handle)
    }

    override fun decode(
        handle: Long,
        data: ByteArray?,
        dataLen: Int,
        pcm: ShortArray,
        frameSamples: Int,
        decodeFec: Int,
    ): Int {
        ensureLoaded()
        return nativeDecode(handle, data, dataLen, pcm, frameSamples, decodeFec)
    }

    @JvmStatic
    private external fun nativeEncoderCreate(sampleRateHz: Int, channels: Int, errorOut: IntArray): Long

    @JvmStatic
    private external fun nativeEncoderDestroy(handle: Long)

    @JvmStatic
    private external fun nativeEncoderSetBitrate(handle: Long, bitrateBps: Int): Int

    @JvmStatic
    private external fun nativeEncoderSetInbandFec(handle: Long, enable: Int): Int

    @JvmStatic
    private external fun nativeEncoderSetPacketLossPerc(handle: Long, percent: Int): Int

    @JvmStatic
    private external fun nativeEncoderGetLookahead(handle: Long, lookaheadOut: IntArray): Int

    @JvmStatic
    private external fun nativeEncode(
        handle: Long,
        pcm: ShortArray,
        frameSamples: Int,
        out: ByteArray,
        maxOutBytes: Int,
    ): Int

    @JvmStatic
    private external fun nativeDecoderCreate(sampleRateHz: Int, channels: Int, errorOut: IntArray): Long

    @JvmStatic
    private external fun nativeDecoderDestroy(handle: Long)

    @JvmStatic
    private external fun nativeDecode(
        handle: Long,
        data: ByteArray?,
        dataLen: Int,
        pcm: ShortArray,
        frameSamples: Int,
        decodeFec: Int,
    ): Int
}
