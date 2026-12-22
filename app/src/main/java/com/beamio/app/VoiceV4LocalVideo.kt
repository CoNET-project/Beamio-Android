package com.beamio.app

/**
 * H44: this side's camera of one V4 call, as told to the peer. One instance per media object, so a new call starts clean
 * and [close] ends every pending repeat.
 *
 * The peer drops pictures stamped at or before the "off" time, so control times and video packet times are issued here,
 * under one lock and in order: no packet framed after the "off" leaves, every packet framed before it is not later than it,
 * and everything after a new "on" is later than it.
 */
internal class VoiceV4LocalVideo(
    private val clockMs: () -> Long,
    /** Runs [action] after [delayMs]. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    /** Sends one `voice_video_enable_v1` / `voice_video_disable_v1` with send time [at]. */
    private val send: (enable: Boolean, at: Long) -> Unit,
) {
    private var off = false
    private var closed = false
    private var generation = 0
    private var controlMs = 0L
    private var offMs = 0L
    private var frameMs = 0L

    @Synchronized fun isOff(): Boolean = off

    /** The camera is on. Pending repeats of an earlier "off" are dropped. */
    @Synchronized fun on() {
        if (closed) return
        generation++
        off = false
        controlMs = maxOf(clockMs(), controlMs + 1L)
        send(true, controlMs)
    }

    /** The camera is off. The control is repeated on [BeamioPeerVideoGate.OFF_REPEAT_MS] with the same send time. */
    @Synchronized fun off() {
        if (closed) return
        val mine = ++generation
        off = true
        controlMs = maxOf(clockMs(), controlMs + 1L, frameMs)
        offMs = controlMs
        val at = controlMs
        for (delay in BeamioPeerVideoGate.OFF_REPEAT_MS) {
            if (delay <= 0L) send(false, at) else later(delay) { repeat(mine, at) }
        }
    }

    @Synchronized private fun repeat(mine: Int, at: Long) {
        if (!closed && mine == generation) send(false, at)
    }

    /** Frames one video packet with its send time. Null (nothing framed) while the camera is off. */
    @Synchronized fun <R> frame(action: (captureMs: Long) -> R): R? {
        if (closed || off) return null
        frameMs = maxOf(clockMs(), offMs + 1L, frameMs)
        return action(frameMs)
    }

    @Synchronized fun close() {
        closed = true
        generation++
    }
}
