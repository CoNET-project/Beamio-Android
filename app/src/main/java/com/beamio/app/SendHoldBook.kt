package com.beamio.app

/**
 * The sends the shell holds the process for, one entry per send instance (not per request id).
 *
 * A page may reuse a request number, so a number alone cannot say which send an answer or a timeout belongs to. Each send gets its own instance
 * number when it starts. An answer that carries that number ends that instance only when its request number is the instance's own. An answer without it (an older SDK, or an answer the SDK
 * could not mark) ends a send only when that request number has exactly one live instance. A timeout ends only its own instance, and does
 * nothing when it is already gone. No Android types: the timers and the wake lock stay with the caller.
 */
internal class SendHoldBook(private val maxHoldMs: Long) {
    private class Entry(val reqId: Int, val startedAt: Long)

    private val live = LinkedHashMap<Long, Entry>()
    private var next = 1L

    /** A send starts. Returns its instance number. */
    @Synchronized
    fun begin(reqId: Int, now: Long): Long {
        val inst = next++
        live[inst] = Entry(reqId, now)
        return inst
    }

    /** An answer for [reqId] arrived, with [inst] when the SDK echoed it. Returns the instance it ended, or null when it ended none. */
    @Synchronized
    fun answer(reqId: Int, inst: Long?): Long? {
        // Both numbers must agree: a mark of another request number ends nothing.
        if (inst != null) return if (live[inst]?.reqId == reqId) { live.remove(inst); inst } else null
        val same = live.filterValues { it.reqId == reqId }.keys
        if (same.size != 1) return null
        val only = same.first()
        live.remove(only)
        return only
    }

    /** The timer of [inst] fired. True when it ended that instance; false when the instance was already gone. */
    @Synchronized
    fun timeout(inst: Long): Boolean = live.remove(inst) != null

    /** Drops instances older than the hold limit; returns how many. */
    @Synchronized
    fun prune(now: Long): Int {
        val before = live.size
        live.entries.removeIf { now - it.value.startedAt > maxHoldMs }
        return before - live.size
    }

    @Synchronized fun isEmpty(): Boolean = live.isEmpty()
    @Synchronized fun size(): Int = live.size
}
