package com.beamio.app

import java.util.concurrent.BlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Counted in-flight slots. [take] is all-or-nothing; [give] must never push the count above [total] (a violation is a bug
 * and throws, so it cannot hide behind a clamp).
 */
internal class VoiceV4SlotLedger(private val total: Int) {
    private val lock = Any()
    private var free = total

    fun take(n: Int): Boolean = synchronized(lock) {
        if (n <= 0 || free < n) false else {
            free -= n
            true
        }
    }

    fun give(n: Int) = synchronized(lock) {
        check(n >= 0 && free + n <= total) { "slot ledger over-returned: free=$free give=$n total=$total" }
        free += n
    }

    fun free(): Int = synchronized(lock) { free }
}

/**
 * R1/R2 (align-134): the uplink order. [prepare] runs on the one thread that calls these functions (the pump), in capture
 * order: it takes the sequence number and frames the literal. Only the seal-and-send action runs on the executor.
 */
internal object VoiceV4Uplink {
    /**
     * One frame (audio): takes a slot first; with no slot free the frame is dropped and no sequence number is used.
     * Returns true when the send was handed to [executor].
     */
    fun <F> submitOne(frame: F, slots: VoiceV4SlotLedger, executor: Executor, prepare: (F) -> (() -> Unit)?): Boolean {
        if (!slots.take(1)) return false
        val action = runCatching { prepare(frame) }.getOrNull()
        if (action == null) {
            slots.give(1)
            return false
        }
        val queued = runCatching {
            executor.execute {
                try {
                    runCatching(action)
                } finally {
                    slots.give(1)
                }
            }
        }.isSuccess
        if (!queued) slots.give(1)
        return queued
    }

    /**
     * P4: pumps a queue whose frames must not be dropped while no slot is free (control frames). A frame is taken from
     * the queue only when a slot is free, so it waits in the queue. Only this thread takes slots from [slots], so a slot seen
     * free here is still free when [submitOne] runs. A frame whose framing fails is still dropped.
     */
    fun <F> pumpWaiting(
        queue: BlockingQueue<F>,
        slots: VoiceV4SlotLedger,
        executor: Executor,
        running: () -> Boolean,
        prepare: (F) -> (() -> Unit)?,
    ) {
        try {
            while (running()) {
                if (slots.free() == 0) {
                    Thread.sleep(2)
                    continue
                }
                val frame = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                submitOne(frame, slots, executor, prepare)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * One BV01 frame of [packets] (R2). The caller has already reserved one slot per packet. Packets are framed in order
     * on this thread; if any framing fails, nothing is sent, all reserved slots are returned and [onLost] runs once (the
     * caller then asks for a keyframe). Otherwise every packet is sent concurrently, and each returns its own slot.
     */
    fun <F> sendFrame(
        packets: List<F>,
        slots: VoiceV4SlotLedger,
        executor: Executor,
        prepare: (F) -> (() -> Unit)?,
        onLost: () -> Unit,
    ): Boolean {
        val actions = ArrayList<() -> Unit>(packets.size)
        for (packet in packets) {
            val action = runCatching { prepare(packet) }.getOrNull()
            if (action == null) {
                slots.give(packets.size)
                runCatching(onLost)
                return false
            }
            actions += action
        }
        for (action in actions) {
            val queued = runCatching {
                executor.execute {
                    try {
                        runCatching(action)
                    } finally {
                        slots.give(1)
                    }
                }
            }.isSuccess
            if (!queued) slots.give(1)
        }
        return true
    }
}
