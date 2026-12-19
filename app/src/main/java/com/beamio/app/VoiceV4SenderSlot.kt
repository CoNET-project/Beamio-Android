package com.beamio.app

/**
 * Q1 (align-134 BV01 send): holds one sender, built on demand. [discard] releases it once and clears the slot, so the next
 * [get] builds a new one (a new sender's first frame is a keyframe). A throwing release still clears the slot.
 */
internal class VoiceV4SenderSlot<S : Any>(private val create: () -> S, private val release: (S) -> Unit) {
    private var current: S? = null

    /** The current sender without building one. */
    fun peek(): S? = current

    /** The current sender, built now when there is none. A failing build leaves the slot empty. */
    fun get(): S = current ?: create().also { current = it }

    fun discard() {
        val old = current ?: return
        current = null
        runCatching { release(old) }
    }
}
