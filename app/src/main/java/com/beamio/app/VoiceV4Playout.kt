package com.beamio.app

import java.util.ArrayDeque

/*
 * Playout pacing of one V4 call, with no Android types so it runs on the JVM.
 *
 * One thread (the audio-priority playout thread) calls [VoiceV4PlayoutPacer.step] in a loop. The blocking write of the
 * track sets the pace: Opus blocks are pulled one per write, and the BPCM path is fed from [VoiceV4PlayoutBacklog].
 * When BPCM runs dry the pacer writes short silence so the track never stops; nothing is re-buffered.
 */

/** The writing end of the playout track. Production wraps an AudioTrack; tests use a fake. */
internal interface VoiceV4PlayoutTrack {
    /** Blocking write. Returns the bytes taken (> 0), 0 when the track takes nothing, or a negative error code. */
    fun write(bytes: ByteArray, offset: Int, length: Int): Int

    /** The playback head in frames: a 32-bit counter that may wrap. */
    fun headFrames(): Int
}

/**
 * BPCM blocks (16 kHz mono PCM16) waiting for the playout thread. Offered from the receive and reorder threads.
 *
 * Bounds: never more than [maxMs] (a single longer block is kept alone); the oldest blocks go first. 1280 ms holds a
 * whole reorder window of 8 blocks of 160 ms released at once. While the queue stays above [targetMs] for
 * [drainEveryMs], one oldest block is dropped, so a delay left by a burst shrinks again. Every drop is counted.
 */
internal class VoiceV4PlayoutBacklog(
    maxMs: Int = DEFAULT_MAX_MS,
    targetMs: Int = DEFAULT_TARGET_MS,
    private val drainEveryMs: Long = DEFAULT_DRAIN_EVERY_MS,
) {
    private val lock = Object()
    private val blocks = ArrayDeque<ByteArray>()
    private val maxBytes = maxMs * BYTES_PER_MS
    private val targetBytes = targetMs * BYTES_PER_MS
    private var bytes = 0
    private var aboveSinceMs = -1L
    private var closed = false

    @Volatile
    var evictedCount: Int = 0
        private set

    val queuedMs: Int get() = synchronized(lock) { bytes / BYTES_PER_MS }

    fun offer(pcm: ByteArray) {
        synchronized(lock) {
            if (closed || pcm.isEmpty()) return
            blocks.addLast(pcm)
            bytes += pcm.size
            while (bytes > maxBytes && blocks.size > 1) dropOldestLocked()
            lock.notifyAll()
        }
    }

    /** The oldest block, or null when empty. [nowMs] is a monotonic clock. */
    fun poll(nowMs: Long): ByteArray? {
        synchronized(lock) {
            if (bytes <= targetBytes) {
                aboveSinceMs = -1L
            } else if (aboveSinceMs < 0L) {
                aboveSinceMs = nowMs
            } else if (nowMs - aboveSinceMs >= drainEveryMs && blocks.size > 1) {
                dropOldestLocked()
                aboveSinceMs = nowMs
            }
            val next = blocks.pollFirst() ?: return null
            bytes -= next.size
            return next
        }
    }

    /** Waits at most [timeoutMs] while empty; an offer or [close] wakes it. */
    fun awaitData(timeoutMs: Long) {
        synchronized(lock) {
            if (!closed && blocks.isEmpty() && timeoutMs > 0L) lock.wait(timeoutMs)
        }
    }

    fun clear() {
        synchronized(lock) {
            blocks.clear()
            bytes = 0
            aboveSinceMs = -1L
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            clear()
            lock.notifyAll()
        }
    }

    private fun dropOldestLocked() {
        val dropped = blocks.pollFirst() ?: return
        bytes -= dropped.size
        evictedCount++
    }

    companion object {
        const val DEFAULT_MAX_MS: Int = 1_280
        const val DEFAULT_TARGET_MS: Int = 480
        const val DEFAULT_DRAIN_EVERY_MS: Long = 1_000L
        private const val BYTES_PER_MS: Int = 32
    }
}

/** What one [VoiceV4PlayoutPacer.step] did. */
internal enum class VoiceV4PlayoutStep { BACKLOG, OPUS, SILENCE, IDLE, ERROR }

/**
 * The decision of the playout thread, one block per call. All methods are called on that one thread;
 * [underrunCount] may be read from any thread.
 *
 * Order: queued BPCM first (it is older than what follows a switch to Opus), then one Opus block while Opus is the
 * receive source (lost frames are concealed inside the SDK, which returns silence when it has nothing), else silence
 * when the track is about to run dry or nothing has been written for [STALL_MS].
 */
internal class VoiceV4PlayoutPacer(
    private val backlog: VoiceV4PlayoutBacklog,
    private val opusActive: () -> Boolean,
    private val pullOpus: () -> ByteArray?,
    private val isClosed: () -> Boolean,
) {
    private var track: VoiceV4PlayoutTrack? = null
    private var writtenFrames = 0L
    private var playedFrames = 0L
    private var lastHead = 0
    private var lastWriteMs = -1L
    private var filling = false
    private val silence = ByteArray(SILENCE_BYTES)

    /** Times the audio path ran dry and silence started; a run of silence blocks counts once. */
    @Volatile
    var underrunCount: Int = 0
        private set

    /** The code of the last failed write: 0 or negative. */
    var lastError: Int = 0
        private set

    /** A new track: the written and played counts start again. */
    fun attach(newTrack: VoiceV4PlayoutTrack) {
        track = newTrack
        writtenFrames = 0L
        playedFrames = 0L
        lastHead = newTrack.headFrames()
        lastWriteMs = -1L
    }

    fun step(nowMs: Long): VoiceV4PlayoutStep {
        val out = track ?: return VoiceV4PlayoutStep.IDLE
        if (isClosed()) return VoiceV4PlayoutStep.IDLE
        val queued = backlog.poll(nowMs)
        if (queued != null) {
            filling = false
            return write(out, queued, nowMs, VoiceV4PlayoutStep.BACKLOG)
        }
        if (opusActive()) {
            val block = pullOpus()
            if (block != null) {
                filling = false
                return write(out, block, nowMs, VoiceV4PlayoutStep.OPUS)
            }
        }
        val head = out.headFrames()
        playedFrames += (head - lastHead).toLong()
        lastHead = head
        val unplayed = writtenFrames - playedFrames
        val stalled = lastWriteMs < 0L || nowMs - lastWriteMs >= STALL_MS
        if (unplayed >= LOW_WATER_FRAMES && !stalled) return VoiceV4PlayoutStep.IDLE
        // Silence before the first audio is the start of the track, not an underrun.
        if (!filling && writtenFrames > 0L) underrunCount++
        filling = true
        return write(out, silence, nowMs, VoiceV4PlayoutStep.SILENCE)
    }

    private fun write(
        out: VoiceV4PlayoutTrack,
        block: ByteArray,
        nowMs: Long,
        kind: VoiceV4PlayoutStep,
    ): VoiceV4PlayoutStep {
        var offset = 0
        while (offset < block.size && !isClosed()) {
            val n = out.write(block, offset, block.size - offset)
            if (n <= 0) {
                lastError = n
                return VoiceV4PlayoutStep.ERROR
            }
            offset += n
            writtenFrames += (n / 2).toLong()
        }
        lastWriteMs = nowMs
        return kind
    }

    companion object {
        /** 60 ms of 16 kHz mono: below this much unplayed audio, silence is added. */
        const val LOW_WATER_FRAMES: Long = 960L
        /** 20 ms of silence. */
        const val SILENCE_BYTES: Int = 640
        const val IDLE_WAIT_MS: Long = 10L
        /** The longest time without a write, whatever the playback head says. */
        const val STALL_MS: Long = 200L
    }
}
