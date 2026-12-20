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

    /** Longest edge of the sent BV01 picture; equals the video edge declared in the media caps (320 is the lowest tier). */
    const val MAX_EDGE = 480
}

/** Whole-frame queue of [capacity] frames: a frame is queued whole or refused whole, never split. */
internal class VoiceV4WholeFrameQueue<T>(capacity: Int = 1) {
    private val slot = ArrayBlockingQueue<T>(capacity)

    /** False when the queue is full; the caller drops the whole frame. */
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

/** One plane of a YUV_420_888 image: its bytes, the distance between rows and the distance between samples of one row. */
internal class VoiceV4YuvPlane(val bytes: ByteArray, val rowStride: Int, val pixelStride: Int)

/** Camera YUV is full range (JFIF); the encoder stream is limited range: 0..255 becomes 16..235, rounded. */
internal val VOICE_V4_LUMA_TO_LIMITED = ByteArray(256) { (16 + (it * 219 * 2 + 255) / 510).toByte() }

/** Full-range chroma around 128 becomes 16..240, rounded; 128 stays 128. */
internal val VOICE_V4_CHROMA_TO_LIMITED =
    ByteArray(256) { (128 + Math.floorDiv((it - 128) * 224 * 2 + 255, 510)).toByte() }

/**
 * A full-range YUV_420_888 image to upright limited-range NV21 in a new array. The crop rectangle is in luma pixels; it is
 * reduced to even edges so that luma and chroma stay aligned. [rotation] is the clockwise degrees from ImageInfo (0, 90, 180 or
 * 270). Every sample is read by its plane's own strides, so planar, semi-planar (U and V sharing memory) and padded rows all
 * work, and the last row may end right after its last sample.
 */
internal fun yuv420ToNv21(
    y: VoiceV4YuvPlane, u: VoiceV4YuvPlane, v: VoiceV4YuvPlane,
    cropLeft: Int, cropTop: Int, cropWidth: Int, cropHeight: Int, rotation: Int,
): VoiceV4Nv21 {
    require(cropLeft >= 0 && cropTop >= 0) { "bad crop origin" }
    val left = (cropLeft + 1) and 1.inv()
    val top = (cropTop + 1) and 1.inv()
    val width = (cropLeft + cropWidth - left) and 1.inv()
    val height = (cropTop + cropHeight - top) and 1.inv()
    require(width >= 2 && height >= 2) { "frame too small" }
    val quarter = rotation == 90 || rotation == 270
    val outW = if (quarter) height else width
    val outH = if (quarter) width else height
    val luma = outW * outH
    val out = ByteArray(luma + luma / 2)
    rotatePlane(y, left, top, width, height, rotation, VOICE_V4_LUMA_TO_LIMITED, out, 0, 1)
    // NV21 stores V first, then U.
    rotatePlane(v, left / 2, top / 2, width / 2, height / 2, rotation, VOICE_V4_CHROMA_TO_LIMITED, out, luma, 2)
    rotatePlane(u, left / 2, top / 2, width / 2, height / 2, rotation, VOICE_V4_CHROMA_TO_LIMITED, out, luma + 1, 2)
    return VoiceV4Nv21(out, outW, outH)
}

/** Writes the [w] by [h] window of [plane] at ([left], [top]), turned clockwise by [rotation] and mapped through [table]. */
private fun rotatePlane(
    plane: VoiceV4YuvPlane, left: Int, top: Int, w: Int, h: Int, rotation: Int,
    table: ByteArray, out: ByteArray, outOffset: Int, outStep: Int,
) {
    val row = plane.rowStride
    val pixel = plane.pixelStride
    val src = plane.bytes
    require(pixel >= 1 && row >= (left + w - 1) * pixel + 1) { "bad plane strides" }
    require(src.size > (top + h - 1) * row + (left + w - 1) * pixel) { "short plane" }
    val quarter = rotation == 90 || rotation == 270
    val outW = if (quarter) h else w
    val outH = if (quarter) w else h
    var o = outOffset
    for (oy in 0 until outH) {
        var p: Int
        val step: Int
        when (rotation) {
            90 -> { p = (top + h - 1) * row + (left + oy) * pixel; step = -row }
            180 -> { p = (top + h - 1 - oy) * row + (left + w - 1) * pixel; step = -pixel }
            270 -> { p = top * row + (left + w - 1 - oy) * pixel; step = row }
            else -> { p = (top + oy) * row + left * pixel; step = pixel }
        }
        for (ox in 0 until outW) {
            out[o] = table[src[p].toInt() and 0xFF]
            o += outStep
            p += step
        }
    }
}
