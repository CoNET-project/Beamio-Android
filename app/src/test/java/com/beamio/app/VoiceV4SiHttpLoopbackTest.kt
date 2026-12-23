package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Starts against scripts/voice-v4-si-local.cjs, which loads original SI voiceForward.ts. */
class VoiceV4SiHttpLoopbackTest {
    @Before fun httpsAddressesOnly() = RelayHttpTestSeams.httpsOnly()
    @After fun restoreSeams() = RelayHttpTestSeams.reset()

    @Test fun twoDirectionsTraverseRealLocalHttpSseAndOriginalSiFunctions() {
        val portNumber = System.getenv("V4_SI_TEST_PORT")?.toIntOrNull()
        assumeTrue("V4_SI_TEST_PORT is required for the isolated SI run", portNumber != null)
        val connect: (URL) -> HttpURLConnection = { approved ->
            assertEquals("https://isolated-entry.conet.network/post", approved.toExternalForm())
            URI.create("http://127.0.0.1:$portNumber/post").toURL().openConnection() as HttpURLConnection
        }
        VoiceV4RelayTestFixtures.install()
        val fixture = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = fixture.getJSONObject("offer")
        val accept = fixture.getJSONObject("accept")
        val now = offer.getLong("createdAt") + 2_000L
        val tempKeys = listOf("cv", "cV", "ev", "eV").mapIndexed { i, role ->
            val channel = (if (i < 2) offer else accept).getJSONObject(role)
            channel.getString("sid") to (i + 3).toString(16).repeat(64)
        }.toMap()

        // The payer of a listen is the endpoint's own EOA: the caller signs its pay with offer.from, the callee with offer.to.
        class HttpEnd(private val localEoa: String) : VoiceV4CallRuntime.Port {
            val ready = CountDownLatch(1)
            val terminal = CountDownLatch(1)
            val media = CountDownLatch(1)
            val payloads = ArrayList<ByteArray>()
            val causes = ArrayList<String>()
            val handles = ArrayList<VoiceV4RelayHttp.ListenHandle>()
            override fun choose(exclude: Set<String>): String? = listOf("TESTRELAY1", "TESTRELAY2").firstOrNull { it !in exclude }
            override fun isKnown(relay: String): Boolean =
                VoiceV4RelayTestFixtures.hostRelays.any { it.domain.equals(relay, ignoreCase = true) }
            override fun cancel(sid: String) = Unit
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
            val pay = nextPay(false) ?: return false
                val command = VoiceV4RelayWire.listenCommand(channel, pay, localEoa,
                    "ABCDEF1234567890", now / 1000L) { localSid, text ->
                    tempKeys[localSid]?.let { BeamioNativeEthSigner.signEip191(it, text) }
                } ?: return false
                val handle = VoiceV4RelayHttp.ListenHandle()
                synchronized(handles) { handles.add(handle) }
                Thread({ VoiceV4RelayHttp.listen("isolated-entry", command.toString(), sid, { handle.isLive() },
                    { event -> when (event) {
                        VoiceV4SseParser.Event.Ready -> onReady()
                        is VoiceV4SseParser.Event.Blob -> onBlob(event.bytes)
                    } }, handle, connect) }, "v4-si-loopback-${sid.take(6)}").apply { isDaemon = true }.start()
                return true
            }
            override fun send(sid: String, relay: String, literal: ByteArray): VoiceV4RelayReply =
                VoiceV4RelayHttp.post("isolated-entry", literal.joinToString("") { "%02x".format(it) }, connect)
            override fun endDelivery(sid: String, relay: String): (ByteArray) -> Unit = { send(sid, relay, it) }
            override fun media(kind: Int, payload: ByteArray) {
                assertEquals(0, kind)
                synchronized(payloads) { payloads.add(payload) }
                media.countDown()
            }
            override fun active() { ready.countDown() }
            override fun terminal(cause: String) { synchronized(causes) { causes.add(cause) }; terminal.countDown() }
            override fun close() { synchronized(handles) { handles.forEach(VoiceV4RelayHttp.ListenHandle::cancel) } }
        }

        val callerPort = HttpEnd(offer.getString("from"))
        val calleePort = HttpEnd(offer.getString("to"))
        fun endCauses(end: HttpEnd): List<String> = synchronized(end.causes) { end.causes.toList() }
        val caller = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("from"), now,
            offer.getLong("createdAt"), callerPort, { BeamioNativeEthSigner.signEip191("11".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        val callee = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), now,
            now, calleePort, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        try {
            assertTrue(caller.start(now))
            assertTrue(callee.start(now))
            repeat(80) { i ->
                if (callerPort.ready.count == 0L && calleePort.ready.count == 0L) return@repeat
                Thread.sleep(50)
                caller.tick(now + i * 50L)
                callee.tick(now + i * 50L)
            }
            val callerActive = callerPort.ready.await(2, TimeUnit.SECONDS)
            assertTrue("caller active caller=${endCauses(callerPort)} callee=${endCauses(calleePort)}", callerActive)
            val calleeActive = calleePort.ready.await(2, TimeUnit.SECONDS)
            assertTrue("callee active caller=${endCauses(callerPort)} callee=${endCauses(calleePort)}", calleeActive)
            assertTrue(caller.sendMedia(0, byteArrayOf(1, 0, 2), now))
            assertTrue(callee.sendMedia(0, byteArrayOf(3, 0, 4), now))
            assertTrue(callerPort.media.await(2, TimeUnit.SECONDS))
            assertTrue(calleePort.media.await(2, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(3, 0, 4), synchronized(callerPort.payloads) { callerPort.payloads.single() })
            assertArrayEquals(byteArrayOf(1, 0, 2), synchronized(calleePort.payloads) { calleePort.payloads.single() })
            val delivery = checkNotNull(caller.takeLocalHangup(now))
            caller.stop()
            delivery()
            assertTrue(calleePort.terminal.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("authenticated_peer_end"), synchronized(calleePort.causes) { calleePort.causes.toList() })
        } finally {
            callerPort.close()
            calleePort.close()
            VoiceV4RelayTestFixtures.clear()
        }
    }
}
