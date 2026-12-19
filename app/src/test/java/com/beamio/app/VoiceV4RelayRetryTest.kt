package com.beamio.app

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * V4 relay retries on the port. Each frame goes to a loopback SI, so the order of frames is observed:
 * a re-listen is preceded by voice_unlisten to the relay that still holds the sid (F1).
 */
class VoiceV4RelayRetryTest {
    /** Sends take addresses from the SDK roster, which a unit test lacks: install the https-only seam. */
    @Before fun httpsAddressesOnly() = RelayHttpTestSeams.httpsOnly()
    @After fun restoreSeams() = RelayHttpTestSeams.reset()

    private val sid = "a".repeat(32)
    private val relayA = BeamioVoiceV3.Relay("RELAY-A", "10.0.0.1", "armor-relay-a")
    private val relayB = BeamioVoiceV3.Relay("RELAY-B", "10.0.0.2", "armor-relay-b")
    private val entryRelay = BeamioVoiceV3.Relay("isolated-entry", "10.0.0.9", "armor-entry")

    private class Reply(val status: Int, val body: String)

    private fun conflict() = Reply(200, "{\"ok\":false,\"error\":\"session_conflict\"}")
    private fun poolFull() = Reply(200, "{\"ok\":false,\"error\":\"pool_full\"}")
    private fun reply(error: String) = Reply(200, "{\"ok\":false,\"error\":\"$error\"}")

    /** A V4 literal of the length and sid bytes the send guard accepts. */
    private fun literal(): ByteArray = ByteArray(300).also { bytes ->
        sid.chunked(2).map { it.toInt(16).toByte() }.toByteArray().copyInto(bytes, 4)
    }

    /** Loopback SI: answers listen and send frames from scripted queues; unlisten always gets ok. */
    private class Rig(listenReplies: List<Reply>, sendReplies: List<Reply> = emptyList()) : AutoCloseable {
        private val listenQueue = ConcurrentLinkedQueue(listenReplies)
        private val sendQueue = ConcurrentLinkedQueue(sendReplies)
        val seen = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        init {
            server.createContext("/post") { exchange ->
                val data = JSONObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8)).getString("data")
                val frame = JSONObject(data)
                val relay = frame.getString("relay")
                val reply = if (frame.has("command")) {
                    val name = JSONObject(frame.getString("command")).getString("command")
                    if (name == "voice_listen") {
                        seen.add("listen@$relay")
                        listenQueue.poll() ?: Reply(503, "")
                    } else {
                        seen.add("unlisten@$relay")
                        Reply(200, "{\"ok\":true}")
                    }
                } else {
                    seen.add("send@$relay")
                    sendQueue.poll() ?: Reply(503, "")
                }
                val bytes = reply.body.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(reply.status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
                exchange.responseBody.use { if (bytes.isNotEmpty()) it.write(bytes) }
            }
            server.start()
        }

        override fun close() {
            server.stop(0)
        }
    }

    /** Routing that seals to plain frames (the outer PGP is not under test) and sends everything to the rig. */
    private class ScriptedRouting(private val relays: List<BeamioVoiceV3.Relay>, private val rig: Rig) :
        VoiceV4HttpPort.Routing {
        val lookups = java.util.concurrent.atomic.AtomicInteger(0)
        val refreshes = java.util.concurrent.atomic.AtomicInteger(0)
        override fun candidates(): List<BeamioVoiceV3.Relay> {
            lookups.incrementAndGet()
            return relays
        }
        override fun refresh() {
            refreshes.incrementAndGet()
        }
        override fun entry(relay: BeamioVoiceV3.Relay) = BeamioVoiceV3.Relay("isolated-entry", "10.0.0.9", "armor-entry")
        override fun tempSig(sid: String, text: String) = "sig"
        override fun forget(sid: String) = Unit
        override fun listenCommand(channel: JSONObject, pay: JSONObject, payer: String, relayDomain: String,
                                   timestampSec: Long): JSONObject =
            JSONObject().put("command", "voice_listen").put("sessionId", channel.getString("sid"))
        override fun sealCommand(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, json: String): String =
            JSONObject().put("relay", relay.domain).put("command", json).toString()
        override fun sealLiteral(entry: BeamioVoiceV3.Relay, relay: BeamioVoiceV3.Relay, literal: ByteArray): String =
            JSONObject().put("relay", relay.domain).toString()
        override fun connect(approved: URL): HttpURLConnection {
            assertEquals("https://isolated-entry.conet.network/post", approved.toExternalForm())
            return URI.create("http://127.0.0.1:${rig.server.address.port}/post").toURL()
                .openConnection() as HttpURLConnection
        }
    }

    private fun port(routing: VoiceV4HttpPort.Routing, terminals: MutableList<String>) = VoiceV4HttpPort(
        "0x" + "c".repeat(40), routing, { _, _ -> }, {}, { terminals.add(it) }, backoffMs = 5L,
    )

    private fun awaitSeen(rig: Rig, count: Int) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (rig.seen.size < count && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue("expected at least $count frames, saw ${rig.seen}", rig.seen.size >= count)
    }

    private fun relayOf(frame: String) = frame.substringAfter('@')

    @Test
    fun reListenUnlistensThePinnedRelayFirst() {
        val rig = Rig(listOf(conflict(), conflict(), conflict()))
        val terminals = mutableListOf<String>()
        val port = port(ScriptedRouting(listOf(relayA, relayB), rig), terminals)
        try {
            assertTrue(port.listen(sid, relayA.domain, JSONObject().put("sid", sid), { _ -> JSONObject() }, {}, {}, {}, {}))
            awaitSeen(rig, 5)
            val seen = rig.seen.take(5)
            // Relay announce §5.5: a listen stays on the relay it was announced on; a re-listen never rotates.
            assertEquals("listen@RELAY-A", seen[0])
            assertEquals("unlisten@RELAY-A", seen[1])
            assertEquals("listen@RELAY-A", seen[2])
            assertEquals("unlisten@RELAY-A", seen[3])
            assertEquals("listen@RELAY-A", seen[4])
            assertEquals(emptyList<String>(), terminals)
        } finally {
            port.close()
            rig.close()
        }
    }

    /** F7 ruling: the relay handle is kept in memory until the call ends; a reconnect uses it, never the node table. */
    @Test
    fun reconnectNeverReadsTheNodeTableAgain() {
        val rig = Rig(listOf(conflict(), conflict(), conflict()))
        val terminals = mutableListOf<String>()
        val routing = ScriptedRouting(listOf(relayA, relayB), rig)
        val port = port(routing, terminals)
        try {
            assertTrue(port.listen(sid, relayA.domain, JSONObject().put("sid", sid), { _ -> JSONObject() }, {}, {}, {}, {}))
            awaitSeen(rig, 1)
            val tableReadsAtFirstListen = routing.lookups.get() + routing.refreshes.get()
            assertTrue("the first listen resolves its handle from the table once", tableReadsAtFirstListen > 0)
            awaitSeen(rig, 5)
            assertEquals(tableReadsAtFirstListen, routing.lookups.get() + routing.refreshes.get())
            assertEquals(emptyList<String>(), terminals)
        } finally {
            port.close()
            rig.close()
        }
    }

    @Test
    fun sameRelayRetryAlsoUnlistensFirst() {
        val rig = Rig(listOf(conflict(), conflict(), conflict()))
        val terminals = mutableListOf<String>()
        val port = port(ScriptedRouting(listOf(relayA), rig), terminals)
        try {
            assertTrue(port.listen(sid, relayA.domain, JSONObject().put("sid", sid), { _ -> JSONObject() }, {}, {}, {}, {}))
            awaitSeen(rig, 5)
            assertEquals(
                listOf("listen@RELAY-A", "unlisten@RELAY-A", "listen@RELAY-A", "unlisten@RELAY-A", "listen@RELAY-A"),
                rig.seen.take(5),
            )
        } finally {
            port.close()
            rig.close()
        }
    }

    /** F2: pool_full on listen keeps the same relay (next entry, unlisten first); the round is not a relay switch. */
    @Test
    fun poolFullRetriesTheSameRelayNotAnotherOne() {
        val rig = Rig(listOf(poolFull(), poolFull(), poolFull()))
        val terminals = mutableListOf<String>()
        val port = port(ScriptedRouting(listOf(relayA, relayB), rig), terminals)
        try {
            assertTrue(port.listen(sid, relayA.domain, JSONObject().put("sid", sid), { _ -> JSONObject() }, {}, {}, {}, {}))
            awaitSeen(rig, 5)
            val first = relayOf(rig.seen[0])
            assertEquals(
                listOf("listen@$first", "unlisten@$first", "listen@$first", "unlisten@$first", "listen@$first"),
                rig.seen.take(5),
            )
            assertEquals(emptyList<String>(), terminals)
        } finally {
            port.close()
            rig.close()
        }
    }

    /** F2 pins: target_voice_session_not_found, 503, no_route, target_voice_session_closed and unknown codes keep retrying. */
    @Test
    fun unclassifiedListenRepliesKeepRetryingWithoutTerminal() {
        val rig = Rig(listOf(reply("target_voice_session_not_found"), Reply(503, ""), reply("no_route"),
            reply("target_voice_session_closed"), reply("something_new")))
        val terminals = mutableListOf<String>()
        val port = port(ScriptedRouting(listOf(relayA, relayB), rig), terminals)
        try {
            assertTrue(port.listen(sid, relayA.domain, JSONObject().put("sid", sid), { _ -> JSONObject() }, {}, {}, {}, {}))
            awaitSeen(rig, 8)
            assertEquals(emptyList<String>(), terminals)
            assertTrue(rig.seen.count { it.startsWith("listen@") } >= 4)
        } finally {
            port.close()
            rig.close()
        }
    }

    /** F2 (send path): session_conflict is a retryable result and never triggers voice_unlisten. */
    @Test
    fun sessionConflictOnSendNeverUnlistens() {
        val rig = Rig(emptyList(), listOf(reply("session_conflict")))
        val port = port(ScriptedRouting(listOf(relayA), rig), mutableListOf())
        try {
            assertEquals(VoiceV4RelayReply.SessionConflict, port.send(sid, relayA.domain, literal()))
            assertEquals(listOf("send@RELAY-A"), rig.seen.toList())
        } finally {
            port.close()
            rig.close()
        }
    }

    /** F2 (send path): pool_full stays on one relay (two entries) and does not switch to the other relay. */
    @Test
    fun poolFullOnSendStaysOnOneRelay() {
        val rig = Rig(emptyList(), listOf(poolFull(), poolFull(), poolFull()))
        val port = port(ScriptedRouting(listOf(relayA, relayB), rig), mutableListOf())
        try {
            assertEquals(VoiceV4RelayReply.PoolFull, port.send(sid, relayA.domain, literal()))
            assertEquals(2, rig.seen.size)
            assertEquals(1, rig.seen.distinct().size)
        } finally {
            port.close()
            rig.close()
        }
    }

    private fun awaitTerminal(terminals: List<String>) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (terminals.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5)
    }

    /** voice_temp_reused on listen fails the call once; the listen is not repeated. */
    @Test
    fun tempReusedOnListenFailsOnceWithoutRetry() {
        val rig = Rig(listOf(reply("voice_temp_reused"), conflict(), conflict()))
        val terminals = CopyOnWriteArrayList<String>()
        val port = port(ScriptedRouting(listOf(relayA), rig), terminals)
        try {
            assertTrue(port.listen(sid, relayA.domain, JSONObject().put("sid", sid), { _ -> JSONObject() }, {}, {}, {}, {}))
            awaitTerminal(terminals)
            Thread.sleep(200L)
            assertEquals(listOf("connection_lost"), terminals.toList())
            assertEquals(listOf("listen@RELAY-A"), rig.seen.toList())
        } finally {
            port.close()
            rig.close()
        }
    }

    /** voice_temp_reused on send fails the call once and is not tried on another relay. */
    @Test
    fun tempReusedOnSendFailsOnceWithoutTryingAnotherRelay() {
        val rig = Rig(emptyList(), listOf(reply("voice_temp_reused"), reply("voice_temp_reused")))
        val terminals = CopyOnWriteArrayList<String>()
        val port = port(ScriptedRouting(listOf(relayA, relayB), rig), terminals)
        try {
            assertEquals(VoiceV4RelayReply.TempReused, port.send(sid, relayA.domain, literal()))
            assertEquals(listOf("connection_lost"), terminals.toList())
            assertEquals(1, rig.seen.size)
        } finally {
            port.close()
            rig.close()
        }
    }
}
