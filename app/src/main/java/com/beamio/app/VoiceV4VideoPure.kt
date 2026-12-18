package com.beamio.app

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Shell constants for the BV01 video path. The values mirror the SDK (`Bv01.CODEC_H264`, `MediaControl`, caps names).
 * The SDK keeps them internal, so the shell carries its own copy.
 */
internal object VoiceV4Bv01 {
    /** BV01 codec code for H.264 (SDK `Bv01.CODEC_H264`). */
    const val CODEC_H264 = 1

    /** Caps video codec name for H.264 (SDK caps). */
    const val CAPS_H264 = "h264"

    /**
     * Reassembly key for the peer's stream. The shell has no caller/callee role; each receiver takes one peer stream,
     * so a fixed key is enough.
     */
    const val PEER_DIRECTION = "peer"

    /** Peer's picture-loss request on the kind 2 control channel (SDK `MediaControl.TYPE_PLI`). */
    const val PLI_TYPE = "voice_video_pli_v1"

    /** Longest edge for the BV01 camera feed (project default 640; 320 is the lowest tier). */
    const val MAX_EDGE = 640
}

/** Whole-frame queue with a single slot: a frame is queued whole or refused whole, never split. */
internal class VoiceV4WholeFrameQueue<T> {
    private val slot = ArrayBlockingQueue<T>(1)

    /** False when the slot is taken; the caller drops the whole frame. */
    fun offer(frame: T): Boolean = slot.offer(frame)

    fun poll(timeoutMs: Long): T? = slot.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun clear() = slot.clear()
}

/**
 * Sends one whole BV01 frame: packets in order. Stops early only when [closed] reports true, so a frame is never
 * split by a partial send that is not a closure.
 */
internal fun sendVoiceV4WholeFrame(frame: List<ByteArray>, closed: () -> Boolean, send: (ByteArray) -> Unit) {
    for (packet in frame) {
        if (closed()) return
        send(packet)
    }
}

/** True when a kind 2 control object is the peer's picture-loss request. */
internal fun isVoiceV4PliType(type: String?): Boolean = type == VoiceV4Bv01.PLI_TYPE

/** An NV21 frame and its size after rotation. */
internal class VoiceV4Nv21(val bytes: ByteArray, val width: Int, val height: Int)

/**
 * Packed RGBA_8888 (rows [rowStride] bytes apart, as an ImageProxy plane gives it) to upright NV21 (BT.601, limited
 * range). [rotation] is the clockwise degrees from ImageInfo (0, 90, 180 or 270). Chroma is taken from the top-left
 * pixel of each 2x2 block. Odd output sizes are cropped by one row or column so that 4:2:0 holds.
 */
internal fun rgbaToNv21(rgba: ByteArray, rowStride: Int, width: Int, height: Int, rotation: Int): VoiceV4Nv21 {
    require(width > 0 && height > 0 && rowStride >= width * 4) { "bad frame geometry" }
    require(rgba.size >= rowStride * (height - 1) + width * 4) { "short RGBA buffer" }
    val quarter = rotation == 90 || rotation == 270
    val rawW = if (quarter) height else width
    val rawH = if (quarter) width else height
    val outW = rawW and 1.inv()
    val outH = rawH and 1.inv()
    require(outW >= 2 && outH >= 2) { "frame too small" }
    val out = ByteArray(outW * outH + outW * outH / 2)
    fun clamp(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v
    fun source(ox: Int, oy: Int): Int {
        val sx: Int
        val sy: Int
        when (rotation) {
            90 -> { sx = oy; sy = height - 1 - ox }
            180 -> { sx = width - 1 - ox; sy = height - 1 - oy }
            270 -> { sx = width - 1 - oy; sy = ox }
            else -> { sx = ox; sy = oy }
        }
        return sy * rowStride + sx * 4
    }
    for (oy in 0 until outH) {
        for (ox in 0 until outW) {
            val p = source(ox, oy)
            val r = rgba[p].toInt() and 0xFF
            val g = rgba[p + 1].toInt() and 0xFF
            val b = rgba[p + 2].toInt() and 0xFF
            out[oy * outW + ox] = clamp(((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
        }
    }
    val chromaBase = outW * outH
    for (cy in 0 until outH / 2) {
        for (cx in 0 until outW / 2) {
            val p = source(cx * 2, cy * 2)
            val r = rgba[p].toInt() and 0xFF
            val g = rgba[p + 1].toInt() and 0xFF
            val b = rgba[p + 2].toInt() and 0xFF
            val u = clamp(((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)
            val v = clamp(((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)
            val i = chromaBase + cy * outW + cx * 2
            out[i] = v.toByte()
            out[i + 1] = u.toByte()
        }
    }
    return VoiceV4Nv21(out, outW, outH)
}
