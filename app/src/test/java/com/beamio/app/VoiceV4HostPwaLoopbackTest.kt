package com.beamio.app

import network.conet.chat.VoiceV4AcceptFactory
import network.conet.chat.passcode.PasscodeLayer
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class VoiceV4HostPwaLoopbackTest {
    /** The port's sends take their addresses from the SDK roster; this loopback uses the https-only seam. */
    @Before fun httpsAddressesOnly() = RelayHttpTestSeams.httpsOnly()
    @After fun restoreSeams() = RelayHttpTestSeams.reset()

    private fun withEndpoints(locked: Boolean, test: (Endpoint, Endpoint) -> Unit) {
        val siPort = System.getenv("V4_SI_PGP_TEST_PORT")?.toIntOrNull()
        val domain = System.getenv("V4_SI_RELAY_ID")
        val pwaRoot = System.getenv("V4_PWA_ROOT")
        assumeTrue("R9 sources and encrypted SI loopback are required", siPort != null && domain != null && pwaRoot != null)
        val keys = fixture().getJSONArray("keys")
        val key = keys.getJSONObject(0).getString("publicKey")
        val relay = BeamioVoiceV3.Relay(checkNotNull(domain), "127.0.0.1", key)
        val entryArmor = keys.getJSONObject(3).getString("publicKey")
        val entryDomain = checkNotNull(VoicePgpArmorFingerprint.of(entryArmor)).takeLast(16).uppercase()
        val entry = BeamioVoiceV3.Relay(entryDomain, "127.0.0.2", entryArmor)
        val url = "http://127.0.0.1:$siPort/post"
        Endpoint("1", relay, entry, url, false).use { first ->
            Endpoint("2", relay, entry, url, locked).use { second -> test(first, second) }
        }
    }

    @Test(timeout = 55_000) fun nativeSessionsRunBothPwaRolesThroughOriginalSiWithRoutePgp() {
        withEndpoints(true) { a, b -> runCall(a, b, cold = true, lose = false) }
        withEndpoints(false) { a, b -> runCall(b, a, cold = false, lose = true) }
    }

    @Test(timeout = 55_000) fun browserWorkerExchangesAudioVideoAndSignedEndWithEachAndroidRole() {
        withEndpoints(false) { host, browser ->
            assertEquals(true, host.pwa("ready", host.ready()))
            val offer = host.pwa("create", JSONObject().put("eoa", host.eoa).put("to", browser.eoa)) as JSONObject
            assertEquals(true, host.pwa("dial"))
            val armor = host.postOffer(offer, browser)
            val callback = browser.pwa("browserAccept", JSONObject().put("armor", armor)
                .put("recipientKey", browser.mailboxKey.getString("privateKey"))
                .put("testKey", browser.syntheticSigner())) as String
            assertEquals(true, browser.pwa("workerOpen"))
            assertEquals(true, host.pwa("callback", host.receivedEnvelope(browser, callback)))
            exchangeWorkerMedia(host, browser)
            val accept = browser.pwa("browserAcceptState") as JSONObject
            val peerAudio = accept.getJSONObject("ev").getString("sid")
            val peerVideo = accept.getJSONObject("eV").getString("sid")
            host.relay(peerVideo, "hold")
            val inFlight = host.workers.submit {
                host.runtime!!.sendMedia(1, byteArrayOf(5, 0, 9), host.now())
            }
            try {
                host.awaitHeld(peerVideo)
                val prior = host.relay(peerAudio).getInt("posts")
                val started = System.nanoTime()
                assertEquals(true, browser.pwa("workerStop", JSONObject().put("notify", true)))
                assertEquals("authenticated_peer_end", host.pwa("terminal", host.event("voiceV4Terminal")))
                host.assertStopped("peer_end", started)
                assertFalse(inFlight.isDone)
                assertEquals(1, host.relay(peerVideo).getInt("held"))
                assertEquals(prior, host.relay(peerAudio).getInt("posts"))
            } finally {
                host.relay(peerVideo, "release")
                inFlight.get(2, TimeUnit.SECONDS)
            }
        }
        withEndpoints(true) { browser, host ->
            val offer = browser.pwa("browserOffer", JSONObject().put("testKey", browser.syntheticSigner())
                .put("other", host.eoa)) as JSONObject
            val armor = browser.postOffer(offer, host, browser = true)
            host.receiveColdBeforeWebView(offer, armor)
            assertEquals(true, host.pwa("ready", host.ready()))
            assertEquals(true, host.pwa("incoming", JSONObject().put("armor", armor)
                .put("recipientKey", host.mailboxKey.getString("privateKey"))
                .put("eoa", host.eoa).put("report", false)))
            assertEquals(true, host.pwa("unlock", JSONObject().put("request", host.event("incomingCallUnlockRequest"))
                .put("eoa", host.eoa).put("locked", true).put("passcode", TEST_PASSCODE)))
            val callback = host.pwa("acceptReady", host.event("voiceV4AcceptReady")) as String
            assertEquals(true, browser.pwa("browserCallback", browser.receivedEnvelope(host, callback)))
            assertEquals(true, browser.pwa("workerOpen"))
            exchangeWorkerMedia(host, browser)
            val sid = offer.getJSONObject("cv").getString("sid")
            host.relay(sid, "hold")
            try {
                host.systemHangup(offer)
                assertEquals("local_hangup", host.pwa("terminal", host.event("voiceV4Terminal")))
                host.awaitHeld(sid)
                assertEquals(1, host.ended)
                for (name in listOf("ev", "eV")) assertFalse(VoiceV4LoopbackSdk.holds(
                    (browser.pwa("browserAcceptState") as JSONObject).getJSONObject(name).getString("sid")))
            } finally { host.relay(sid, "release") }
            assertEquals("voice_end_v1", browser.pwa("workerPeerEnd"))
            assertEquals(true, browser.pwa("workerStop"))
        }
    }

    @Test(timeout = 50_000) fun androidTimesOutAfterTheBrowserWorkerLosesBothDirections() {
        withEndpoints(false) { host, browser ->
            assertEquals(true, host.pwa("ready", host.ready()))
            val offer = host.pwa("create", JSONObject().put("eoa", host.eoa).put("to", browser.eoa)) as JSONObject
            assertEquals(true, host.pwa("dial"))
            val armor = host.postOffer(offer, browser)
            val callback = browser.pwa("browserAccept", JSONObject().put("armor", armor)
                .put("recipientKey", browser.mailboxKey.getString("privateKey"))
                .put("testKey", browser.syntheticSigner())) as String
            assertEquals(true, browser.pwa("workerOpen"))
            assertEquals(true, host.pwa("callback", host.receivedEnvelope(browser, callback)))
            exchangeWorkerMedia(host, browser)
            val started = System.nanoTime()
            assertEquals(true, browser.pwa("workerStop"))
            assertEquals("connection_lost", host.pwa("terminal", host.event("voiceV4Terminal", timeoutSeconds = 32)))
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("Browser Worker loss took ${elapsed}ms", elapsed in 24_500..28_000)
            assertEquals(1, host.ended)
            assertFalse(host.session.owns(offer.getString("callId"), offer.getString("sessionId")))
            println("voice_v4_worker_loss_delay_ms=$elapsed")
        }
    }

    /**
     * Before the call connects, the chat-level end is this device's local end: the terminal cause is local_hangup and
     * never authenticated_peer_end (CONTRACT-V4 line 111). Runs with the loopback fixture only (V4_SI_PGP_TEST_PORT,
     * V4_SI_RELAY_ID, V4_PWA_ROOT); skipped otherwise.
     */
    @Test(timeout = 55_000) fun aCallEndedBeforeItConnectsIsRecordedAsLocalNotAsPeerEnd() {
        withEndpoints(false) { caller, callee ->
            assertEquals(true, caller.pwa("ready", caller.ready()))
            val offer = caller.pwa("create", JSONObject().put("eoa", caller.eoa).put("to", callee.eoa)) as JSONObject
            assertEquals(true, caller.pwa("dial"))
            val callId = offer.getString("callId")
            val sessionId = offer.getString("sessionId")
            val offerArmor = caller.postOffer(offer, callee)
            assertEquals(true, callee.pwa("ready", callee.ready()))
            assertEquals(true, callee.pwa("incoming", JSONObject().put("armor", offerArmor)
                .put("recipientKey", callee.mailboxKey.getString("privateKey")).put("eoa", callee.eoa).put("report", true)))
            assertTrue(callee.session.localEnd(callId, sessionId, false))
            val cause = callee.pwa("terminal", callee.event("voiceV4Terminal")) as String
            assertEquals("local_hangup", cause)
            assertNotEquals("authenticated_peer_end", cause)
        }
    }

    private fun exchangeWorkerMedia(host: Endpoint, browser: Endpoint) {
        val phase = try {
            host.event("voiceV4CallPhase")
        } catch (error: AssertionError) {
            throw AssertionError("Android did not activate. Worker state: ${browser.pwa("workerState")}", error)
        }
        assertEquals(true, host.pwa("active", phase))
        assertEquals(true, browser.pwa("workerActive"))
        assertTrue(host.runtime!!.sendMedia(0, byteArrayOf(1, 0, 7), host.now()))
        assertTrue(host.runtime!!.sendMedia(1, byteArrayOf(2, 0, 8), host.now()))
        assertEquals("[[1,0,7],[2,0,8]]", browser.pwa("workerMedia").toString())
        for (video in listOf(false, true)) {
            assertEquals(true, browser.pwa("workerSend", JSONObject().put("video", video)
                .put("payload", org.json.JSONArray(listOf(9, 0, 5)))))
            assertArrayEquals(byteArrayOf(9, 0, 5), host.media.poll(2, TimeUnit.SECONDS))
        }
    }

    private fun runCall(caller: Endpoint, callee: Endpoint, cold: Boolean, lose: Boolean) {
        val otherSid = "ab".repeat(16)
        caller.holdUnrelatedSid(otherSid)
        try {
            exchange(caller, callee, cold, lose)
            assertTrue("terminal must keep unrelated SDK material", VoiceV4LoopbackSdk.holds(otherSid))
        } finally {
            caller.forgetUnrelatedSid(otherSid)
        }
    }

    private fun exchange(caller: Endpoint, callee: Endpoint, cold: Boolean, lose: Boolean) {
        assertEquals(true, caller.pwa("ready", caller.ready()))
        val offer = caller.pwa("create", JSONObject().put("eoa", caller.eoa).put("to", callee.eoa)) as JSONObject
        assertEquals(true, caller.pwa("dial"))
        val callId = offer.getString("callId")
        val sessionId = offer.getString("sessionId")
        val offerArmor = caller.postOffer(offer, callee)
        if (cold) callee.receiveColdBeforeWebView(offer, offerArmor)
        assertEquals(true, callee.pwa("ready", callee.ready()))
        assertEquals(true, callee.pwa("incoming", JSONObject().put("armor", offerArmor)
            .put("recipientKey", callee.mailboxKey.getString("privateKey")).put("eoa", callee.eoa).put("report", !cold)))
        if (!cold) {
            assertTrue(callee.session.systemAnswer(callId, sessionId))
            assertFalse(callee.session.systemAnswer(sessionId, sessionId))
        }
        val unlock = callee.event("incomingCallUnlockRequest")
        assertEquals(true, callee.pwa("unlock", JSONObject().put("request", unlock)
            .put("eoa", callee.eoa).put("locked", cold).put("passcode", TEST_PASSCODE)))
        val acceptReady = callee.event("voiceV4AcceptReady")
        val armor = callee.pwa("acceptReady", acceptReady) as String
        assertTrue(armor.startsWith("-----BEGIN PGP MESSAGE-----"))
        val callbackArmor = callee.envelopeFor(armor, caller)
        assertEquals(true, caller.pwa("callback", JSONObject().put("armor", callbackArmor)
            .put("recipientKey", caller.mailboxKey.getString("privateKey"))))
        assertEquals(true, caller.pwa("active", caller.event("voiceV4CallPhase")))
        assertEquals(true, callee.pwa("active", callee.event("voiceV4CallPhase")))

        val left = byteArrayOf(7, 0, 11, 0)
        val right = byteArrayOf(9, 0, 13, 0)
        for (kind in 0..1) {
            assertTrue(caller.runtime!!.sendMedia(kind, left, caller.now()))
            assertTrue(callee.runtime!!.sendMedia(kind, right, callee.now()))
            assertArrayEquals(left, callee.media.poll(2, TimeUnit.SECONDS))
            assertArrayEquals(right, caller.media.poll(2, TimeUnit.SECONDS))
        }

        val accept = acceptReady.getJSONObject("accept")
        val ownCaller = listOf("cv", "cV").map { offer.getJSONObject(it).getString("sid") }
        val ownCallee = listOf("ev", "eV").map { accept.getJSONObject(it).getString("sid") }
        assertTrue((ownCaller + ownCallee).all(VoiceV4LoopbackSdk::holds))
        if (lose) {
            val quietAt = System.nanoTime()
            val callerTerminal = caller.event("voiceV4Terminal", timeoutSeconds = 32)
            val delay = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - quietAt)
            assertTrue("Dual condition delay was ${delay}ms", delay in 24_500..28_000)
            assertEquals("connection_lost", caller.pwa("terminal", callerTerminal))
            assertEquals("connection_lost", callee.pwa("terminal", callee.event("voiceV4Terminal")))
            println("voice_v4_dual_loss_delay_ms=$delay")
        } else {
            val sid = accept.getJSONObject("ev").getString("sid")
            caller.relay(sid, "hold")
            try {
                val started = System.nanoTime()
                val page = caller.pwa("hangup") as JSONArray
                assertEquals(2, page.length())
                assertEquals("closePageCall", page.getJSONObject(0).getString("action"))
                assertEquals("voiceV4Hangup", page.getJSONObject(1).getString("action"))
                assertEquals("local_hangup", caller.pwa("terminal", caller.event("voiceV4Terminal")))
                caller.assertStopped("pwa_end", started)
                caller.awaitHeld(sid)
                assertTrue(ownCaller.none(VoiceV4LoopbackSdk::holds))
                assertEquals(0, callee.ended)
            } finally { caller.relay(sid, "release") }
            assertEquals("authenticated_peer_end", callee.pwa("terminal", callee.event("voiceV4Terminal")))
        }
        caller.finisher.submit {}.get(2, TimeUnit.SECONDS)
        callee.finisher.submit {}.get(2, TimeUnit.SECONDS)
        assertFalse(caller.session.owns(callId, sessionId))
        assertFalse(callee.session.owns(callId, sessionId))
        assertTrue((ownCaller + ownCallee).none(VoiceV4LoopbackSdk::holds))
        assertEquals(1, caller.ended)
        assertEquals(1, callee.ended)
    }

    private class Endpoint(digit: String, private val relay: BeamioVoiceV3.Relay, private val entry: BeamioVoiceV3.Relay,
                           private val url: String, locked: Boolean) :
        VoiceV4HostSession.Platform, AutoCloseable {
        private val testKey = digit.repeat(64)
        val mailboxKey = fixture().getJSONArray("keys").getJSONObject(digit.toInt())
        val eoa = checkNotNull(network.conet.chat.VoiceV4Wire.recover("loopback",
            checkNotNull(BeamioNativeEthSigner.signEip191(testKey, "loopback"))))
        private val messages = LinkedBlockingQueue<JSONObject>()
        private val events = LinkedBlockingQueue<JSONObject>()
        private val coldSlot = VoiceV4ColdOfferSlot()
        val media = LinkedBlockingQueue<ByteArray>()
        val workers = ScheduledThreadPoolExecutor(1)
        val finisher = Executors.newSingleThreadExecutor()
        @Volatile var runtime: VoiceV4CallRuntime? = null
        @Volatile var ended = 0
        @Volatile private var mediaStopped = 0L
        @Volatile private var cameraStopped = 0L
        @Volatile private var telecomStopped = 0L
        @Volatile private var keyLoaded = !locked
        private val salt = PasscodeLayer.newSalt()
        private val passcodeAad = PasscodeLayer.aadForAccountKey(eoa)
        private val wrappedTestKey = if (locked) PasscodeLayer.seal(TEST_PASSCODE, salt, passcodeAad,
            testKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()) else null
        private val sdk = VoiceV4LoopbackSdk(eoa) { keyLoaded }
        private val route = object : VoiceV4HttpPort.Routing {
            private val routes = listOf(relay, entry)
            override fun candidates() = routes
            override fun entry(relay: BeamioVoiceV3.Relay) = routes.single { it != relay }
            override fun tempSig(sid: String, text: String) =
                sdk.tempSig(sid, text).takeIf { it.opt("ok") == true }?.optString("sig")
            override fun forget(sid: String) = sdk.forget(sid)
            override fun connect(approved: URL): HttpURLConnection {
                assertTrue(routes.any { approved.host == it.domain.lowercase() + ".conet.network" })
                assertEquals("/post", approved.path)
                return URI.create(url).toURL().openConnection() as HttpURLConnection
            }
        }
        private val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        private val caller = VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger, object : VoiceV4CallerOffer.Api {
            override fun prepare(sid: String) = sdk.prepare("caller", sid)
            override fun sign(eoa: String, canonical: String) = this@Endpoint.sign(eoa, canonical)
            override fun forget(sid: String) = route.forget(sid)
        })
        private val callee = VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, object : VoiceV4CalleeAccept.Api {
            override fun prepare(sid: String) = sdk.prepare("callee", sid)
            override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                                nowMs: Long, notAfter: Long) =
                VoiceV4AcceptFactory.create(offer, ev, eV, evRelay, eVRelay, eoa, nowMs, notAfter, 0, 0) { sign(eoa, it) }
            override fun forget(sid: String) = route.forget(sid)
        }, relays = { relay.armor to relay.armor })
        val session = VoiceV4HostSession(VoiceV4RelayTestFixtures.admission(), ledger, caller, callee,
            VoiceV4AnswerIntent(ledger, sdk::bind, sdk::authorize, sdk::unbind),
            this, ::now, sdk::decrypt,
            callerRelays = { _, _ -> relay.armor to relay.armor })

        private val pwaProcess = ProcessBuilder("node", "../scripts/voice-v4-pwa-native-loopback.cjs")
            .directory(File(".")).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val input = pwaProcess.outputStream.bufferedWriter()
        private var req = 0
        init {
            Thread({
                pwaProcess.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { messages.add(JSONObject(it)) }
                }
            }, "pwa-loopback-reader").apply { isDaemon = true }.start()
        }

        fun now() = System.currentTimeMillis()
        fun syntheticSigner() = "0x$testKey"
        fun receivedEnvelope(sender: Endpoint, text: String): JSONObject = JSONObject()
            .put("armor", sender.envelopeFor(text, this)).put("recipientKey", mailboxKey.getString("privateKey"))
        fun holdUnrelatedSid(sid: String) { assertTrue(sdk.prepare("caller", sid).optBoolean("ok")) }
        fun forgetUnrelatedSid(sid: String) = sdk.forget(sid)
        fun ready(): JSONObject {
            assertTrue(session.ready(eoa))
            coldSlot.snapshot(eoa, now())?.let { (body, answered) ->
                assertNull(session.incoming(body))
                assertTrue(answered && session.systemAnswer(body.getString("callId"), body.getString("sessionId")))
            }
            return event("voiceV4NativeReady")
        }

        fun postOffer(offer: JSONObject, recipient: Endpoint, browser: Boolean = false): String {
            val posted = pwa("postOffer", JSONObject().put("testKey", syntheticSigner()).put("browser", browser)
                .put("peerPgp", recipient.mailboxKey.getString("publicKey")).put("mailbox", relay.armor)
                .put("entry", entry.armor).put("url", url)) as JSONObject
            assertTrue(posted.getBoolean("ok"))
            assertEquals(1, posted.getInt("posts"))
            val armor = posted.getString("offerArmor")
            val state = wakeReceipt(offer)
            assertEquals(1, state.getJSONObject("activity").getInt("stores"))
            val wake = state.getJSONObject("wake")
            assertEquals(1, wake.getInt("count"))
            val copies = wake.getJSONArray("offlineArmors")
            assertEquals(1, copies.length())
            assertEquals(armor, copies.getString(0))
            return copies.getString(0)
        }

        private fun wakeReceipt(offer: JSONObject): JSONObject {
            val handles = JSONObject().put("callId", offer.getString("callId")).put("sessionId", offer.getString("sessionId"))
            return fixturePost("/test/wake", handles)
        }

        fun relay(sid: String, action: String = "status"): JSONObject =
            fixturePost("/test/relay", JSONObject().put("sid", sid).put("action", action))

        fun awaitHeld(sid: String) {
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            do {
                if (relay(sid).getInt("held") == 1) return
                Thread.sleep(20L)
            } while (System.nanoTime() < limit)
            throw AssertionError("Original SI relay fixture did not hold a CVC2 POST")
        }

        private fun fixturePost(path: String, body: JSONObject): JSONObject {
            val connection = URI.create(url).resolve(path).toURL().openConnection() as HttpURLConnection
            return try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.connectTimeout = 2_000
                connection.readTimeout = 2_000
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            } finally { connection.disconnect() }
        }

        fun receiveColdBeforeWebView(offer: JSONObject, originalArmor: String) {
            val receipt = wakeReceipt(offer).getJSONObject("wake")
            val data = receipt.getJSONObject("data")
            assertEquals(setOf("type", "callId", "sessionId", "calleeEoa", "expiresAt"), data.keys().asSequence().toSet())
            assertEquals("voiceCall", data.getString("type"))
            assertEquals(BeamioIncomingPushGate.Verdict.RING, BeamioIncomingPushGate.verdict(now(), receipt.getLong("sentTime"),
                data.getString("expiresAt"), null))
            val wake = checkNotNull(VoiceV4OfferFetch.Wake.fromPush(data.keys().asSequence().associateWith(data::getString)))
            assertEquals(eoa, wake.calleeEoa)
            assertFalse(session.owns(wake.callId, wake.sessionId))
            val fetched = checkNotNull(VoiceV4OfferFetch.fetch(wake, entry.domain, entry.armor, relay.armor, route::connect) { armor, at ->
                assertEquals(originalArmor.trim(), armor)
                VoiceV4LoopbackSdk.verifyFetchedOffer(mailboxKey.getString("privateKey"), armor, eoa, at)
            })
            assertEquals(1, wakeReceipt(offer).getJSONObject("activity").getInt("fetches"))
            assertEquals(offer.toString(), fetched.toString())
            assertTrue(coldSlot.offer(VoiceV4ColdOfferSlot.body(fetched, eoa), wake.expiresAt) { true })
            assertFalse(coldSlot.offer(VoiceV4ColdOfferSlot.body(fetched, eoa), wake.expiresAt) { error("second ring") })
            assertEquals(VoiceV4ColdOfferSlot.Answer.NOT_PENDING,
                coldSlot.answer(wake.callId, "e".repeat(32), eoa, now(), ended = false))
            assertEquals(VoiceV4ColdOfferSlot.Answer.ACCEPTED,
                coldSlot.answer(wake.callId, wake.sessionId, eoa, now(), ended = false))
            assertNull(coldSlot.snapshot(offer.getString("from"), now()))
            assertTrue(events.isEmpty())
            val wrongSession = wake.copy(sessionId = "e".repeat(32))
            assertNull(VoiceV4OfferFetch.fetch(wrongSession, entry.domain, entry.armor, relay.armor, route::connect) { _, _ ->
                error("SI must not return a different session")
            })
        }

        fun systemHangup(offer: JSONObject) {
            val call = checkNotNull(session.identity(offer.getString("callId"), offer.getString("sessionId")))
            assertTrue(session.isActive(call.callId, call.sessionId))
            var systemEvent: JSONObject? = null
            val started = System.nanoTime()
            assertTrue(session.requestSystemHangup(call) { event ->
                assertStopped("system_end", started)
                systemEvent = event
            })
            val event = checkNotNull(systemEvent)
            assertFalse(session.requestSystemHangup(call) { error("duplicate System End was routed") })
            val stale = JSONObject(event.toString()).put("generation", "not-the-active-generation")
            val wrongEoa = JSONObject(event.toString()).put("eoa", offer.getString("from"))
            val result = pwa("systemHangup", JSONObject().put("events", JSONArray(listOf(stale, wrongEoa, event, event)
                .map(NativeCallHangupEvent::chatEvent)))) as JSONArray
            assertEquals(2, result.length())
            assertEquals("closePageCall", result.getJSONObject(0).getString("action"))
            assertEquals("voiceV4Hangup", result.getJSONObject(1).getString("action"))
            val args = result.getJSONObject(1).getJSONObject("args")
            assertEquals(call.generation, args.getString("generation"))
            assertEquals(call.eoa, args.getString("eoa"))
            assertEquals(call.callId, args.getString("callId"))
            assertEquals(call.sessionId, args.getString("sessionId"))
        }

        fun assertStopped(scenario: String, started: Long) {
            assertTrue(mediaStopped >= started && cameraStopped >= mediaStopped && telecomStopped >= cameraStopped)
            for ((device, at) in listOf("media" to mediaStopped, "camera" to cameraStopped, "telecom" to telecomStopped)) {
                val elapsed = TimeUnit.NANOSECONDS.toMillis(at - started)
                assertTrue("$scenario $device took ${elapsed}ms", elapsed in 0..1_000)
                println("voice_v4_${scenario}_${device}_delay_ms=$elapsed")
            }
        }
        fun envelopeFor(text: String, recipient: Endpoint): String {
            val envelope = JSONObject().put("from", eoa).put("signMessage", checkNotNull(sign(eoa, text)))
                .put("text", text).put("timestamp", now())
            return BeamioNativeRoutePgp.encryptToRoute(recipient.mailboxKey.getString("publicKey"), envelope.toString())
        }
        fun event(action: String, timeoutSeconds: Long = 12): JSONObject {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (System.nanoTime() < deadline) {
                val payload = events.poll(200, TimeUnit.MILLISECONDS)
                if (payload?.optString("action") == action) return payload
            }
            throw AssertionError("Host did not emit $action")
        }
        fun pwa(op: String, data: JSONObject = JSONObject()): Any? {
            val id = ++req
            write(JSONObject().put("id", id).put("op", op).put("data", data))
            while (true) {
                val message = messages.poll(12, TimeUnit.SECONDS)
                    ?: throw AssertionError("PWA loopback timed out in $op")
                when (message.optString("channel")) {
                    "shell" -> shell(message.getJSONObject("body"))
                    "chat" -> chat(message.getJSONObject("body"))
                    else -> {
                        assertEquals(id, message.getInt("id"))
                        assertFalse("PWA $op refused: ${message.optString("error")}", message.has("error"))
                        return message.opt("result")
                    }
                }
            }
        }
        private fun write(message: JSONObject) {
            input.write(message.toString())
            input.newLine()
            input.flush()
        }
        private fun shell(raw: JSONObject) {
            val decision = BeamioShellChannel.decide(raw.toString(), ChatOriginGate.TRUSTED, true)
                as BeamioShellChannel.Decision.Call
            val args = decision.args
            val ack = when (decision.action) {
                "voiceV4CreateOffer" -> session.createOffer(decision.reqId, args)
                "voiceV4DecryptInner" -> session.decrypt(decision.reqId, args)
                "reportIncomingSystemCall", "startSystemCall", "incomingCallUnlockShown" -> {
                    val error = when (decision.action) {
                        "reportIncomingSystemCall" -> session.incoming(args)
                        "startSystemCall" -> session.dial(args)
                        else -> if (session.shown(args)) null else "stale_generation"
                    }
                    BeamioShellChannel.ack(decision.action, decision.reqId).put("ok", error == null)
                        .apply { if (error != null) put("error", error); if (args.has("generation")) put("generation", args.opt("generation")) }
                }
                else -> session.command(decision.action, decision.reqId, args)
            }
            write(JSONObject().put("channel", "shellAck").put("body", ack))
            session.afterAck(decision.action, args, ack)
        }
        private fun chat(body: JSONObject) {
            val ack = if (body.opt("type") == "passcodeStatus") JSONObject()
                .put("type", "ack").put("reqId", body.get("reqId")).put("ok", true)
                .put("result", JSONObject().put("nativeLocked", !keyLoaded))
            else VoiceV4UnlockBridge.answer(body, true, session) { account -> sdk.identity(account, keyLoaded) }
            assertTrue("Bound bridge refused ${body.optString("type")}: ${ack.optString("error")}", ack.optBoolean("ok"))
            if (ack.has("generation")) {
                val stale = JSONObject(ack.toString()).put("generation", "0".repeat(32))
                write(JSONObject().put("channel", "chatAck").put("body", stale))
            }
            write(JSONObject().put("channel", "chatAck").put("body", ack))
        }
        override fun account() = eoa
        override fun event(body: JSONObject) { events.add(body) }
        override fun ring(call: VoiceV4BridgeLedger.Call, peer: String) = Unit
        override fun dial(call: VoiceV4BridgeLedger.Call, peer: String, prepareId: String) = Unit
        override fun promote(call: VoiceV4BridgeLedger.Call, peer: String, runtime: VoiceV4CallRuntime) { this.runtime = runtime }
        override fun onDeviceThread(action: () -> Unit) = action()
        override fun stopMedia(call: VoiceV4BridgeLedger.Call) { mediaStopped = System.nanoTime() }
        override fun stopCamera(call: VoiceV4BridgeLedger.Call) { cameraStopped = System.nanoTime() }
        override fun disconnectTelecom(call: VoiceV4BridgeLedger.Call) {
            telecomStopped = System.nanoTime()
            coldSlot.clear(call.callId, call.sessionId)
            ended++
        }
        override fun later(delayMs: Long, action: () -> Unit) { workers.schedule(action, delayMs, TimeUnit.MILLISECONDS) }
        override fun work(action: () -> Unit) { workers.execute(action) }
        override fun finishWork(action: () -> Unit) { finisher.execute(action) }
        override fun transport(call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean, active: () -> Unit,
                               terminal: (String) -> Unit) = VoiceV4HttpPort(listenerEoa, route, { _, bytes, _, _ -> media.add(bytes) }, active, terminal)
        override fun sign(account: String, text: String): String? =
            if (eoa == account) BeamioNativeEthSigner.signEip191(testKey, text) else null

        override fun close() {
            session.invalidate()
            workers.setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
            workers.shutdown()
            workers.awaitTermination(4, TimeUnit.SECONDS)
            finisher.shutdown()
            finisher.awaitTermination(4, TimeUnit.SECONDS)
            input.close()
            if (!pwaProcess.waitFor(2, TimeUnit.SECONDS)) pwaProcess.destroy()
        }
    }

    companion object {
        private const val TEST_PASSCODE = "249781"
        private fun fixture() = JSONObject(checkNotNull(VoiceV4HostPwaLoopbackTest::class.java.classLoader
            ?.getResource("voice-v4/fixtures/test-only-pgp.json")).readText())
    }
}
