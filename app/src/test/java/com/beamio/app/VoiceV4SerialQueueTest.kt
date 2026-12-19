package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VoiceV4SerialQueueTest {
    private fun queue(capacity: Int, overflows: AtomicInteger) =
        VoiceV4SerialQueue(capacity, { overflows.incrementAndGet() }, Executors.newSingleThreadExecutor())

    /** R5c: a blocked decode does not make the caller wait; submit returns at once. */
    @Test fun submitReturnsWhileTheWorkerIsBlocked() {
        val overflows = AtomicInteger()
        val q = queue(8, overflows)
        val release = CountDownLatch(1)
        assertTrue(q.submit { release.await() })
        val returned = CompletableFuture.supplyAsync { q.submit { } }.get(1, TimeUnit.SECONDS)
        assertTrue("a second task is queued without waiting for the blocked one", returned)
        release.countDown()
        q.close { }
    }

    /** R5c: a full queue drops the new task and asks once for a keyframe; dropped tasks never run. */
    @Test fun fullQueueDropsNewTasksAndNotifiesOnce() {
        val overflows = AtomicInteger()
        val q = queue(2, overflows)
        val release = CountDownLatch(1)
        val ran = AtomicInteger()
        assertTrue(q.submit { release.await(); ran.incrementAndGet() })
        assertTrue(q.submit { ran.incrementAndGet() })
        assertFalse(q.submit { ran.incrementAndGet() })
        assertFalse(q.submit { ran.incrementAndGet() })
        assertEquals("one keyframe request for the overflow episode", 1, overflows.get())
        release.countDown()
        val done = CountDownLatch(1)
        q.close { done.countDown() }
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals("the two accepted tasks ran; the dropped two did not", 2, ran.get())
    }

    /** R5c: a tick that is dropped asks for nothing. */
    @Test fun droppedTickAsksForNothing() {
        val overflows = AtomicInteger()
        val q = queue(1, overflows)
        val release = CountDownLatch(1)
        assertTrue(q.submit { release.await() })
        assertFalse(q.submit(dropNotice = false) { })
        assertEquals(0, overflows.get())
        release.countDown()
        q.close { }
    }

    /** R5c: close runs the final task exactly once, after the queued work; nothing is accepted after close. */
    @Test fun closeRunsReleaseExactlyOnceLast() {
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val q = queue(8, AtomicInteger())
        q.submit { order += "a" }
        q.submit { order += "b" }
        q.close { order += "release" }
        q.close { order += "release-again" }
        assertFalse(q.submit { order += "late" })
        val deadline = System.currentTimeMillis() + 2_000L
        while (order.size < 3 && System.currentTimeMillis() < deadline) Thread.sleep(5L)
        assertEquals(listOf("a", "b", "release"), order)
    }

    /** R5c: a failing task does not stop the release. */
    @Test fun failingTaskStillLetsReleaseRun() {
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val q = queue(8, AtomicInteger())
        q.submit { throw IllegalStateException("decode failed") }
        q.close { order += "release" }
        val deadline = System.currentTimeMillis() + 2_000L
        while (order.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5L)
        assertEquals(listOf("release"), order)
    }
}
