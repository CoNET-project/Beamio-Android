package com.beamio.app

import network.conet.chat.VoiceV4Wire
import network.conet.chat.nativekey.Eip191Signer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import java.util.Base64

/**
 * Caller-side loopback. The caller holds a retained offer, dials, and then verifies the callee's accept. The
 * transport built from that accept must carry the caller's own account as the listen signer, so the caller's
 * listen pay recovers to it. Only synthetic keys are used: 11 (caller), 22 (callee), 33 (listen temp).
 */
class VoiceV4CallerListenSignerTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private data class TransportCall(val peer: String, val payer: String, val calleeTransport: Boolean)

    private class CallerLoop {
        val wire = JSONObject(javaClass.classLoader!!.getResource("voice-v4/vectors/wire/offer-accept.json")!!.readText())
        val vectorOffer: JSONObject = wire.getJSONObject("offer")
        val vectorAccept: JSONObject = wire.getJSONObject("accept")
        val me: String = vectorOffer.getString("from")
        val peer: String = vectorOffer.getString("to")
        val callerKey = "11".repeat(32)
        val calleeKey = "22".repeat(32)
        val tempKey = "33".repeat(32)
        val cvSid: String = vectorOffer.getJSONObject("cv").getString("sid")
        val cVSid: String = vectorOffer.getJSONObject("cV").getString("sid")
        val offerArmors = vectorOffer.getJSONObject("cv").getString("relayArmor") to
            vectorOffer.getJSONObject("cV").getString("relayArmor")
        var now = vectorOffer.getLong("createdAt")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val events = ArrayList<JSONObject>()
        val laters = ArrayList<Pair<Long, () -> Unit>>()
        val transports = ArrayList<TransportCall>()
        val pays = ArrayList<JSONObject>()
        val declines = ArrayList<Pair<String, String>>()
        /** Written from the caller cleanup thread as well as the test thread; copy-on-write keeps iteration safe. */
        val order: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** Whether the call still owned its ids at the moment the page event was emitted. */
        val ownedAtDecline = ArrayList<Boolean>()

        /** The caller's three identifiers come from the vector, in the order the caller offer draws them. */
        private val ids = listOf(vectorOffer.getString("callId"), vectorOffer.getString("sessionId"), cvSid, cVSid)
        private val iterator = ids.iterator()

        private val offerApi = object : VoiceV4CallerOffer.Api {
            // VoiceV4CallerOffer.create reads the channel only when ok == true (same shape as CallerRig).
            override fun prepare(sid: String): JSONObject {
                val role = if (sid == cvSid) "cv" else "cV"
                val channel = JSONObject(vectorOffer.getJSONObject(role).toString()).put("sid", sid).apply { remove("auth") }
                return JSONObject().put("ok", true).put("channel", channel)
            }
            override fun sign(eoa: String, canonical: String): String? =
                Eip191Signer.sign(ByteArray(32) { 0x11 }, canonical.toByteArray(Charsets.UTF_8))
            override fun forget(sid: String) { order.add("forget:$sid") }
        }
        private val calleeApi = object : VoiceV4CalleeAccept.Api {
            override fun prepare(sid: String): JSONObject = error("callee path is not used by this loop")
            override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                                nowMs: Long, notAfter: Long): JSONObject =
                error("callee path is not used by this loop")
            override fun forget(sid: String) = Unit
        }
        private val port = object : VoiceV4CallRuntime.Port {
            override fun choose(exclude: Set<String>): String? = listOf("TESTRELAY1", "TESTRELAY2").firstOrNull { it !in exclude }
            override fun isKnown(relay: String): Boolean = relay.startsWith("TESTRELAY")
            override fun cancel(sid: String) = Unit
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
                val pay = nextPay(false) ?: return false
                pays.add(pay)
                return true
            }
            override fun send(sid: String, relay: String, literal: ByteArray) = VoiceV4RelayReply.TargetMissing
            override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = null
            override fun media(kind: Int, payload: ByteArray) = Unit
            override fun active() = Unit
            override fun terminal(cause: String) = Unit
            override fun close() = Unit
        }
        private val platform = object : VoiceV4HostSession.Platform {
            override fun account() = me
            override fun event(body: JSONObject) { events.add(body) }
            override fun peerDeclined(call: VoiceV4BridgeLedger.Call, action: String) {
                declines.add(call.callId to action)
                order.add("declined:$action")
                ownedAtDecline.add(ownsNow(call))
            }
            override fun ring(call: VoiceV4BridgeLedger.Call, peer: String) = Unit
            override fun dial(call: VoiceV4BridgeLedger.Call, peer: String, prepareId: String) = Unit
            override fun promote(call: VoiceV4BridgeLedger.Call, peer: String, runtime: VoiceV4CallRuntime) = Unit
            override fun onDeviceThread(action: () -> Unit) = action()
            override fun stopMedia(call: VoiceV4BridgeLedger.Call) = Unit
            override fun stopCamera(call: VoiceV4BridgeLedger.Call) = Unit
            override fun disconnectTelecom(call: VoiceV4BridgeLedger.Call) = Unit
            override fun later(delayMs: Long, action: () -> Unit) { laters.add(delayMs to action) }
            override fun work(action: () -> Unit) = action()
            override fun finishWork(action: () -> Unit) = action()
            override fun transport(call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean,
                                   active: () -> Unit, terminal: (String) -> Unit): VoiceV4CallRuntime.Port {
                transports.add(TransportCall(peer, listenerEoa, calleeTransport))
                return port
            }
            override fun sign(account: String, text: String) =
                BeamioNativeEthSigner.signEip191(if (account == me) callerKey else calleeKey, text)
        }
        val session: VoiceV4HostSession = VoiceV4HostSession(VoiceV4RelayTestFixtures.admission(), ledger,
            VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger, offerApi, iterator::next),
            VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, calleeApi, { error("unused") }, { error("unused") }),
            VoiceV4AnswerIntent(ledger, { _, _ -> true }, { _, _ -> "allow" }, {}),
            platform, { now }, { _, _ -> JSONObject() },
            callerRelays = { _, _ -> offerArmors })

        /** Whether this call is still owned by the session; read by the page callback, so it takes the declared session. */
        private fun ownsNow(call: VoiceV4BridgeLedger.Call): Boolean = session.owns(call.callId, call.sessionId)

        /** Synthetic listen channel: the sid is the vector's, the temp key is [tempKey] (no offer signature involved). */
        fun listenChannel(): JSONObject = JSONObject().put("sid", cvSid)
            .put("wk", Base64.getEncoder().encodeToString(ByteArray(32) { 7 }))
            .put("temp", BeamioNativeEthSigner.address(tempKey)!!.lowercase())

        /**
         * Real caller path to the transport: createOffer (real caller signature), dial, then the callee's accept
         * verified with the retained offer. afterAck starts the transport, which records the payer it was given.
         */
        fun reachTransport(): JSONObject {
            check(session.ready(me))
            now = vectorOffer.getLong("createdAt")
            val created = session.createOffer(1L, JSONObject().put("eoa", me).put("to", peer))
            assertEquals("precondition P1: createOffer ok: $created", true, created.opt("ok"))
            val offer = created.getJSONObject("result").getJSONObject("offer")
            assertEquals("precondition P1b: createOffer reproduces the vector offer signature",
                vectorOffer.getString("sig"), offer.getString("sig"))
            now = vectorOffer.getLong("createdAt") + 2_000L
            assertNull("precondition P2: dial handoff accepted", session.dial(dialArgs(offer)))
            val args = JSONObject().put("eoa", me).put("callId", offer.getString("callId"))
                .put("sessionId", offer.getString("sessionId")).put("generation", created.getString("generation"))
                .put("offer", offer).put("accept", vectorAccept)
            val ack = session.command("voiceV4AcceptReceived", 2L, args)
            assertEquals("precondition P3: callee accept verified against the retained offer: $ack", true, ack.opt("ok"))
            session.afterAck("voiceV4AcceptReceived", args, ack)
            return offer
        }

        fun dialArgs(offer: JSONObject): JSONObject = JSONObject().put("dialerProto", 4).put("displayName", "Peer")
            .put("callId", offer.getString("callId")).put("sessionId", offer.getString("sessionId"))
            .put("peerAddress", offer.getString("to")).put("offerCreatedAt", offer.getLong("createdAt"))
            .put("dialId", "dial-1").put("offer", offer).put("prepareId", "prepare-1")

        /** Bounded wait until [count] key-forget records exist; the caller cleanup runs on its own thread. Returns a snapshot. */
        fun awaitForgets(count: Int, timeoutMs: Long = 2_000L): List<String> {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (order.count { it.startsWith("forget:") } < count && System.currentTimeMillis() < deadline) Thread.sleep(10)
            return ArrayList(order)
        }

        /** Pre-connect outgoing state: the offer is created and dialled, and no accept has arrived. */
        fun dialPreConnect(): JSONObject {
            check(session.ready(me))
            now = vectorOffer.getLong("createdAt")
            val created = session.createOffer(1L, JSONObject().put("eoa", me).put("to", peer))
            assertEquals("precondition R1: createOffer ok: $created", true, created.opt("ok"))
            val offer = created.getJSONObject("result").getJSONObject("offer")
            now = vectorOffer.getLong("createdAt") + 2_000L
            assertNull("precondition R2: dial handoff accepted", session.dial(dialArgs(offer)))
            return offer
        }
    }

    /** Assertion 1: the transport is given the caller's own account as the listen signer; the peer is still the accept's sender. */
    @Test fun callerTransportIsGivenItsOwnAccountAsListenSigner() {
        val loop = CallerLoop()
        assertEquals("precondition K1: caller key derives the offer's from",
            loop.me, BeamioNativeEthSigner.address(loop.callerKey)?.lowercase())
        assertEquals("precondition K2: callee key derives the offer's to",
            loop.peer, BeamioNativeEthSigner.address(loop.calleeKey)?.lowercase())
        loop.reachTransport()
        assertEquals("precondition P4: transport started once", 1, loop.transports.size)
        assertEquals("assertion 1a: transport peer is the accept's sender", loop.peer, loop.transports[0].peer)
        assertEquals("assertion 1: transport listen signer is the local caller account",
            loop.me, loop.transports[0].payer)
        assertFalse("assertion 1c: callee flag is false on the caller side", loop.transports[0].calleeTransport)
    }

    /**
     * Assertion 2: a listen pay signed by the caller key is accepted by the real listen verifier when the verifier is
     * given the recorded listen signer, and the recovered signer is the caller account.
     */
    @Test fun callerListenVerifiesAgainstTheRecordedListenSigner() {
        val loop = CallerLoop()
        loop.reachTransport()
        assertEquals("precondition P4: transport started once", 1, loop.transports.size)
        val payer = loop.transports[0].payer
        val channel = loop.listenChannel()
        val pay = VoiceV4ListenPay.forListen("cv", channel, loop.vectorOffer.getLong("expiresAt"), loop.me,
            { BeamioNativeEthSigner.signEip191(loop.callerKey, it) }, reconnect = false, nowMs = loop.now)
        assertNotNull("precondition P5: caller-signed listen pay", pay)
        assertEquals("precondition P5b: pay recovers to the caller account", loop.me,
            VoiceV4Wire.recover(VoiceV4Wire.payCanonical(pay!!), pay.getString("sig"))?.lowercase())
        val command = VoiceV4RelayWire.listenCommand(channel, pay, payer, "ABCD1234", 1_796_256_000L) { _, text ->
            BeamioNativeEthSigner.signEip191(loop.tempKey, text)
        }
        assertNotNull("assertion 2: listenCommand accepts the caller's pay under the recorded listen signer", command)
    }

    /** Assertion 3 (negative control): a peer account as the listen signer is refused; the verifier stays strict. */
    @Test fun listenPayIsRefusedWhenTheSignerIsThePeerAndAcceptedForTheCaller() {
        val loop = CallerLoop()
        val channel = loop.listenChannel()
        val pay = VoiceV4ListenPay.forListen("cv", channel, loop.vectorOffer.getLong("expiresAt"), loop.me,
            { BeamioNativeEthSigner.signEip191(loop.callerKey, it) }, reconnect = false, nowMs = loop.vectorOffer.getLong("createdAt"))
        assertNotNull(pay)
        val tempSign = { _: String, text: String -> BeamioNativeEthSigner.signEip191(loop.tempKey, text) }
        assertNull(VoiceV4RelayWire.listenCommand(channel, pay!!, loop.peer, "ABCD1234", 1_796_256_000L, tempSign))
        assertNotNull(VoiceV4RelayWire.listenCommand(channel, pay, loop.me, "ABCD1234", 1_796_256_000L, tempSign))
    }

    /**
     * Assertion 4: the callee-side contract is unchanged. The callee's own account is the callee flag, and a
     * peer account is not. The callee session path itself is covered by VoiceV4HostAcceptTest and the PWA loopback.
     */
    @Test fun calleeFlagStaysTrueOnlyForTheLocalCalleeAccount() {
        val loop = CallerLoop()
        assertTrue(VoiceV4CalleeRelays.isCalleeTransport(loop.peer, loop.peer))
        assertFalse(VoiceV4CalleeRelays.isCalleeTransport(loop.me, loop.peer))
    }

    /** A callee-signed envelope around a plaintext inner refusal (no PGP layer; decryption is covered at decide level). */
    private fun refusalLine(text: String, signer: String, from: String): String = JSONObject()
        .put("text", text).put("from", from)
        .put("signMessage", BeamioNativeEthSigner.signEip191(signer, text)!!).toString()

    private fun refusalInner(loop: CallerLoop, offer: JSONObject, type: String, reason: String): JSONObject {
        val now = System.currentTimeMillis()
        return JSONObject().put("proto", 4).put("type", type).put("reason", reason)
            .put("callId", offer.getString("callId")).put("sessionId", offer.getString("sessionId"))
            .put("from", loop.peer).put("to", loop.me).put("createdAt", now).put("expiresAt", now + 120_000L)
    }

    private val noDecrypt: (String, String) -> JSONObject = { _, _ -> JSONObject().put("ok", false) }

    /** Event level: a verified declined refusal reaches the page once as callRejected, before the keys are forgotten. */
    @Test fun declinedRefusalReachesThePageOnceAsRejectedBeforeKeysAreForgotten() {
        val loop = CallerLoop()
        assertEquals("precondition R0: callee key derives the offer's to",
            loop.peer, BeamioNativeEthSigner.address(loop.calleeKey)?.lowercase())
        val offer = loop.dialPreConnect()
        val line = refusalLine(refusalInner(loop, offer, "voice_call_reject_v1", "declined").toString(), loop.calleeKey, loop.peer)
        assertTrue("assertion E1: a verified declined refusal ends the pre-connect call", loop.session.peerRefusedLine(line, loop.peer, noDecrypt))
        assertEquals("assertion E2: exactly one page event, callRejected, for this call",
            listOf(offer.getString("callId") to "callRejected"), loop.declines)
        val snapshot = loop.awaitForgets(2)
        val forgets = snapshot.filter { it.startsWith("forget:") }
        assertEquals("assertion E3a: both temp keys are forgotten within 2 seconds; order=$snapshot", 2, forgets.size)
        assertEquals("assertion E3c: one forget per temp sid", setOf("forget:${loop.cvSid}", "forget:${loop.cVSid}"), forgets.toSet())
        val declinedAt = snapshot.indexOf("declined:callRejected")
        val firstForget = snapshot.indexOfFirst { it.startsWith("forget:") }
        assertTrue("assertion E3: the page event is recorded before the first key is forgotten; order=$snapshot",
            firstForget >= 0 && declinedAt in 0 until firstForget)
        assertEquals("assertion E3b: at the moment the page event is emitted the call is still owned",
            listOf(true), loop.ownedAtDecline)
        assertFalse("assertion E4: no voiceV4Terminal event on the peer-refusal path", loop.events.any { it.optString("action") == "voiceV4Terminal" })
        assertFalse("assertion E5: the call is no longer owned", loop.session.owns(offer.getString("callId"), offer.getString("sessionId")))
    }

    /** Event level: a verified busy refusal reaches the page once as callBusy. */
    @Test fun busyRefusalReachesThePageOnceAsBusy() {
        val loop = CallerLoop()
        val offer = loop.dialPreConnect()
        val line = refusalLine(refusalInner(loop, offer, "voice_call_reject_v1", "busy").toString(), loop.calleeKey, loop.peer)
        assertTrue("assertion B1e: a verified busy refusal ends the pre-connect call", loop.session.peerRefusedLine(line, loop.peer, noDecrypt))
        assertEquals("assertion B2e: exactly one page event, callBusy, for this call",
            listOf(offer.getString("callId") to "callBusy"), loop.declines)
        assertFalse("assertion B3e: no voiceV4Terminal event on the busy path", loop.events.any { it.optString("action") == "voiceV4Terminal" })
    }

    /** Event level: a verified timeout reaches the page once as callTimedOut. */
    @Test fun timeoutRefusalReachesThePageOnceAsTimedOut() {
        val loop = CallerLoop()
        val offer = loop.dialPreConnect()
        val line = refusalLine(refusalInner(loop, offer, "voice_call_timeout_v1", "timeout").toString(), loop.calleeKey, loop.peer)
        assertTrue(loop.session.peerRefusedLine(line, loop.peer, noDecrypt))
        assertEquals(listOf(offer.getString("callId") to "callTimedOut"), loop.declines)
    }

    /** Event level: a second copy of the refusal, or one after the call ended, reaches the page nowhere. */
    @Test fun repeatedOrLateRefusalEndsOnce() {
        val loop = CallerLoop()
        val offer = loop.dialPreConnect()
        val line = refusalLine(refusalInner(loop, offer, "voice_call_reject_v1", "busy").toString(), loop.calleeKey, loop.peer)
        assertTrue(loop.session.peerRefusedLine(line, loop.peer, noDecrypt))
        assertFalse("assertion D1: the same refusal again is ignored", loop.session.peerRefusedLine(line, loop.peer, noDecrypt))
        assertEquals("assertion D2: still exactly one page event", 1, loop.declines.size)
    }

    /** Event level: a local hang-up that arrives first leaves the refusal with nothing to end. */
    @Test fun refusalAfterLocalHangupIsIgnored() {
        val loop = CallerLoop()
        val offer = loop.dialPreConnect()
        val callId = offer.getString("callId")
        val sessionId = offer.getString("sessionId")
        loop.session.localEnd(callId, sessionId, true)
        val line = refusalLine(refusalInner(loop, offer, "voice_call_reject_v1", "declined").toString(), loop.calleeKey, loop.peer)
        assertFalse("assertion H1: a refusal after the local end is not admitted", loop.session.peerRefusedLine(line, loop.peer, noDecrypt))
        assertTrue("assertion H2: no page event after the local end", loop.declines.isEmpty())
    }

    /**
     * Event level negative controls: each refusal below is not admitted, reaches no page, and leaves the call owned.
     * The last line is a valid declined refusal, so the call is still alive for it.
     */
    @Test fun rejectedRefusalsNeverEndTheCallOrReachThePage() {
        val loop = CallerLoop()
        val offer = loop.dialPreConnect()
        val callId = offer.getString("callId")
        val sessionId = offer.getString("sessionId")
        val good = refusalInner(loop, offer, "voice_call_reject_v1", "declined")
        fun refused(name: String, line: String, from: String = loop.peer) {
            assertFalse("assertion N-$name: refused", loop.session.peerRefusedLine(line, from, noDecrypt))
            assertTrue("assertion N-$name: no page event", loop.declines.isEmpty())
            assertTrue("assertion N-$name: the call is still owned", loop.session.owns(callId, sessionId))
        }
        refused("forgedSignature", refusalLine(good.toString(), loop.callerKey, loop.peer))
        refused("senderMismatch", refusalLine(good.toString(), loop.calleeKey, loop.peer), from = loop.me)
        refused("innerFromNotPeer", refusalLine(JSONObject(good.toString()).put("from", loop.me).toString(), loop.calleeKey, loop.peer))
        refused("innerToNotThisDevice", refusalLine(JSONObject(good.toString()).put("to", loop.peer).toString(), loop.calleeKey, loop.peer))
        refused("callIdMismatch", refusalLine(JSONObject(good.toString()).put("callId", "other-call").toString(), loop.calleeKey, loop.peer))
        refused("sessionIdMismatch", refusalLine(JSONObject(good.toString()).put("sessionId", "other-session").toString(), loop.calleeKey, loop.peer))
        refused("protoAsString", refusalLine(JSONObject(good.toString()).put("proto", "4").toString(), loop.calleeKey, loop.peer))
        refused("expired", refusalLine(JSONObject(good.toString()).put("expiresAt", System.currentTimeMillis() - 1_000L).toString(), loop.calleeKey, loop.peer))
        assertTrue("assertion N-valid: the valid declined refusal is still admitted last", loop.session.peerRefusedLine(
            refusalLine(good.toString(), loop.calleeKey, loop.peer), loop.peer, noDecrypt))
        assertEquals(listOf(callId to "callRejected"), loop.declines)
    }
}
