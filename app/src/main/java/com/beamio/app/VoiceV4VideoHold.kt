package com.beamio.app

/**
 * P5 / R2 (align-134): the four-slot reservation of one BV01 frame.
 *
 * [reserve] takes [total] slots before encoding. Each encoder unit then gives back the slots its packets do not need
 * (total minus packet count) and keeps one per packet; the kept slots return when the packets are sent. Only the first unit
 * after [reserve] has slots. A later unit, a unit with no packets or more than [total], or a unit the queue refuses is
 * dropped and asks for a keyframe. [finish] returns every slot still held and tells the caller whether to ask for a keyframe.
 */
internal class VoiceV4VideoHold(private val slots: VoiceV4SlotLedger, private val total: Int = 4) {
    private var held = 0
    private var dropPending = false

    /** False when the slots are not free: the frame is then skipped before encoding. */
    fun reserve(): Boolean {
        if (!slots.take(total)) return false
        held = total
        dropPending = false
        return true
    }

    /** One encoder unit. [queue] takes the packets; it returns false when it cannot, and the packets' slots go back. */
    fun unit(packets: List<ByteArray>, queue: (List<ByteArray>) -> Boolean) {
        if (held == 0) {
            dropPending = true
            return
        }
        val n = packets.size
        if (n !in 1..total) {
            dropPending = true
            return
        }
        slots.give(total - n)
        held = 0
        if (!queue(packets)) {
            slots.give(n)
            dropPending = true
        }
    }

    /** Ends the frame: slots still held go back. Returns true when a keyframe must be requested. */
    fun finish(): Boolean {
        if (held > 0) {
            slots.give(held)
            held = 0
        }
        val drop = dropPending
        dropPending = false
        return drop
    }
}
