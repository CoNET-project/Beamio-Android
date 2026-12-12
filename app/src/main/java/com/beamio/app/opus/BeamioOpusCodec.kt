package com.beamio.app.opus

/**
 * Fixed-policy Opus audio codec for Beamio Voice V4 (audio base only).
 *
 * Locked: VOIP, 48 kHz mono, 60 ms frames, CBR, complexity 5 (in C wrapper),
 * in-band FEC on, packetlossperc=10, max_data_bytes=200.
 * Bitrate is adjustable only within 16–24 kbps (default 20).
 *
 * Not wired into the call path in this phase.
 */
class BeamioOpusCodec(
    bitrateBps: Int = DEFAULT_BITRATE_BPS,
    private val native: BeamioOpusNativeApi = BeamioOpusNative,
) : AutoCloseable {
    private val lock = Any()
    private var encoder: Long = 0L
    private var decoder: Long = 0L
    private var closed = false
    private var encoderLookaheadSamples: Int = 0

    val bitrateBps: Int = clampBitrate(bitrateBps)

    init {
        synchronized(lock) {
            openHandlesLocked()
        }
    }

    fun encode(pcm: ShortArray): ByteArray {
        require(pcm.size >= FRAME_SAMPLES) {
            "pcm must provide at least $FRAME_SAMPLES samples for a 60 ms frame"
        }
        synchronized(lock) {
            ensureOpenLocked()
            val out = ByteArray(MAX_PACKET_BYTES)
            val n = native.encode(encoder, pcm, FRAME_SAMPLES, out, MAX_PACKET_BYTES)
            if (n < 0) {
                throw OpusCodecException("encode failed: $n")
            }
            if (n > MAX_PACKET_BYTES) {
                throw OpusCodecException("encode exceeded max_data_bytes=$MAX_PACKET_BYTES (got $n)")
            }
            return out.copyOf(n)
        }
    }

    /**
     * Decode one packet. Pass [packet]=null for PLC; set [decodeFec]=true for FEC recovery.
     */
    fun decode(packet: ByteArray?, decodeFec: Boolean = false): ShortArray {
        synchronized(lock) {
            ensureOpenLocked()
            val pcm = ShortArray(FRAME_SAMPLES)
            val dataLen = packet?.size ?: 0
            if (packet != null && dataLen == 0) {
                throw OpusCodecException("empty packet (use null for PLC)")
            }
            val n = native.decode(
                decoder,
                packet,
                dataLen,
                pcm,
                FRAME_SAMPLES,
                if (decodeFec) 1 else 0,
            )
            if (n < 0) {
                throw OpusCodecException("decode failed: $n")
            }
            return if (n == FRAME_SAMPLES) pcm else pcm.copyOf(n)
        }
    }

    /** Encoder lookahead samples (for SNR delay compensation). */
    fun encoderLookahead(): Int {
        synchronized(lock) {
            ensureOpenLocked()
            return encoderLookaheadSamples
        }
    }

    /**
     * Align reference PCM with decoded PCM by skipping [encoderLookahead] samples on the
     * reference (libopus OPUS_GET_LOOKAHEAD compensation).
     */
    fun alignForSnr(referencePcm: ShortArray, decodedPcm: ShortArray): Pair<ShortArray, ShortArray> {
        val la = encoderLookahead()
        if (la <= 0 || referencePcm.size <= la) {
            val n = minOf(referencePcm.size, decodedPcm.size)
            return referencePcm.copyOf(n) to decodedPcm.copyOf(n)
        }
        val refAligned = referencePcm.copyOfRange(la, referencePcm.size)
        val n = minOf(refAligned.size, decodedPcm.size)
        return refAligned.copyOf(n) to decodedPcm.copyOf(n)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            if (encoder != 0L) {
                native.encoderDestroy(encoder)
                encoder = 0L
            }
            if (decoder != 0L) {
                native.decoderDestroy(decoder)
                decoder = 0L
            }
        }
    }

    private fun openHandlesLocked() {
        val encErr = IntArray(1)
        val enc = native.encoderCreate(SAMPLE_RATE_HZ, CHANNELS, encErr)
        if (enc == 0L || encErr[0] != 0) {
            throw OpusCodecException("encoderCreate failed err=${encErr[0]}")
        }
        val br = native.encoderSetBitrate(enc, bitrateBps)
        if (br < 0) {
            native.encoderDestroy(enc)
            throw OpusCodecException("encoderSetBitrate($bitrateBps) failed: $br")
        }
        val fec = native.encoderSetInbandFec(enc, 1)
        if (fec < 0) {
            native.encoderDestroy(enc)
            throw OpusCodecException("encoderSetInbandFec failed: $fec")
        }
        val plp = native.encoderSetPacketLossPerc(enc, PACKET_LOSS_PERC)
        if (plp < 0) {
            native.encoderDestroy(enc)
            throw OpusCodecException("encoderSetPacketLossPerc failed: $plp")
        }
        val laOut = IntArray(1)
        val laRc = native.encoderGetLookahead(enc, laOut)
        if (laRc < 0) {
            native.encoderDestroy(enc)
            throw OpusCodecException("encoderGetLookahead failed: $laRc")
        }

        val decErr = IntArray(1)
        val dec = native.decoderCreate(SAMPLE_RATE_HZ, CHANNELS, decErr)
        if (dec == 0L || decErr[0] != 0) {
            native.encoderDestroy(enc)
            throw OpusCodecException("decoderCreate failed err=${decErr[0]}")
        }

        encoder = enc
        decoder = dec
        encoderLookaheadSamples = laOut[0]
        closed = false
    }

    private fun ensureOpenLocked() {
        if (closed || encoder == 0L || decoder == 0L) {
            throw OpusCodecException("codec is closed")
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ: Int = 48_000
        const val CHANNELS: Int = 1
        const val FRAME_MS: Int = 60
        const val FRAME_SAMPLES: Int = SAMPLE_RATE_HZ * FRAME_MS / 1000 // 2880
        const val MAX_PACKET_BYTES: Int = 200
        const val MIN_BITRATE_BPS: Int = 16_000
        const val MAX_BITRATE_BPS: Int = 24_000
        const val DEFAULT_BITRATE_BPS: Int = 20_000
        const val PACKET_LOSS_PERC: Int = 10

        /** Expected CBR packet size for 60 ms at the given bitrate (bytes). */
        fun expectedCbrPacketBytes(bitrateBps: Int): Int {
            val b = clampBitrate(bitrateBps)
            return b * FRAME_MS / 1000 / 8
        }

        fun clampBitrate(bitrateBps: Int): Int {
            require(bitrateBps in MIN_BITRATE_BPS..MAX_BITRATE_BPS) {
                "bitrate must be in $MIN_BITRATE_BPS..$MAX_BITRATE_BPS (got $bitrateBps)"
            }
            return bitrateBps
        }
    }
}

class OpusCodecException(message: String) : RuntimeException(message)
