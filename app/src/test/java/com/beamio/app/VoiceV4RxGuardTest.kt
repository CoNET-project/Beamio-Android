package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** P3: after close, queued BV01 work decodes nothing and delivers no picture; release still runs exactly once. */
class VoiceV4RxGuardTest {
    @Test fun queuedPacketsAfterCloseDeliverNothing() {
        val delivered = CopyOnWriteArrayList<Int>()
        val guard = VoiceV4RxGuard<Int> { delivered += it }
        val queue = VoiceV4SerialQueue(capacity = 16, onOverflow = {}, executor = Executors.newSingleThreadExecutor())
        val hold = CountDownLatch(1)
        queue.submit { hold.await() }
        for (i in 1..5) queue.submit { guard.run { guard.picture(i) } }
        guard.close()
        hold.countDown()
        val released = AtomicInteger()
        val done = CountDownLatch(1)
        queue.close { released.incrementAndGet(); done.countDown() }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(emptyList<Int>(), delivered)
        assertEquals("release runs exactly once", 1, released.get())
    }

    @Test fun pictureBeforeCloseIsDelivered() {
        val delivered = CopyOnWriteArrayList<Int>()
        val guard = VoiceV4RxGuard<Int> { delivered += it }
        guard.picture(7)
        assertEquals(listOf(7), delivered)
    }

    @Test fun closedGuardRunsNoAction() {
        val guard = VoiceV4RxGuard<Int> { }
        guard.close()
        var ran = false
        guard.run { ran = true }
        assertFalse(ran)
        assertTrue(guard.isClosed())
    }
}
