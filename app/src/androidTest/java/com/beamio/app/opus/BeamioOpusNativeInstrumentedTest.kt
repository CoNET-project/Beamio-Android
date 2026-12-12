package com.beamio.app.opus

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.sin

/**
 * x86_64 / device smoke against the pinned libbeamio_opus.so.
 * Skipped by D558e when another simulator/AVD is already booted on the host.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class BeamioOpusNativeInstrumentedTest {

    @Test
    fun cbrPacketSizesMatchParamsAt16_20_24kbps() {
        for (bps in intArrayOf(16_000, 20_000, 24_000)) {
            BeamioOpusCodec(bitrateBps = bps).use { codec ->
                val pcm = syntheticFrame(0)
                val packet = codec.encode(pcm)
                assertEquals(
                    "CBR packet bytes at $bps",
                    BeamioOpusCodec.expectedCbrPacketBytes(bps),
                    packet.size,
                )
                assertTrue(packet.size <= BeamioOpusCodec.MAX_PACKET_BYTES)
            }
        }
    }

    @Test
    fun sixtySecondBoundaryAllPacketsAtMost200() {
        BeamioOpusCodec(bitrateBps = 24_000).use { codec ->
            val totalFrames = 60_000 / BeamioOpusCodec.FRAME_MS
            var minLen = Int.MAX_VALUE
            var maxLen = 0
            val hist = IntArray(BeamioOpusCodec.MAX_PACKET_BYTES + 1)
            val digest = MessageDigest.getInstance("SHA-256")
            for (i in 0 until totalFrames) {
                val pcm = longSignalFrame(i)
                val packet = codec.encode(pcm)
                assertTrue("packet $i len=${packet.size}", packet.size <= 200)
                minLen = minOf(minLen, packet.size)
                maxLen = maxOf(maxLen, packet.size)
                hist[packet.size]++
                digest.update(packet)
                val decoded = codec.decode(packet)
                assertEquals(BeamioOpusCodec.FRAME_SAMPLES, decoded.size)
            }
            assertEquals(180, minLen)
            assertEquals(180, maxLen)
            assertEquals(totalFrames, hist[180])
            // Stable digest of all packets (native CBR) for regression logs.
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            assertEquals(64, hex.length)
        }
    }

    /** One 60 ms frame of tone used for short CBR checks. */
    private fun syntheticFrame(frameIndex: Int): ShortArray {
        val pcm = ShortArray(BeamioOpusCodec.FRAME_SAMPLES)
        val f = 440.0 + (frameIndex % 10) * 20.0
        for (i in pcm.indices) {
            val t = (frameIndex * BeamioOpusCodec.FRAME_SAMPLES + i).toDouble() / BeamioOpusCodec.SAMPLE_RATE_HZ
            pcm[i] = (sin(2.0 * PI * f * t) * 0.4 * Short.MAX_VALUE).toInt().toShort()
        }
        return pcm
    }

    /**
     * 60 s boundary signal (r2 §8): 20 s AM noise, 10 s silence, 10 s sweep, 20 s full-scale noise.
     */
    private fun longSignalFrame(frameIndex: Int): ShortArray {
        val pcm = ShortArray(BeamioOpusCodec.FRAME_SAMPLES)
        val startMs = frameIndex * BeamioOpusCodec.FRAME_MS
        for (i in pcm.indices) {
            val sampleIndex = frameIndex * BeamioOpusCodec.FRAME_SAMPLES + i
            val tSec = sampleIndex.toDouble() / BeamioOpusCodec.SAMPLE_RATE_HZ
            val ms = startMs + i * BeamioOpusCodec.FRAME_MS / BeamioOpusCodec.FRAME_SAMPLES
            val sample = when {
                ms < 20_000 -> {
                    val carrier = sin(2.0 * PI * 180.0 * tSec)
                    val noise = pseudoNoise(sampleIndex) * 0.35
                    (carrier * 0.25 + noise) * Short.MAX_VALUE
                }
                ms < 30_000 -> 0.0
                ms < 40_000 -> {
                    val sweepT = (ms - 30_000) / 10_000.0
                    val freq = 100.0 + sweepT * (8000.0 - 100.0)
                    sin(2.0 * PI * freq * tSec) * 0.5 * Short.MAX_VALUE
                }
                else -> pseudoNoise(sampleIndex) * 0.99 * Short.MAX_VALUE // ~-1 dBFS
            }
            pcm[i] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return pcm
    }

    private fun pseudoNoise(i: Int): Double {
        var x = (i * 1103515245 + 12345).toLong() and 0x7fffffffL
        return (x.toDouble() / 0x7fffffffL) * 2.0 - 1.0
    }
}
