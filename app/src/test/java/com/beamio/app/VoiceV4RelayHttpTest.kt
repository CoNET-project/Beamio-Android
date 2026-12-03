package com.beamio.app

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class VoiceV4RelayHttpTest {
    @Test fun loopbackSseNeedsExplicitReadyAndStopsDeliveringAfterCancel() {
        val sid = "1".repeat(32)
        val sentReady = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/post") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                fun ready() = "data: {\"ok\":true,\"type\":\"voice_ready\",\"listen\":3,\"v\":2,\"sessionId\":\"$sid\"}\n\n"
                output.write(ready().toByteArray())
                output.flush()
                sentReady.countDown()
                release.await(5, TimeUnit.SECONDS)
                runCatching { output.write(ready().toByteArray()); output.flush() }
            }
        }
        server.start()
        val handle = VoiceV4RelayHttp.ListenHandle()
        val events = AtomicInteger()
        val finished = AtomicBoolean(false)
        val thread = Thread {
            VoiceV4RelayHttp.listen("127.0.0.1", "test-armor", sid, { true },
                { events.incrementAndGet() }, handle, { "http://127.0.0.1:${server.address.port}/post" })
            finished.set(true)
        }
        try {
            thread.start()
            assertTrue(sentReady.await(5, TimeUnit.SECONDS))
            for (i in 0 until 100) {
                if (events.get() == 1) break
                Thread.sleep(10)
            }
            assertEquals(1, events.get())
            handle.cancel()
            release.countDown()
            thread.join(3_000)
            assertEquals(1, events.get())
            assertTrue(finished.get())
        } finally {
            handle.cancel()
            release.countDown()
            server.stop(0)
        }
    }

    @Test fun cancelledHandleNeverOpensLoopbackTransport() {
        val handle = VoiceV4RelayHttp.ListenHandle()
        handle.cancel()
        var resolved = false
        assertFalse(VoiceV4RelayHttp.listen("127.0.0.1", "test-armor", "1".repeat(32),
            { true }, {}, handle, { resolved = true; null }))
        assertFalse(resolved)
    }
}
