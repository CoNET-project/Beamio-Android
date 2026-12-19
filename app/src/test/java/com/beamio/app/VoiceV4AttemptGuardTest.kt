package com.beamio.app

import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * R9 with a real HTTP service on 127.0.0.1 only: one attempt total of 1000 ms, connect and read alike.
 */
class VoiceV4AttemptGuardTest {
    private lateinit var server: HttpServer
    private val delaysMs = ConcurrentLinkedQueue<Long>()

    @Before
    fun start() {
        RelayHttpTestSeams.httpsOnly()
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { exchange ->
            Thread.sleep(delaysMs.poll() ?: 0L)
            val body = "{\"ok\":true}".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @After
    fun stop() {
        RelayHttpTestSeams.reset()
        server.stop(0)
    }

    private fun post(totalMs: Long): Pair<VoiceMediaPostResult, Long> {
        val port = server.address.port
        val connect: (URL) -> HttpURLConnection = {
            URL("http://127.0.0.1:$port/post").openConnection() as HttpURLConnection
        }
        val started = System.nanoTime()
        val result = VoiceV4RelayHttp.postDetailed(
            "node-a", "armored", connect,
            connectTimeoutMs = totalMs.toInt(), readTimeoutMs = totalMs.toInt(), totalMs = totalMs,
        )
        return result to (System.nanoTime() - started) / 1_000_000L
    }

    /** A response at 700 ms is inside the one-second attempt total: success. */
    @Test fun responseWithinTheTotalSucceeds() {
        delaysMs.add(700L)
        val (result, elapsed) = post(1_000L)
        assertTrue("a 700 ms answer inside a 1000 ms attempt must succeed", result.ok)
        assertTrue("took $elapsed ms", elapsed < 1_000L)
    }

    /** A response at 1300 ms fails at the one-second total, not at the 1.3 s answer. */
    @Test fun responseBeyondTheTotalFailsAtTheTotal() {
        delaysMs.add(1_300L)
        val (result, elapsed) = post(1_000L)
        assertFalse("an answer after the attempt total must not succeed", result.ok)
        assertTrue("the attempt must end near 1000 ms, took $elapsed ms", elapsed in 900L..1_250L)
    }

    /** After a success the guard is finished: a later attempt to the same service is not cut by the earlier timer. */
    @Test fun successDoesNotCutALaterAttempt() {
        delaysMs.add(0L)
        assertTrue(post(1_000L).first.ok)
        Thread.sleep(1_200L)
        delaysMs.add(0L)
        val (second, _) = post(1_000L)
        assertEquals("a later attempt must complete normally", true, second.ok)
    }
}
