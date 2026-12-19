package com.beamio.app

import java.util.concurrent.atomic.AtomicBoolean

/**
 * P3 (align-134 receive): once [close] has run, queued BV01 work does nothing and no picture is delivered. Work that was
 * already running finishes, and the release that the serial queue runs last is not affected.
 */
internal class VoiceV4RxGuard<T>(private val deliver: (T) -> Unit) {
    private val closed = AtomicBoolean(false)

    fun close() {
        closed.set(true)
    }

    fun isClosed(): Boolean = closed.get()

    /** A queued task: runs only while the guard is open. */
    fun run(action: () -> Unit) {
        if (!closed.get()) action()
    }

    /** A decoded picture: delivered only while the guard is open. */
    fun picture(value: T) {
        if (!closed.get()) deliver(value)
    }
}
