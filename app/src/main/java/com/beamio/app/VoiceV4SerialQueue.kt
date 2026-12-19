package com.beamio.app

import java.util.concurrent.ExecutorService

/**
 * R5c (align-134): one serial worker for BV01 receive work (accept, tick and release). The caller never waits: [submit]
 * queues and returns at once. Up to [capacity] tasks may be waiting; when the queue is full the new task is dropped and
 * [onOverflow] runs once for that episode (the caller asks the peer for a keyframe). After [close], nothing new is accepted,
 * and the final task runs exactly once, after the tasks already queued (or inline if the worker refuses it).
 */
internal class VoiceV4SerialQueue(
    private val capacity: Int,
    private val onOverflow: () -> Unit,
    private val executor: ExecutorService,
) {
    private val lock = Any()
    private var pending = 0
    private var overflowing = false
    private var closed = false

    /** Queues [task]. Returns false when it was dropped (full, or closed). [dropNotice] false: a dropped task asks for nothing. */
    fun submit(dropNotice: Boolean = true, task: () -> Unit): Boolean {
        var notify = false
        var accepted = false
        synchronized(lock) {
            if (!closed) {
                if (pending < capacity) {
                    overflowing = false
                    pending++
                    accepted = true
                } else if (dropNotice && !overflowing) {
                    overflowing = true
                    notify = true
                }
            }
        }
        if (notify) runCatching { onOverflow() }
        if (!accepted) return false
        val queued = runCatching {
            executor.execute {
                try {
                    runCatching(task)
                } finally {
                    synchronized(lock) { pending-- }
                }
            }
        }.isSuccess
        if (!queued) synchronized(lock) { pending-- }
        return queued
    }

    /** Stops accepting work; [finalTask] runs once, after the queued tasks, on the same worker. Later calls do nothing. */
    fun close(finalTask: () -> Unit) {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        val queued = runCatching {
            executor.execute { runCatching(finalTask) }
        }.isSuccess
        if (!queued) runCatching(finalTask)
        executor.shutdown()
    }
}
