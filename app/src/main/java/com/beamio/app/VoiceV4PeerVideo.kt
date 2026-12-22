package com.beamio.app

/**
 * H44: the peer's camera as this side of one V4 call sees it. One instance per media object, so nothing carries into the
 * next call. Controls and pictures pass through one lock and [onPicture] only posts, so a "camera off" clears the screen
 * and no late packet, queued decode or decoder output can be posted behind that clear.
 */
internal class VoiceV4PeerVideo<P : Any>(
    private val onState: (on: Boolean) -> Unit,
    /** A picture to show, or null to take the peer picture down. */
    private val onPicture: (P?) -> Unit,
) {
    private val lock = Any()
    private val gate = BeamioPeerVideoGate()
    private var closed = false

    /**
     * One enable/disable control, already checked against this call, with the peer's send time [at]. Returns true when it
     * turned the camera off, so the caller can also reset its decoder.
     */
    fun control(enable: Boolean, at: Long): Boolean = synchronized(lock) {
        if (closed) return false
        // A repeated "off" after a later frame already showed the camera on again (the "on" control was lost) is old.
        if (!enable && at > 0L && at <= gate.offAt && !gate.off) return false
        if (!gate.apply(enable = enable, timestamp = at)) return false
        onState(!gate.off)
        if (gate.off) onPicture(null)
        gate.off
    }

    /** A video packet sent at [frameMs] arrived. False: it is from before the last "off" and is dropped before decoding. */
    fun admit(frameMs: Long): Boolean = synchronized(lock) { !closed && gate.accept(frameMs) }

    /** True while a packet admitted earlier is still wanted: asked again when queued decode work runs. */
    fun wanted(frameMs: Long): Boolean = synchronized(lock) { !closed && !gate.isStale(frameMs) }

    /** A decoded picture. [frameMs] is the send time of its packet, or 0 when the decoder does not carry it. */
    fun show(picture: P, frameMs: Long = 0L): Boolean = synchronized(lock) {
        if (closed || gate.off || (frameMs > 0L && gate.isStale(frameMs))) return false
        onPicture(picture)
        true
    }

    fun close() = synchronized(lock) { closed = true }
}
