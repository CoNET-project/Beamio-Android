package com.beamio.app

import network.conet.chat.BeamioEntryPool
import java.util.concurrent.atomic.AtomicLong

/**
 * Shell-side coalescing of [BeamioEntryPool.warmNow] on the media path. The SDK does not merge or throttle it: each call is
 * `scheduler.execute { tick() }` on its single scheduler thread (checked in 0.2.38 and in 0.2.55, `warmNow` at line 108), so
 * a frame that finds the warm pool empty must not queue one tick per frame. At most one request passes per [MIN_GAP_MS].
 * The shell cannot see whether an SDK tick is still running, so an in-flight check is not possible here; the window alone
 * bounds the queue. This is a trigger limit only, not a protocol timeout.
 */
internal object VoiceEntryWarmGate {
    const val MIN_GAP_MS = 1_000L
    private const val NEVER = Long.MIN_VALUE
    private val lastPassedMs = AtomicLong(NEVER)

    /** Injection points for unit tests: the clock, and where a passed request goes (default: the SDK). */
    @Volatile internal var clock: () -> Long = System::currentTimeMillis
    @Volatile internal var sink: () -> Unit = { BeamioEntryPool.warmNow() }

    /** Passes one warm request to the SDK unless one passed within [MIN_GAP_MS]. Returns true when it passed. */
    fun request(): Boolean {
        while (true) {
            val now = clock()
            val last = lastPassedMs.get()
            if (last != NEVER && now - last < MIN_GAP_MS) return false
            if (lastPassedMs.compareAndSet(last, now)) {
                sink()
                return true
            }
        }
    }
}
