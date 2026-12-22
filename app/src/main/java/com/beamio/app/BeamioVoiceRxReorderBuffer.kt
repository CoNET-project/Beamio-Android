package com.beamio.app

/**
 * Audio RX sequence reorder buffer (A-2).
 *
 * Holds out-of-order frames until the next expected seq arrives or the hold
 * window expires. Fixes the two PWA defects: the wait timer resets when the
 * head gap changes, and a timeout skips only the current hole (not later held
 * frames). Counters split [skippedByWindow] / [skippedByTimeout].
 *
 * Default window 8 frames; absolute ahead cap 12. The wait for a missing frame is
 * capped at [DEFAULT_MAX_HOLD_MS] whatever the window and frame length give.
 * Not thread-safe — the caller holds its own lock.
 */
class BeamioVoiceRxReorderBuffer(
    windowN: Int = DEFAULT_WINDOW,
    maxAhead: Int = DEFAULT_MAX_AHEAD,
    private val frameMs: Int = DEFAULT_FRAME_MS,
    private val maxHoldMs: Int = DEFAULT_MAX_HOLD_MS,
) {
    data class HeldSlot(val payload: ByteArray, val arrivedAtMs: Long)

    companion object {
        const val DEFAULT_WINDOW = 8
        const val DEFAULT_MAX_AHEAD = 12
        const val DEFAULT_FRAME_MS = 80
        /** Upper bound of the wait for a missing frame (guide §0A clause 71 item 3). */
        const val DEFAULT_MAX_HOLD_MS = 240
        private const val SEQ_MAX = 0xFFFF_FFFEL
        private const val NO_DEADLINE = Long.MIN_VALUE
    }

    init {
        require(windowN in 1..DEFAULT_MAX_AHEAD) {
            "windowN=$windowN must be in 1..$DEFAULT_MAX_AHEAD"
        }
        require(maxAhead in windowN..DEFAULT_MAX_AHEAD) {
            "maxAhead=$maxAhead must be in $windowN..$DEFAULT_MAX_AHEAD"
        }
    }

    val windowN: Int = windowN
    val maxAhead: Int = maxAhead
    val holdMs: Int get() = minOf(windowN * frameMs, maxHoldMs)

    var next: Long? = null
        private set
    var highest: Long = -1L
        private set
    var skippedByWindow: Int = 0
        private set
    var skippedByTimeout: Int = 0
        private set
    var released: Int = 0
        private set
    var duplicate: Int = 0
        private set
    var lateBeyondWindow: Int = 0
        private set

    private val held = HashMap<Long, HeldSlot>()
    private val fillers = HashSet<Long>()
    private var armedDeadline = NO_DEADLINE

    val skippedHoles: Int get() = skippedByWindow + skippedByTimeout
    val heldSize: Int get() = held.size
    fun needsHoldTimer(): Boolean = nextHoldDeadlineMs() != null
    fun armedHoldSeq(): Long? = next?.takeIf { needsHoldTimer() }
    fun markHoldTimerArmed(@Suppress("UNUSED_PARAMETER") forSeq: Long) { armedDeadline = nextHoldDeadlineMs() ?: NO_DEADLINE }
    fun markHoldTimerArmed(forSeq: Int) = markHoldTimerArmed(forSeq.toLong())
    fun clearHoldTimer() { armedDeadline = NO_DEADLINE }

    fun reset() {
        held.clear()
        fillers.clear()
        next = null
        highest = -1L
        armedDeadline = NO_DEADLINE
        skippedByWindow = 0
        skippedByTimeout = 0
        released = 0
        duplicate = 0
        lateBeyondWindow = 0
    }

    /**
     * Accept one sequenced payload. Returns frames ready for playout in order.
     * Heartbeats (tiny PCM) and empty placeholders both pass through when due.
     */
    fun accept(seq: Long, payload: ByteArray, nowMs: Long = monotonicMs()): List<Pair<Long, ByteArray>> {
        if (seq !in 0..SEQ_MAX) return emptyList()
        if (next == null) next = seq
        val n = next ?: return emptyList()
        if (seq < n) { lateBeyondWindow++; return emptyList() }
        if (held.containsKey(seq) || seq in fillers) { duplicate++; return emptyList() }
        held[seq] = HeldSlot(payload, nowMs)
        highest = maxOf(highest, seq)
        val out = ArrayList<Pair<Long, ByteArray>>()
        drain(out)
        forceWindowSkips(out)
        return out
    }

    fun accept(seq: Int, payload: ByteArray): List<Pair<Int, ByteArray>> =
        accept(seq.toLong(), payload).map { it.first.toInt() to it.second }

    /** Mark an authenticated control/non-audio sequence without sending an empty PCM frame. */
    fun markNonAudio(seq: Long, nowMs: Long = monotonicMs()): List<Pair<Long, ByteArray>> {
        if (seq !in 0..SEQ_MAX) return emptyList()
        if (next == null) next = seq
        val n = next ?: return emptyList()
        if (seq < n) { lateBeyondWindow++; return emptyList() }
        if (held.containsKey(seq) || seq in fillers) { duplicate++; return emptyList() }
        fillers += seq
        highest = maxOf(highest, seq)
        val out = ArrayList<Pair<Long, ByteArray>>()
        drain(out)
        forceWindowSkips(out)
        return out
    }

    fun markNonAudio(seq: Int): List<Pair<Int, ByteArray>> =
        markNonAudio(seq.toLong()).map { it.first.toInt() to it.second }

    /**
     * Hold timer fired for the current hole. Skips only that hole, then drains.
     * Caller should clear its scheduled callback before/after.
     */
    fun nextHoldDeadlineMs(): Long? = held.values.minOfOrNull { it.arrivedAtMs }?.plus(holdMs)

    fun onHoldTimeout(nowMs: Long): List<Pair<Long, ByteArray>> {
        clearHoldTimer()
        val deadline = nextHoldDeadlineMs() ?: return emptyList()
        if (nowMs < deadline) return emptyList()
        val n = next ?: return emptyList()
        val minHeld = held.keys.minOrNull() ?: return emptyList()
        if (minHeld <= n) {
            val out = ArrayList<Pair<Long, ByteArray>>()
            drain(out)
            return out
        }
        val fillersInGap = fillers.count { it in n until minHeld }
        skippedByTimeout += (minHeld - n - fillersInGap).coerceAtLeast(0).toInt()
        fillers.removeAll { it in n until minHeld }
        next = minHeld
        val out = ArrayList<Pair<Long, ByteArray>>()
        drain(out)
        forceWindowSkips(out)
        return out
    }

    fun onHoldTimeout(): List<Pair<Int, ByteArray>> =
        onHoldTimeout(monotonicMs()).map { it.first.toInt() to it.second }

    private fun drain(out: MutableList<Pair<Long, ByteArray>>) {
        while (true) {
            val n = next ?: return
            if (fillers.remove(n)) {
                next = n + 1
                continue
            }
            val slot = held.remove(n) ?: return
            out.add(n to slot.payload)
            released++
            next = n + 1
        }
    }

    private fun forceWindowSkips(out: MutableList<Pair<Long, ByteArray>>) {
        while (true) {
            val n = next ?: return
            if (held.isEmpty() && fillers.isEmpty()) return
            val high = maxOf(highest, held.keys.maxOrNull() ?: -1L, fillers.maxOrNull() ?: -1L)
            val ahead = high - n
            if (ahead < windowN && ahead < maxAhead) return
            val minHeld = minOf(held.keys.minOrNull() ?: Long.MAX_VALUE, fillers.minOrNull() ?: Long.MAX_VALUE)
            if (minHeld == Long.MAX_VALUE) return
            if (minHeld <= n) {
                drain(out)
                continue
            }
            val target = minOf(high - windowN + 1, minHeld)
            if (target <= n) return
            val fillersInRange = fillers.count { it in n until target }
            skippedByWindow += (target - n - fillersInRange).coerceAtLeast(0).toInt()
            fillers.removeAll { it in n until target }
            next = target
            drain(out)
        }
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
}
