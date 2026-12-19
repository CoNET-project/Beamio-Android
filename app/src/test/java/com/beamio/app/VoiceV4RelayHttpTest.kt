package com.beamio.app

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class VoiceV4RelayHttpTest {
    @Before fun httpsAddressesOnly() = RelayHttpTestSeams.httpsOnly()
    @After fun restoreSeams() = RelayHttpTestSeams.reset()

    @Test fun p52_postDetailedAppliesGivenTimeouts() {
        val shortTimeouts = CapturingHttpConnection()
        val shortResult = VoiceV4RelayHttp.postDetailed(
            "isolated-entry", "test-armor", { shortTimeouts }, 800, 1_200,
        )
        assertTrue(shortResult.ok)
        assertEquals(800, shortTimeouts.connectTimeout)
        assertEquals(1_200, shortTimeouts.readTimeout)

        val defaultTimeouts = CapturingHttpConnection()
        val defaultResult = VoiceV4RelayHttp.postDetailed("isolated-entry", "test-armor", { defaultTimeouts })
        assertTrue(defaultResult.ok)
        assertEquals(6_000, defaultTimeouts.connectTimeout)
        assertEquals(6_000, defaultTimeouts.readTimeout)
    }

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
            VoiceV4RelayHttp.listen("isolated-entry", "test-armor", sid, { true },
                { events.incrementAndGet() }, handle, { connectLoopback(it, server) })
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
        assertFalse(VoiceV4RelayHttp.listen("isolated-entry", "test-armor", "1".repeat(32),
            { true }, {}, handle, { resolved = true; error("Cancelled listen opened") }))
        assertFalse(resolved)
    }

    @Test fun deniesMalformedOriginsForPostSseAndColdFetchBeforeConnection() {
        val sid = "1".repeat(32)
        val wake = VoiceV4OfferFetch.Wake("2".repeat(32), sid, System.currentTimeMillis() + 15_000,
            "0x" + "11".repeat(20))
        val connect: (URL) -> HttpURLConnection = { throw AssertionError("Invalid origin opened a connection") }
        val keys = testKeys()
        for (raw in listOf("outside.example/collect?", "entry@outside.example", "entry.conet.network:443",
            "entry.conet.network.outside.example", "ｅntry", "xn--bcher-kva", "127.0.0.1")) {
            assertEquals(raw, VoiceV4RelayReply.Unknown, VoiceV4RelayHttp.post(raw, "test", connect))
            assertFalse(raw, VoiceV4RelayHttp.listen(raw, "test", sid, { true }, {}, connect = connect))
            assertNull(raw, VoiceV4RelayHttp.postJson(raw, "test", connect))
            assertNull(raw, VoiceV4OfferFetch.fetch(wake, raw, keys.getJSONObject(0).getString("publicKey"),
                keys.getJSONObject(1).getString("publicKey"), connect) { _, _ ->
                error("Rejected destination still decrypted")
            })
        }
    }

    @Test fun postSseAndColdFetchRejectSameAndCrossOriginRedirects() {
        val sid = "1".repeat(32)
        val outside = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val entry = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val targetHits = AtomicInteger()
        val entryHits = AtomicInteger()
        val cases = listOf("/collect", "http://127.0.0.1:${outside.address.port}/collect")
        for (server in listOf(outside, entry)) {
            server.createContext("/collect") { request ->
                targetHits.incrementAndGet()
                request.sendResponseHeaders(200, -1)
                request.close()
            }
        }
        try {
            val location = java.util.concurrent.atomic.AtomicReference(cases.first())
            entry.createContext("/post") { request ->
                request.requestBody.use { it.readBytes() }
                entryHits.incrementAndGet()
                request.responseHeaders.add("Location", location.get())
                request.sendResponseHeaders(307, -1)
                request.close()
            }
            outside.start()
            entry.start()
            val connect: (URL) -> HttpURLConnection = { connectLoopback(it, entry) }
            val keys = testKeys()
            val wake = VoiceV4OfferFetch.Wake("2".repeat(32), sid, System.currentTimeMillis() + 30_000,
                "0x" + "11".repeat(20))
            for (redirect in cases) {
                location.set(redirect)
                val domain = "Isolated-Entry.CoNET.Network"
                assertEquals(VoiceV4RelayReply.Unknown, VoiceV4RelayHttp.post(domain, "test", connect))
                assertFalse(VoiceV4RelayHttp.listen(domain, "test", sid, { true },
                    { error("Redirect opened an SSE stream") }, connect = connect))
                assertNull(VoiceV4OfferFetch.fetch(wake, domain, keys.getJSONObject(0).getString("publicKey"),
                    keys.getJSONObject(1).getString("publicKey"), connect) { _, _ -> error("Redirect decrypted") })
            }
            assertEquals(6, entryHits.get())
            assertEquals(0, targetHits.get())
        } finally {
            outside.stop(0)
            entry.stop(0)
        }
    }

    private fun connectLoopback(approved: URL, server: HttpServer): HttpURLConnection {
        assertEquals("https://isolated-entry.conet.network/post", approved.toExternalForm())
        return URI.create("http://127.0.0.1:${server.address.port}/post").toURL().openConnection() as HttpURLConnection
    }

    private fun testKeys() =
        JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/fixtures/test-only-pgp.json"))
            .readText()).getJSONArray("keys")

    private class CapturingHttpConnection : HttpURLConnection(URL("https://isolated-entry.conet.network/post")) {
        private val requestBody = ByteArrayOutputStream()

        override fun disconnect() = Unit
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
        override fun getOutputStream(): OutputStream = requestBody
        override fun getInputStream(): InputStream = ByteArrayInputStream("{\"ok\":true}".toByteArray())
        override fun getResponseCode(): Int = 200
    }
}
