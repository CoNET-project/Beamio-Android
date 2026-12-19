package com.beamio.app

import com.sun.net.httpserver.HttpServer
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.json.JSONObject

/**
 * Hangup delivery: the snapshot under the call lock probes nothing; the sender, run later on the terminal
 * worker, takes a warm entry or probes once, and still delivers after the port is closed. Loopback fake only.
 */
class VoiceV4HangupDeliveryTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()

    @Before fun start() {
        RelayHttpTestSeams.httpsOnly()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/post") { request ->
            hits.incrementAndGet()
            request.requestBody.use { it.readBytes() }
            val bytes = "{\"ok\":true}".toByteArray(Charsets.UTF_8)
            request.responseHeaders.add("Content-Type", "application/json")
            request.sendResponseHeaders(200, bytes.size.toLong())
            request.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After fun stop() {
        RelayHttpTestSeams.reset()
        server.stop(0)
    }

    /** A cold pool (no warm entry); [probe] answers with one entry, counting probes and snapshots. */
    private class HangupRouting(private val port: Int) : VoiceV4HttpPort.Routing {
        val probes = AtomicInteger()
        val snapshots = AtomicInteger()
        private val relayA = BeamioVoiceV3.Relay("RELAY-A", "10.0.0.7", "armor-relay-a")
        private val entryB = BeamioVoiceV3.Relay("ENTRY-B", "10.0.0.9", "armor-entry-b")

        override fun candidates(): List<BeamioVoiceV3.Relay> = listOf(relayA)
        override fun entry(relay: BeamioVoiceV3.Relay): BeamioVoiceV3.Relay? {
            probes.incrementAndGet()
            return entryB
        }
        override fun entryPick(relay: BeamioVoiceV3.Relay): VoiceV4HttpPort.Routing.EntryPick {
            snapshots.incrementAndGet()
            return object : VoiceV4HttpPort.Routing.EntryPick {
                override fun warm(): BeamioVoiceV3.Relay? = null
                override fun probe(): BeamioVoiceV3.Relay? = entry(relay)
            }
        }
        override fun tempSig(sid: String, text: String) = "sig"
        override fun forget(sid: String) = Unit
        override fun listenCommand(channel: JSONObject, pay: JSONObject, payer: String, relayDomain: String,
                                   timestampSec: Long): JSONObject =
            JSONObject().put("command", "voice_listen")
        override fun sealCommand(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, json: String): String = json
        override fun sealLiteral(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, literal: ByteArray): String =
            "armor-sealed"
        override fun connect(approved: URL): HttpURLConnection =
            URI.create("http://127.0.0.1:$port/post").toURL().openConnection() as HttpURLConnection
    }

    private fun port(routing: VoiceV4HttpPort.Routing) = VoiceV4HttpPort(
        "0x" + "c".repeat(40), routing, { _, _ -> }, {}, {}, backoffMs = 5L,
    )

    @Test fun coldPoolHangupStillDeliversAndProbesOnlyWhenSent() {
        val routing = HangupRouting(server.address.port)
        val send = port(routing).endDelivery("1".repeat(32), "RELAY-A")
        assertNotNull(send)
        // The snapshot under the lock: no probe, no request.
        assertEquals(1, routing.snapshots.get())
        assertEquals(0, routing.probes.get())
        assertEquals(0, hits.get())

        send!!.invoke("literal".toByteArray())

        assertEquals(1, routing.probes.get())
        assertEquals(1, hits.get())
    }

    @Test fun hangupStillDeliversAfterThePortIsClosed() {
        val routing = HangupRouting(server.address.port)
        val port = port(routing)
        val send = port.endDelivery("1".repeat(32), "RELAY-A")
        assertNotNull(send)
        port.close()

        send!!.invoke("literal".toByteArray())

        assertEquals(1, hits.get())
    }
}
