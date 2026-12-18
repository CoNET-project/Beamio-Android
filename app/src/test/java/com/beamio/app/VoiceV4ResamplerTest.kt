package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random

class VoiceV4ResamplerTest {
    @Test
    fun upsampleTripleLengthAndDcGainIsUnity() {
        val up = VoiceV4Resampler().up(ShortArray(960) { 1000 })
        assertEquals(2880, up.size)
        assertEquals(1000.0, up.last().toDouble(), 3.0)
    }

    @Test
    fun downsampleDcGainIsUnity() {
        val down = VoiceV4Resampler().down(ShortArray(2880) { -2000 })
        assertEquals(960, down.size)
        assertEquals(-2000.0, down.last().toDouble(), 3.0)
    }

    /**
     * A full-scale step overshoots past 32767 in the filter. The clamp must hold the peak at the rail; a wrap would
     * turn the overshoot into a large negative value after the step.
     */
    @Test
    fun fullScaleStepOvershootIsClampedNotWrapped() {
        val step = ShortArray(960) { if (it < 480) 0 else Short.MAX_VALUE }
        val up = VoiceV4Resampler().up(step)
        val stepAt = 480 * 3
        assertEquals(Short.MAX_VALUE, up.maxOrNull())
        assertTrue("post-step output must not wrap negative", up.copyOfRange(stepAt + 60, up.size).all { it >= 0 })
    }

    @Test
    fun chunkedCallsEqualOneWholeCall() {
        val rnd = Random(7)
        val input16 = ShortArray(9600) { rnd.nextInt(-20000, 20000).toShort() }
        val whole = VoiceV4Resampler().up(input16)
        val chunked = ArrayList<Short>()
        val r = VoiceV4Resampler()
        var i = 0
        while (i < input16.size) {
            val n = minOf(rnd.nextInt(1, 200), input16.size - i)
            r.up(input16.copyOfRange(i, i + n)).forEach { chunked.add(it) }
            i += n
        }
        assertEquals(whole.size, chunked.size)
        for (k in whole.indices) assertEquals("up sample $k", whole[k], chunked[k])

        val input48 = ShortArray(2880 * 4) { rnd.nextInt(-20000, 20000).toShort() }
        val wholeDown = VoiceV4Resampler().down(input48)
        val chunkedDown = ArrayList<Short>()
        val d = VoiceV4Resampler()
        i = 0
        while (i < input48.size) {
            val end = minOf(i + 3 * rnd.nextInt(1, 300), input48.size)
            d.down(input48.copyOfRange(i, end)).forEach { chunkedDown.add(it) }
            i = end
        }
        assertEquals(wholeDown.size, chunkedDown.size)
        for (k in wholeDown.indices) assertEquals("down sample $k", wholeDown[k], chunkedDown[k])
    }

    /**
     * Group delay from the composite (up then down) impulse response, at 16 kHz. A pure 1 kHz tone is periodic every
     * 16 samples at 16 kHz, so it cannot locate the delay; the impulse can.
     */
    @Test
    fun roundTripLatencyFromImpulseIsTheDesignedTwoMilliseconds() {
        val at = 150
        val imp = ShortArray(300) { if (it == at) 10_000 else 0 }
        val r = VoiceV4Resampler()
        val comp = r.down(r.up(imp))
        val peak = comp.indices.maxByOrNull { kotlin.math.abs(comp[it].toInt()) }!!
        val latency16k = peak - at
        println("RESAMPLER_REPORT roundTripLatency16kSamples=$latency16k latencyMs=${"%.3f".format(latency16k / 16.0)}")
        assertEquals(32, latency16k)
    }

    @Test
    fun sineRoundTripSnrAtTheImpulseLatency() {
        val n = 16_000
        val ref = ShortArray(n) { (8000 * sin(2 * PI * 1000.0 * it / 16_000.0)).toInt().toShort() }
        val r = VoiceV4Resampler()
        val out = r.down(r.up(ref))
        val lag = 32
        var sig = 0.0
        var err = 0.0
        for (k in 400 until n - 400) {
            val s = ref[k - lag].toDouble()
            val d = out[k].toDouble() - s
            sig += s * s
            err += d * d
        }
        val snr = 10 * log10(sig / err)
        println("RESAMPLER_REPORT sine1kHzRoundTripSnrDb=${"%.2f".format(snr)} lag16k=$lag")
        assertTrue("round-trip SNR too low: $snr dB", snr > 40.0)
    }

    @Test
    fun impulseResponseLengthIsTheDesignedFilter() {
        val impulse = ShortArray(64).also { it[0] = 20000 }
        val up = VoiceV4Resampler().up(impulse)
        val nonZero = up.indices.count { up[it] != 0.toShort() }
        println("RESAMPLER_REPORT impulseUpNonZeroSamples48k=$nonZero taps=${VoiceV4Resampler.TAPS}")
        assertTrue("impulse response should span the filter, was $nonZero", nonZero in 90..110)
    }
}
