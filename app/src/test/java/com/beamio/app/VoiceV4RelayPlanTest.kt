package com.beamio.app

import com.sun.net.httpserver.HttpServer
import network.conet.chat.EntryFailureKind
import network.conet.chat.EntryOutcomeReport
import network.conet.chat.EntryPostTarget
import network.conet.chat.EntryTransport
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * On the shell side: which failure lets the same node's next address be tried, and which stops the walk.
 * Loopback fakes only; the port is 1 for the refused address, which nothing listens on.
 */
class VoiceV4RelayPlanTest {
    private val reports = CopyOnWriteArrayList<EntryOutcomeReport>()
    private val servers = mutableListOf<HttpServer>()

    @Before fun capture() {
        reports.clear()
        VoiceV4RelayHttp.outcomeSink = { reports.add(it) }
    }

    @After fun restore() {
        RelayHttpTestSeams.reset()
        servers.forEach { it.stop(0) }
        servers.clear()
    }

    /** A loopback node: counts requests, optionally answers late (so the read times out after the body left). */
    private fun node(status: Int, contentType: String, body: String, hits: AtomicInteger, delayMs: Long = 0L): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/post") { request ->
            hits.incrementAndGet()
            request.requestBody.use { it.readBytes() }
            if (delayMs > 0) Thread.sleep(delayMs)
            val bytes = body.toByteArray(Charsets.UTF_8)
            request.responseHeaders.add("Content-Type", contentType)
            request.sendResponseHeaders(status, bytes.size.toLong())
            request.responseBody.use { it.write(bytes) }
        }
        server.start()
        servers += server
        return server
    }

    private fun address(server: HttpServer, transport: EntryTransport) =
        EntryPostTarget(URL("http://127.0.0.1:${server.address.port}/post"), transport)

    private val refused = EntryPostTarget(URL("http://127.0.0.1:1/post"), EntryTransport.HTTP_IP)
    private val plain: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }

    @Test fun notSentMovesToTheSameNodesNextAddressOnce() {
        val hits = AtomicInteger()
        val next = node(200, "application/json", "{\"ok\":true}", hits)
        RelayHttpTestSeams.plan(refused, address(next, EntryTransport.HTTPS_DOMAIN))

        VoiceV4RelayHttp.postDetailed("ALPHA", "test-armor", plain)

        assertEquals(1, hits.get())
        assertEquals(listOf(EntryFailureKind.NOT_SENT, null), reports.map { it.failureKind })
        assertEquals(listOf(false, true), reports.map { it.ok })
    }

    @Test fun htmlAnswerOnThePlainAddressIsInterceptedAndMovesOn() {
        val plainHits = AtomicInteger()
        val httpsHits = AtomicInteger()
        val intercepted = node(200, "text/html", "<html>portal</html>", plainHits)
        val next = node(200, "application/json", "{\"ok\":true}", httpsHits)
        RelayHttpTestSeams.plan(address(intercepted, EntryTransport.HTTP_IP), address(next, EntryTransport.HTTPS_DOMAIN))

        VoiceV4RelayHttp.postDetailed("ALPHA", "test-armor", plain)

        assertEquals(1, plainHits.get())
        assertEquals(1, httpsHits.get())
        assertEquals(listOf(EntryFailureKind.INTERCEPTED, null), reports.map { it.failureKind })
    }

    @Test fun aNodeJsonAnswerIsNeverAFallbackReason() {
        val first = AtomicInteger()
        val second = AtomicInteger()
        val answered = node(500, "application/json", "{\"ok\":false}", first)
        val other = node(200, "application/json", "{\"ok\":true}", second)
        RelayHttpTestSeams.plan(address(answered, EntryTransport.HTTP_IP), address(other, EntryTransport.HTTPS_DOMAIN))

        VoiceV4RelayHttp.postDetailed("ALPHA", "test-armor", plain)

        assertEquals(1, first.get())
        assertEquals(0, second.get())
        assertEquals(listOf(EntryFailureKind.BUSINESS_ERROR), reports.map { it.failureKind })
    }

    @Test fun uncertainSendIsNeverResentWhenTheCallerForbidsIt() {
        val slowHits = AtomicInteger()
        val fastHits = AtomicInteger()
        // The body left, the answer came after the read timeout: the node may have the message.
        val slow = node(200, "application/json", "{\"ok\":true}", slowHits, delayMs = 1_500L)
        val fast = node(200, "application/json", "{\"ok\":true}", fastHits)
        RelayHttpTestSeams.plan(address(slow, EntryTransport.HTTPS_DOMAIN), address(fast, EntryTransport.HTTPS_DOMAIN))

        VoiceV4RelayHttp.postDetailed("ALPHA", "test-armor", plain, readTimeoutMs = 300, uncertainResend = false)

        assertEquals(1, slowHits.get())
        assertEquals(0, fastHits.get())
        assertEquals(listOf(EntryFailureKind.UNCERTAIN), reports.map { it.failureKind })
    }

    @Test fun plainAddressConnectTimeoutIsCappedAtTwoSeconds() {
        val plainHits = AtomicInteger()
        val plainNode = node(200, "application/json", "{\"ok\":true}", plainHits)
        var plainConn: HttpURLConnection? = null
        RelayHttpTestSeams.plan(address(plainNode, EntryTransport.HTTP_IP))
        VoiceV4RelayHttp.postDetailed("ALPHA", "test-armor", { url ->
            (url.openConnection() as HttpURLConnection).also { plainConn = it }
        }, connectTimeoutMs = 6_000)
        assertEquals(2_000, plainConn!!.connectTimeout)

        val httpsHits = AtomicInteger()
        val httpsNode = node(200, "application/json", "{\"ok\":true}", httpsHits)
        var httpsConn: HttpURLConnection? = null
        RelayHttpTestSeams.plan(address(httpsNode, EntryTransport.HTTPS_DOMAIN))
        VoiceV4RelayHttp.postDetailed("ALPHA", "test-armor", { url ->
            (url.openConnection() as HttpURLConnection).also { httpsConn = it }
        }, connectTimeoutMs = 6_000)
        assertEquals(6_000, httpsConn!!.connectTimeout)
    }

    @Test fun mediaFrameTriesOneAddressOnly() {
        val hits = AtomicInteger()
        val next = node(200, "application/json", "{\"ok\":true}", hits)
        RelayHttpTestSeams.plan(refused, address(next, EntryTransport.HTTPS_DOMAIN))

        VoiceV4RelayHttp.postDetailed("ALPHA", "test-armor", plain, singleAttempt = true)

        assertEquals(0, hits.get())
        assertEquals(listOf(EntryFailureKind.NOT_SENT), reports.map { it.failureKind })
    }
}
