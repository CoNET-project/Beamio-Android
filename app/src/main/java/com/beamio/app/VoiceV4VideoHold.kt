package com.beamio.app

/**
 * P5 / R2 (align-134): the four-slot reservation of one BV01 frame.
 *
 * [reserve] takes [total] slots before encoding. One encode may hand over several units (an encoder can release an earlier
 * picture together with the current one); each unit keeps one slot per packet as long as the units together stay within the
 * reservation, and those slots return when the packets are sent. A unit with no packets, a unit beyond the slots still held, or
 * a unit the queue refuses is dropped and asks for a keyframe. [finish] returns every slot still held and tells the caller
 * whether to ask for a keyframe. Used by one thread.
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

    /** One encoder unit. [queue] takes the packets and their slots; when it returns false the slots stay held until [finish]. */
    fun unit(packets: List<ByteArray>, queue: (List<ByteArray>) -> Boolean) {
        val n = packets.size
        if (n !in 1..held) {
            dropPending = true
            return
        }
        // The slots leave the reservation before the hand-over: the sending side may return them at once.
        held -= n
        if (!queue(packets)) {
            held += n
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
