package com.beamio.app

import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The BV01 encode worker. One sender [S] is built, used, asked for keyframes and released on [executor]'s single thread and
 * nowhere else, so no lock guards it and no audio path can wait for an encode.
 *
 * At most one frame waits while another is being encoded; a further frame is dropped before it is encoded, so the stream keeps
 * its reference. Keyframe wishes arrive from any thread as flags and are applied just before the next frame: a peer's
 * request is tried once (the sender limits it to one per second), a lost frame stays noted until the sender takes the request.
 * A newly built sender starts with a keyframe, which answers both.
 */
internal class VoiceV4VideoEncodeWorker<S : Any>(
    create: () -> S,
    release: (S) -> Unit,
    /** Returns true when the sender scheduled a keyframe, false when it is rate-limited. */
    private val requestKeyframe: (S) -> Boolean,
    /** Takes the frame's packet slots; false skips the frame before encoding. */
    private val reserve: () -> Boolean,
    /** Gives back the slots the frame did not use; true when the encoded frame was lost. */
    private val finish: () -> Boolean,
    private val onFailure: () -> Unit,
    executor: ExecutorService,
) {
    private val slot = VoiceV4SenderSlot(create, release)
    /** Capacity counts the running frame: one encoding, one waiting. */
    private val queue = VoiceV4SerialQueue(capacity = 2, onOverflow = {}, executor = executor)
    private val peerAsked = AtomicBoolean(false)
    private val frameLost = AtomicBoolean(false)
    @Volatile private var closed = false

    /** Queues one frame and returns at once. False when it was dropped (one already waits, or closed). */
    fun submit(encode: (S) -> Unit): Boolean = queue.submit(dropNotice = false) { run(encode) }

    /** The peer asked for a keyframe. */
    fun peerKeyframe() = peerAsked.set(true)

    /** An encoded frame did not go out: the peer lost a reference, so a keyframe must follow. */
    fun noteLost() = frameLost.set(true)

    /** Stops encoding without waiting. A waiting frame is skipped; the sender is released once, on the worker. */
    fun close() {
        closed = true
        queue.close { slot.discard() }
    }

    private fun run(encode: (S) -> Unit) {
        if (closed || !reserve()) return
        var encoded = false
        try {
            val fresh = slot.peek() == null
            val sender = slot.get()
            val asked = peerAsked.getAndSet(false)
            val lost = frameLost.getAndSet(false)
            if (!fresh && (asked || lost) && !requestKeyframe(sender) && lost) frameLost.set(true)
            encode(sender)
            encoded = true
        } catch (_: Exception) {
            onFailure()
        } finally {
            // Unused slots go back first. A failed encode then drops the sender; the next frame builds a new one.
            val lost = finish()
            if (!encoded) slot.discard()
            else if (lost) frameLost.set(true)
        }
    }
}
