package com.beamio.app

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Fixed 3:1 resampler between the 16 kHz voice frame rate (BPCM and the Android capture path) and the 48 kHz
 * rate the Opus audio object takes. Pure Kotlin, streaming, causal: output depends only on past input, and
 * splitting an input into chunks gives the same output as one call.
 *
 * One windowed-sinc low-pass ([TAPS] taps, Blackman window, cutoff [CUTOFF_HZ] at 48 kHz, DC gain 1) serves both
 * directions. Upsampling is a polyphase filter with gain [RATIO] (zero-stuffing compensation). Downsampling keeps
 * every [RATIO]-th output of the filter on 48 kHz input.
 *
 * One instance keeps state for one direction of one call. Not thread-safe: the caller serialises access.
 */
internal class VoiceV4Resampler {
    private val upHistory = DoubleArray(UP_HISTORY)
    private var upPos = 0
    private val downHistory = DoubleArray(TAPS)
    private var downPos = 0
    private var downPhase = 0

    /** 16 kHz input to 48 kHz output, three output samples per input sample. */
    fun up(input: ShortArray): ShortArray {
        val out = ShortArray(input.size * RATIO)
        for (i in input.indices) {
            upHistory[upPos] = input[i].toDouble()
            upPos = (upPos + 1) % UP_HISTORY
            for (r in 0 until RATIO) {
                var acc = 0.0
                var idx = r
                var t = 0
                while (idx < TAPS) {
                    val pos = Math.floorMod(upPos - 1 - t, UP_HISTORY)
                    acc += upHistory[pos] * COEFF[idx]
                    t++
                    idx += RATIO
                }
                out[i * RATIO + r] = clip(acc * RATIO)
            }
        }
        return out
    }

    /** 48 kHz input to 16 kHz output. Input length must be a multiple of [RATIO] across calls. */
    fun down(input: ShortArray): ShortArray {
        val out = ShortArray(input.size / RATIO + 1)
        var o = 0
        for (i in input.indices) {
            downHistory[downPos] = input[i].toDouble()
            downPos = (downPos + 1) % TAPS
            if (downPhase == 0) {
                var acc = 0.0
                for (k in 0 until TAPS) {
                    acc += downHistory[Math.floorMod(downPos - 1 - k, TAPS)] * COEFF[k]
                }
                out[o++] = clip(acc)
            }
            downPhase = (downPhase + 1) % RATIO
        }
        return out.copyOf(o)
    }

    companion object {
        const val RATIO: Int = 3
        const val TAPS: Int = 97
        const val CUTOFF_HZ: Double = 7600.0
        private const val UP_HISTORY: Int = 40

        /** Filter coefficients, normalised to DC gain 1. */
        internal val COEFF: DoubleArray = design()

        private fun design(): DoubleArray {
            val m = TAPS - 1
            val fc = CUTOFF_HZ / 48_000.0
            val raw = DoubleArray(TAPS) { n ->
                val k = n - m / 2.0
                val sinc = if (k == 0.0) 2 * fc else sin(2 * PI * fc * k) / (PI * k)
                val w = 0.42 - 0.5 * cos(2 * PI * n / m) + 0.08 * cos(4 * PI * n / m)
                sinc * w
            }
            val sum = raw.sum()
            return DoubleArray(TAPS) { raw[it] / sum }
        }

        private fun clip(v: Double): Short = v.roundToInt().coerceIn(-32768, 32767).toShort()
    }
}
