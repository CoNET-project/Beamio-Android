package com.beamio.app

/**
 * V8 (iOS 134): media that arrives after a call is owned but before its media object is live. Audio is never kept: late
 * speech would only add delay. Video and control packets are kept in arrival order, up to [max]; when the buffer is full
 * the earliest packets (the first keyframe) stay and later ones are dropped, and [open] reports the overflow so the caller
 * can ask the peer for a keyframe.
 *
 * R5: the lock covers only the bookkeeping. Once the call is live, [offer] delivers outside the lock, so a slow decode
 * never holds up another packet. While the kept packets drain, new packets for the same call queue behind them, so the
 * order is kept. [close] clears only the state of its own call; a late close of an earlier call cannot close a newer one.
 */
internal class VoiceV4EarlyMedia<C : Any>(private val max: Int = 256) {
    class Packet(val kind: Int, val payload: ByteArray, val seq: Long, val captureMs: Long)

    private val lock = Any()
    private var owner: C? = null
    private var live = false
    private var draining = false
    private var endedCall: C? = null
    private val kept = ArrayList<Packet>()
    private var overflowed = false

    /** Delivers at once when [call] is live; otherwise keeps a video or control packet. Returns true when delivered. */
    fun offer(call: C, packet: Packet, deliver: (Packet) -> Unit): Boolean {
        synchronized(lock) {
            if (!(live && owner == call && !draining)) {
                if (packet.kind == 0 || call == endedCall) return false
                if (owner != call) {
                    kept.clear()
                    overflowed = false
                    owner = call
                    live = false
                    draining = false
                }
                if (kept.size < max) kept.add(packet) else overflowed = true
                return false
            }
        }
        deliver(packet)
        return true
    }

    /**
     * Goes live for [call]: delivers the kept packets in arrival order, outside the lock, then switches to direct delivery.
     * Returns true when the buffer overflowed before the call went live.
     */
    fun open(call: C, deliver: (Packet) -> Unit): Boolean {
        synchronized(lock) {
            if (owner != call) {
                kept.clear()
                overflowed = false
                owner = call
            }
            live = false
            draining = true
        }
        while (true) {
            var next: Packet? = null
            synchronized(lock) {
                if (owner != call) {
                    draining = false
                    return false
                }
                if (kept.isEmpty()) {
                    live = true
                    draining = false
                    val overflow = overflowed
                    overflowed = false
                    return overflow
                }
                next = kept.removeAt(0)
            }
            deliver(next!!)
        }
    }

    /** The call ended: its kept packets are dropped and no packet of this call is kept again. Other calls are untouched. */
    fun close(call: C) = synchronized(lock) {
        endedCall = call
        if (owner == call) {
            owner = null
            live = false
            draining = false
            kept.clear()
            overflowed = false
        }
    }
}
