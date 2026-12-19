package com.beamio.app

/**
 * R4 (align-134, iOS VoiceV4Audio.play / startHoldDeadline / releaseHeld): the playout hold, with no Android types.
 *
 * Start: playback starts when 240 ms (3840 frames) are held, or 160 ms after the FIRST held block arrived; later blocks do
 * not restart that timer. Re-buffer: only when every written frame has been played (the playback head has caught up with
 * the frames written), never merely because no block arrived for a while. The head is a 32-bit counter that wraps; the
 * played count uses the signed difference between successive head readings, so the wrap is handled.
 */
internal class VoicePlayoutGate(
    private val prefillFrames: Long = 3_840L,
    private val maxWaitMs: Long = 160L,
    private val idlePollMs: Long = 200L,
) {
    /** True while held audio is waiting for a start (or for the played head to catch up after a drain). */
    var buffering = true
        private set
    private var firstAtMs = -1L
    private var pendingFrames = 0L
    private var writtenFrames = 0L
    private var playedFrames = 0L
    private var lastHead = 0
    private var baselineSet = false

    /** How long the caller may wait for the next block: the rest of the 160 ms window while holding, else the idle poll. */
    fun pollTimeoutMs(nowMs: Long): Long =
        if (buffering && pendingFrames > 0) (maxWaitMs - (nowMs - firstAtMs)).coerceAtLeast(1L) else idlePollMs

    /** A block arrived while buffering. Returns true when playback must start now. */
    fun onBlockWhileBuffering(nowMs: Long, frames: Long): Boolean {
        if (pendingFrames == 0L) firstAtMs = nowMs
        pendingFrames += frames
        return pendingFrames >= prefillFrames || nowMs - firstAtMs >= maxWaitMs
    }

    /** The poll window ended while buffering. Returns true when the 160 ms window from the first block has passed. */
    fun onTimeout(nowMs: Long): Boolean = buffering && pendingFrames > 0 && nowMs - firstAtMs >= maxWaitMs

    /** Playback starts: the held frames are written by the caller, and the head reading is the base for played frames. */
    fun startPlayback(head: Int) {
        buffering = false
        writtenFrames += pendingFrames
        pendingFrames = 0
        firstAtMs = -1L
        // The first reading is the baseline; after a re-buffer the frames played since the last reading are counted.
        if (baselineSet) recordHead(head) else lastHead = head
        baselineSet = true
    }

    /** A block written while playing. */
    fun onWritten(frames: Long) {
        writtenFrames += frames
    }

    /**
     * P1: a block arrives while playing. Returns true when everything written has already played: the block then starts a
     * re-buffer and the caller holds it (it is not written at once). Returns false after counting it as written.
     */
    fun onBlockWhilePlaying(head: Int, frames: Long): Boolean {
        if (onIdle(head)) return true
        writtenFrames += frames
        return false
    }

    /**
     * The poll window ended while playing. Re-buffers (returns true) only when every written frame has been played;
     * otherwise keeps playing and waits for the next block.
     */
    fun onIdle(head: Int): Boolean {
        if (buffering) return false
        recordHead(head)
        if (playedFrames < writtenFrames) return false
        buffering = true
        pendingFrames = 0
        firstAtMs = -1L
        return true
    }

    private fun recordHead(head: Int) {
        playedFrames += (head - lastHead).toLong()
        lastHead = head
    }
}
