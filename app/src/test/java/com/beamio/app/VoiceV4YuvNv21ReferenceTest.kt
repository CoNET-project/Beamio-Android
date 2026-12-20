package com.beamio.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Checks yuv420ToNv21 against an independent per-pixel reference: full-range YUV_420_888 to upright limited-range NV21.
 * Padded rows, shared (semi-planar) and separate chroma planes, an odd crop origin and the four rotations are covered.
 */
class VoiceV4YuvNv21ReferenceTest {
    /** Limited range by rounding the scaled full-range value (no ties occur for these scales). */
    private fun lumaRef(y: Int): Int = 16 + Math.round(y * 219.0 / 255.0).toInt()
    private fun chromaRef(c: Int): Int = 128 + Math.round((c - 128) * 224.0 / 255.0).toInt()

    /** Source sample of plane p (0 Y, 1 U, 2 V) at (x, y); differs per plane, so a swapped plane cannot match. */
    private fun src(p: Int, x: Int, y: Int): Int = (x * 37 + y * 91 + p * 53 + (x * y) % 29) and 0xFF

    private class Planes(val y: VoiceV4YuvPlane, val u: VoiceV4YuvPlane, val v: VoiceV4YuvPlane)

    /** Lays out a w by h frame. Padding bytes hold 0xEE. Shared: U and V interleave in one buffer, V at even offsets. */
    private fun planes(w: Int, h: Int, pad: Int, shared: Boolean): Planes {
        val cw = w / 2
        val ch = h / 2
        val yRow = w + pad
        // The last row ends right after its last sample.
        val yBuf = ByteArray((h - 1) * yRow + w) { 0xEE.toByte() }
        for (y in 0 until h) for (x in 0 until w) yBuf[y * yRow + x] = src(0, x, y).toByte()
        if (shared) {
            val cRow = 2 * cw + pad
            val buf = ByteArray((ch - 1) * cRow + 2 * cw) { 0xEE.toByte() }
            for (y in 0 until ch) for (x in 0 until cw) {
                buf[y * cRow + 2 * x] = src(2, x, y).toByte()
                buf[y * cRow + 2 * x + 1] = src(1, x, y).toByte()
            }
            return Planes(
                VoiceV4YuvPlane(yBuf, yRow, 1),
                VoiceV4YuvPlane(buf.copyOfRange(1, buf.size), cRow, 2),
                VoiceV4YuvPlane(buf, cRow, 2),
            )
        }
        val cRow = cw + pad
        val uBuf = ByteArray((ch - 1) * cRow + cw) { 0xEE.toByte() }
        val vBuf = ByteArray((ch - 1) * cRow + cw) { 0xEE.toByte() }
        for (y in 0 until ch) for (x in 0 until cw) {
            uBuf[y * cRow + x] = src(1, x, y).toByte()
            vBuf[y * cRow + x] = src(2, x, y).toByte()
        }
        return Planes(VoiceV4YuvPlane(yBuf, yRow, 1), VoiceV4YuvPlane(uBuf, cRow, 1), VoiceV4YuvPlane(vBuf, cRow, 1))
    }

    /** A crop window in plane coordinates: origin rounded up to even, far edge rounded down to even. */
    private class Window(val l: Int, val t: Int, val w: Int, val h: Int)

    private fun window(cl: Int, ct: Int, cw: Int, ch: Int): Window {
        val l = cl + (cl and 1)
        val t = ct + (ct and 1)
        val r = (cl + cw) and 1.inv()
        val b = (ct + ch) and 1.inv()
        return Window(l, t, r - l, b - t)
    }

    /** Source (x, y) of output pixel (ox, oy) for a clockwise [rot] turn of [win]. */
    private fun from(rot: Int, win: Window, ox: Int, oy: Int): Pair<Int, Int> = when (rot) {
        0 -> (win.l + ox) to (win.t + oy)
        90 -> (win.l + oy) to (win.t + win.h - 1 - ox)
        180 -> (win.l + win.w - 1 - ox) to (win.t + win.h - 1 - oy)
        270 -> (win.l + win.w - 1 - oy) to (win.t + ox)
        else -> error("rotation $rot")
    }

    private fun reference(win: Window, rot: Int): Pair<ByteArray, IntArray> {
        val quarter = rot == 90 || rot == 270
        val outW = if (quarter) win.h else win.w
        val outH = if (quarter) win.w else win.h
        val out = ByteArray(outW * outH * 3 / 2)
        for (oy in 0 until outH) for (ox in 0 until outW) {
            val (sx, sy) = from(rot, win, ox, oy)
            out[oy * outW + ox] = lumaRef(src(0, sx, sy)).toByte()
        }
        val luma = outW * outH
        val cWin = Window(win.l / 2, win.t / 2, win.w / 2, win.h / 2)
        for (cy in 0 until outH / 2) for (cx in 0 until outW / 2) {
            val (sx, sy) = from(rot, cWin, cx, cy)
            val i = luma + 2 * (cy * (outW / 2) + cx)
            out[i] = chromaRef(src(2, sx, sy)).toByte()
            out[i + 1] = chromaRef(src(1, sx, sy)).toByte()
        }
        return out to intArrayOf(outW, outH)
    }

    private fun check(w: Int, h: Int, pad: Int, shared: Boolean) {
        // Crop starts at (3, 5), both odd, and stops one pixel short of the frame edges.
        val crop = window(3, 5, w - 4, h - 6)
        for (rot in intArrayOf(0, 90, 180, 270)) {
            val p = planes(w, h, pad, shared)
            val got = yuv420ToNv21(p.y, p.u, p.v, 3, 5, w - 4, h - 6, rot)
            val (want, dims) = reference(crop, rot)
            val label = "w=$w h=$h pad=$pad shared=$shared rot=$rot"
            assertEquals("width $label", dims[0], got.width)
            assertEquals("height $label", dims[1], got.height)
            assertArrayEquals(label, want, got.bytes)
        }
    }

    @Test fun limitedRangeTableEndpointsAreExact() {
        assertEquals(16, VOICE_V4_LUMA_TO_LIMITED[0].toInt() and 0xFF)
        assertEquals(235, VOICE_V4_LUMA_TO_LIMITED[255].toInt() and 0xFF)
        assertEquals(16, VOICE_V4_CHROMA_TO_LIMITED[0].toInt() and 0xFF)
        assertEquals(128, VOICE_V4_CHROMA_TO_LIMITED[128].toInt() and 0xFF)
        assertEquals(240, VOICE_V4_CHROMA_TO_LIMITED[255].toInt() and 0xFF)
    }

    @Test fun limitedRangeTablesMatchTheReferenceForEveryValue() {
        for (i in 0..255) {
            assertEquals("luma $i", lumaRef(i), VOICE_V4_LUMA_TO_LIMITED[i].toInt() and 0xFF)
            assertEquals("chroma $i", chromaRef(i), VOICE_V4_CHROMA_TO_LIMITED[i].toInt() and 0xFF)
        }
    }

    @Test fun frame480x360MatchesTheReferenceAcrossPaddingSharingAndRotation() {
        for (pad in intArrayOf(0, 16, 32)) for (shared in booleanArrayOf(false, true)) check(480, 360, pad, shared)
    }

    @Test fun frame640x480MatchesTheReferenceAcrossPaddingSharingAndRotation() {
        for (pad in intArrayOf(0, 16, 32)) for (shared in booleanArrayOf(false, true)) check(640, 480, pad, shared)
    }

    @Test fun quarterTurnsSwapDimensionsAndNv21LengthIsOneAndAHalfTimesTheArea() {
        // The 480 by 360 frame cropped at (3, 5) with size 476 by 354 keeps a 474 by 352 window.
        val p = planes(480, 360, 0, shared = true)
        for (rot in intArrayOf(0, 90, 180, 270)) {
            val got = yuv420ToNv21(p.y, p.u, p.v, 3, 5, 476, 354, rot)
            val quarter = rot == 90 || rot == 270
            assertEquals("width rot=$rot", if (quarter) 352 else 474, got.width)
            assertEquals("height rot=$rot", if (quarter) 474 else 352, got.height)
            assertEquals("length rot=$rot", got.width * got.height * 3 / 2, got.bytes.size)
        }
    }
}
