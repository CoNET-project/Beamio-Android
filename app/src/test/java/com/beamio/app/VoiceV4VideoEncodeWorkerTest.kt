package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

/** Runs submitted tasks only when the test calls [runAll], on the test thread: no worker threads, no sleeps. */
private class EncodeWorkerTestExecutor : AbstractExecutorService() {
    private val tasks = ArrayDeque<Runnable>()
    private var stopped = false

    override fun execute(command: Runnable) {
        tasks.addLast(command)
    }

    fun runAll() {
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
    }

    override fun shutdown() {
        stopped = true
    }

    override fun shutdownNow(): MutableList<Runnable> {
        stopped = true
        return mutableListOf()
    }

    override fun isShutdown(): Boolean = stopped
    override fun isTerminated(): Boolean = stopped && tasks.isEmpty()
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
}

private class FakeSender(val id: Int) {
    var keyframeRequests = 0
}

private class WorkerHarness(val executor: EncodeWorkerTestExecutor) {
    val created = mutableListOf<FakeSender>()
    val released = mutableListOf<FakeSender>()
    var reserveOk = true
    var reserveCalls = 0
    var finishLost = false
    var finishCalls = 0
    var keyframeAccepted = true
    var failNext = false
    var failures = 0
    var encodes = 0

    val worker: VoiceV4VideoEncodeWorker<FakeSender> = VoiceV4VideoEncodeWorker(
        create = { FakeSender(created.size + 1).also { created += it } },
        release = { released += it },
        requestKeyframe = { sender ->
            sender.keyframeRequests++
            keyframeAccepted
        },
        reserve = {
            reserveCalls++
            reserveOk
        },
        finish = {
            finishCalls++
            finishLost
        },
        onFailure = { failures++ },
        executor = executor,
    )

    fun submitFrame(): Boolean = worker.submit { _ ->
        if (failNext) {
            failNext = false
            throw IllegalStateException("encode refused")
        }
        encodes++
    }
}

/** Encode worker: one waiting frame at most, keyframe requests, lost-frame flag, failure rebuild and close behaviour. */
class VoiceV4VideoEncodeWorkerTest {
    @Test fun waitingFrameLimitIsOneBehindTheRunningFrame() {
        val ex = EncodeWorkerTestExecutor()
        val h = WorkerHarness(ex)
        assertTrue(h.submitFrame())
        assertTrue(h.submitFrame())
        assertFalse(h.submitFrame())
        ex.runAll()
        assertEquals(2, h.encodes)
    }

    @Test fun freshSenderSkipsTheKeyframeRequestAndConsumesThePeerAsk() {
        val ex = EncodeWorkerTestExecutor()
        val h = WorkerHarness(ex)
        h.worker.peerKeyframe()
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(0, h.created.single().keyframeRequests)
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(0, h.created.single().keyframeRequests)
    }

    @Test fun peerRequestIsTriedOnceWhenTheSenderExists() {
        val ex = EncodeWorkerTestExecutor()
        val h = WorkerHarness(ex)
        assertTrue(h.submitFrame())
        ex.runAll()
        h.worker.peerKeyframe()
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(1, h.created.single().keyframeRequests)
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(1, h.created.single().keyframeRequests)
    }

    @Test fun lostFlagSurvivesRateLimitedKeyframesAndIsClearedOnceAccepted() {
        val ex = EncodeWorkerTestExecutor()
        val h = WorkerHarness(ex)
        h.finishLost = true
        assertTrue(h.submitFrame())
        ex.runAll()
        h.finishLost = false
        h.keyframeAccepted = false
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(1, h.created.single().keyframeRequests)
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals("rate-limited request keeps the flag", 2, h.created.single().keyframeRequests)
        h.keyframeAccepted = true
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(3, h.created.single().keyframeRequests)
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals("accepted request clears the flag", 3, h.created.single().keyframeRequests)
    }

    @Test fun failedEncodeReleasesTheSenderAndTheNextFrameBuildsAnother() {
        val ex = EncodeWorkerTestExecutor()
        val h = WorkerHarness(ex)
        h.failNext = true
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(1, h.failures)
        assertEquals(1, h.released.size)
        assertEquals(1, h.created.size)
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(2, h.created.size)
        assertEquals(1, h.encodes)
    }

    @Test fun refusedSlotReservationSkipsTheFrameBeforeAnySenderIsBuilt() {
        val ex = EncodeWorkerTestExecutor()
        val h = WorkerHarness(ex)
        h.reserveOk = false
        assertTrue(h.submitFrame())
        ex.runAll()
        assertEquals(1, h.reserveCalls)
        assertEquals(0, h.encodes)
        assertEquals(0, h.created.size)
        assertEquals("finish is not reached when reservation is refused", 0, h.finishCalls)
    }

    @Test fun closeReturnsAtOnceRunsNothingOnTheCallerAndReleasesTheSenderOnce() {
        val ex = EncodeWorkerTestExecutor()
        val h = WorkerHarness(ex)
        assertTrue(h.submitFrame())
        ex.runAll()
        assertTrue(h.submitFrame())
        h.worker.close()
        assertEquals("close must not release on the caller", 0, h.released.size)
        assertFalse(h.submitFrame())
        ex.runAll()
        assertEquals("the waiting frame is skipped after close", 1, h.encodes)
        assertEquals(1, h.released.size)
        h.worker.close()
        ex.runAll()
        assertEquals("second close does not release again", 1, h.released.size)
    }

    @Test fun encodeMayCloseItsOwnWorkerWithoutDeadlock() {
        val ex = EncodeWorkerTestExecutor()
        val h = WorkerHarness(ex)
        var inside = 0
        assertTrue(h.worker.submit {
            h.worker.close()
            inside++
        })
        ex.runAll()
        assertEquals(1, inside)
        assertEquals(1, h.released.size)
        assertFalse(h.submitFrame())
    }
}
