package com.beamio.app

/** 64 positions with a nonmutating check, so bad signed control never consumes a header seq. */
internal class VoiceV4ReceiveWindow {
    private var highest = -1L
    private val seen = HashSet<Long>()

    @Synchronized fun mayAdmit(seq: Long): Boolean =
        seq in 0L..0xffff_fffeL && seq !in seen && (highest < 64L || seq > highest - 64L)

    @Synchronized fun admit(seq: Long): Boolean {
        if (!mayAdmit(seq)) return false
        seen.add(seq)
        if (seq > highest) {
            highest = seq
            seen.removeIf { it <= highest - 64L }
        }
        return true
    }
}
