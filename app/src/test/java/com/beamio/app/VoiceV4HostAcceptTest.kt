package com.beamio.app

import network.conet.chat.VoiceV4AcceptFactory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

class VoiceV4HostAcceptTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    internal class Rig(private val failListen: Boolean = false,
                       private val relayFor: ((JSONObject) -> Pair<String, String>?)? = null,
                       private val verdictOf: ((String, String) -> String?)? = null) {
        /**
         * H43: the SDK readings, never forced. A session that is not ready (cold process, no page init) answers
         * needs_unlock and not_ready, as chat SDK 0.2.61 does; [signable] false is a ready session that still cannot build.
         */
        var sessionReady = true
        var signable = true
        var verdictWhenReady = "allow"
        var nativeAllowed = false
        var sendResult = true
        /** H43 R1: the account signed out or changed. */
        var signedOut = false
        /** H46: the account the shell reads after a switch; null keeps the rig's own. */
        var switchedTo: String? = null
        /** H46: callIds the host asked the platform to ring, in order. */
        val rings = ArrayList<String>()
        /** Recorded pre-connect ends the host sent: peer, callId, sessionId. */
        val mailboxEnds = ArrayList<List<String>>()
        var prepares = 0
        /** The two fixture sids in turn; a refused prepare restarts the pair (production draws fresh random sids). */
        private var sidNext = 0
        val nativeSends = ArrayList<JSONObject>()
        var stillValid: (() -> Boolean)? = null
        val wire = JSONObject(javaClass.classLoader!!.getResource("voice-v4/vectors/wire/offer-accept.json")!!.readText())
        val offer: JSONObject = wire.getJSONObject("offer")
        val sample: JSONObject = wire.getJSONObject("accept")
        /** Virtual clock: the session reads [now]; timers fire only through [advanceTo], in due order. */
        var now = offer.getLong("createdAt") + 2_000L
        val created: Long = offer.getLong("createdAt")
        val me: String = offer.getString("to")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val events = ArrayList<JSONObject>()
        val listens = ArrayList<() -> Unit>()
        val marks = ArrayList<String>()
        val unadopted = ArrayList<VoiceV4BridgeLedger.Call>()
        /** Recorded (listenerEoa, calleeTransport) pairs that the session passed to the platform transport. */
        val transportCalls = ArrayList<Pair<String, Boolean>>()
        var activeCb: (() -> Unit)? = null
        var terminalCb: ((String) -> Unit)? = null

        private class Timer(val due: Long, val order: Int, val action: () -> Unit)
        private val timers = ArrayList<Timer>()
        private var timerOrder = 0

        /** Fires every timer due at or before [at], earliest first, then leaves the clock at [at]. */
        fun advanceTo(at: Long) {
            while (true) {
                val next = timers.filter { it.due <= at }
                    .minWithOrNull(compareBy<Timer>({ it.due }, { it.order })) ?: break
                timers.remove(next)
                now = next.due
                next.action()
            }
            now = at
        }

        /** Dues of the timers still pending, relative to the registration clock [base]. */
        fun pendingDelays(base: Long): List<Long> = timers.map { it.due - base }.sorted()

        /** The call's own 60 s deadline timers still pending (one expected per registered answer). */
        fun deadlinePending(): Int = timers.count { it.due == created + 60_000L }

        private val api = object : VoiceV4CalleeAccept.Api {
            override fun prepare(sid: String): JSONObject {
                prepares += 1
                if (!sessionReady || !signable) {
                    sidNext = 0
                    return JSONObject().put("ok", false).put("error", "not_ready")
                }
                val role = if (sid == sample.getJSONObject("ev").getString("sid")) "ev" else "eV"
                return JSONObject().put("ok", true).put("channel",
                    JSONObject(sample.getJSONObject(role).toString()).apply { remove("auth") })
            }
            override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                                nowMs: Long, notAfter: Long) =
                if (!sessionReady || !signable) JSONObject().put("ok", false).put("error", "not_ready")
                else JSONObject().put("ok", true).put("accept", sample)
                    .put("offerSigSha256", VoiceV4AcceptFactory.offerSigSha256(offer))
            override fun forget(sid: String) = Unit
        }
        private val port = object : VoiceV4CallRuntime.Port {
            override fun choose(exclude: Set<String>): String? = listOf("TESTRELAY1", "TESTRELAY2").firstOrNull { it !in exclude }
            override fun isKnown(relay: String): Boolean = relay.startsWith("TESTRELAY")
            override fun cancel(sid: String) = Unit
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
            val pay = nextPay(false) ?: return false
                if (failListen) return false
                listens.add(onReady); return true
            }
            override fun send(sid: String, relay: String, literal: ByteArray) = VoiceV4RelayReply.TargetMissing
            override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = null
            override fun media(kind: Int, payload: ByteArray) = Unit
            override fun active() = Unit
            override fun terminal(cause: String) = Unit
            override fun close() = Unit
        }
        private val platform = object : VoiceV4HostSession.Platform {
            override fun account() = switchedTo ?: if (signedOut) null else me
            override fun endPeerMailbox(call: VoiceV4BridgeLedger.Call, peer: String, offer: JSONObject) {
                mailboxEnds.add(listOf(peer, offer.getString("callId"), offer.getString("sessionId")))
            }
            override fun event(body: JSONObject) { events.add(body) }
            override fun markActive(call: VoiceV4BridgeLedger.Call) { marks.add("active:" + call.callId) }
            override fun markEnded(call: VoiceV4BridgeLedger.Call) { marks.add("ended:" + call.callId) }
            override fun ring(call: VoiceV4BridgeLedger.Call, peer: String) { rings.add(call.callId) }
            override fun dial(call: VoiceV4BridgeLedger.Call, peer: String, prepareId: String) = Unit
            override fun promote(call: VoiceV4BridgeLedger.Call, peer: String, runtime: VoiceV4CallRuntime) = Unit
            override fun onDeviceThread(action: () -> Unit) = action()
            override fun stopMedia(call: VoiceV4BridgeLedger.Call) = Unit
            override fun stopCamera(call: VoiceV4BridgeLedger.Call) = Unit
            override fun disconnectTelecom(call: VoiceV4BridgeLedger.Call) = Unit
            override fun later(delayMs: Long, action: () -> Unit) { timers.add(Timer(now + delayMs, timerOrder++, action)) }
            override fun answerUnadopted(call: VoiceV4BridgeLedger.Call) { unadopted.add(call) }
            override fun answerNativelyAllowed() = nativeAllowed
            override fun sendAccept(call: VoiceV4BridgeLedger.Call, offer: JSONObject, accept: JSONObject,
                                    stillValid: () -> Boolean, done: (Boolean) -> Unit) {
                this@Rig.stillValid = stillValid
                nativeSends.add(accept)
                done(sendResult)
            }
            override fun work(action: () -> Unit) = action()
            override fun finishWork(action: () -> Unit) = action()
            override fun transport(call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean, active: () -> Unit,
                                   terminal: (String) -> Unit): VoiceV4CallRuntime.Port {
                transportCalls.add(listenerEoa to calleeTransport)
                activeCb = active
                terminalCb = terminal
                return port
            }
            override fun sign(account: String, text: String) = BeamioNativeEthSigner.signEip191("22".repeat(32), text)
        }
        private val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val acceptArmors =
            sample.getJSONObject("ev").getString("relayArmor") to sample.getJSONObject("eV").getString("relayArmor")
        val session = VoiceV4HostSession(VoiceV4RelayTestFixtures.admission(), ledger, VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger),
            VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, { sids[sidNext++ % sids.size] }, relayFor ?: { _ -> acceptArmors }, verdictOf),
            VoiceV4AnswerIntent(ledger, { _, _ -> true },
                { _, _ -> if (sessionReady) verdictWhenReady else "needs_unlock" }, {}),
            platform, { now }, { _, _ -> JSONObject() },
            callerRelays = { _, _ ->
                offer.getJSONObject("cv").getString("relayArmor") to offer.getJSONObject("cV").getString("relayArmor")
            })

        /** The identity the page would name in a command for the held call. */
        fun heldId(): JSONObject {
            val call = session.busyCall()!!
            return JSONObject().put("eoa", call.eoa).put("callId", call.callId)
                .put("sessionId", call.sessionId).put("generation", call.generation)
        }

        fun tap() = session.systemAnswer(offer.getString("callId"), offer.getString("sessionId"))
        fun bothListens() { listens[0](); listens[1]() }

        /** Registers the answer with the host session (ready, incoming, system answer). The page is not resumed yet. */
        fun answerRegistered(): JSONObject {
            check(session.ready(me))
            val body = JSONObject().put("proto", 4).put("callId", offer.getString("callId"))
                .put("sessionId", offer.getString("sessionId")).put("peerAddress", offer.getString("from"))
                .put("to", me).put("offer", offer)
            assertEquals(null, session.incoming(body))
            check(session.systemAnswer(offer.getString("callId"), offer.getString("sessionId")))
            return events.last()
        }

        /** The page shows its unlock entry, unlocks, and resumes the answer registered with [request]. */
        fun resumePage(request: JSONObject) {
            val id = JSONObject().put("eoa", me).put("callId", offer.getString("callId"))
                .put("sessionId", offer.getString("sessionId")).put("generation", request.getString("generation"))
            check(session.shown(id))
            check(session.bindUnlock(id, 1L, "nativeIdentityCheck"))
            check(session.finishUnlock(id, JSONObject().put("type", "ack").put("reqId", 1L)
                .put("generation", id.getString("generation")).put("ok", true)
                .put("result", JSONObject().put("match", true).put("eoa", me))))
            val ack = session.command("voiceV4ResumeAnswer", 2L, id)
            assertEquals(ack.toString(), true, ack.opt("ok"))
            session.afterAck("voiceV4ResumeAnswer", id, ack)
        }

        fun answerAndResume() = resumePage(answerRegistered())

        fun accepts() = events.count { it.optString("action") == "voiceV4AcceptReady" }
        fun terminals() = events.filter { it.optString("action") == "voiceV4Terminal" }.map { it.getString("cause") }
        fun unlockRequests() = events.count { it.optString("action") == "incomingCallUnlockRequest" }

        /** H43 R1: a natively answered call whose accept was handed to the sender, not active yet. */
        fun nativelyAnswered() {
            nativeAllowed = true
            answerRegistered()
            bothListens()
            check(nativeSends.size == 1)
        }

        /** The native screen's hang-up and the shell's end of a call both arrive here. */
        fun hangUp() = session.localEnd(offer.getString("callId"), offer.getString("sessionId"), false)

        fun expectedEnd() = listOf(listOf(offer.getString("from"), offer.getString("callId"), offer.getString("sessionId")))

        /** The caller's signed voice_end_v1 chat line, as the chat observer hands it to the host. */
        fun callerEndLine(callId: String = offer.getString("callId"), signer: String = "11".repeat(32)) {
            val from = offer.getString("from").lowercase()
            val inner = JSONObject().put("type", "voice_end_v1").put("proto", 4).put("callId", callId)
                .put("sessionId", offer.getString("sessionId")).put("from", from).put("to", me)
                .put("createdAt", now).put("timestamp", now).put("expiresAt", offer.getLong("expiresAt")).toString()
            val line = JSONObject().put("text", inner).put("from", from)
                .put("signMessage", BeamioNativeEthSigner.signEip191(signer, inner)!!).toString()
            session.peerRefusedLine(line, from) { _, _ -> JSONObject() }
        }

    }

    /**
     * S3 (iOS 134): unlock requests are re-sent 1, 3, 6 and 10 s after registration and nothing else is armed at 15 s.
     * Expected red before the change: a 15 s timer existed and the re-send ran every second.
     */
    @Test fun unlockReplaysFollowIosOffsetsWithoutFifteenSecondWait() {
        val rig = Rig()
        rig.answerRegistered()
        val delays = rig.pendingDelays(rig.now)
        assertFalse(delays.contains(15_000L))
        assertTrue(delays.containsAll(listOf(1_000L, 3_000L, 6_000L, 10_000L)))
    }

    /**
     * S3 (aligned with iOS 134): the 15 s page-takeover wait is cancelled. The only end timer of an untaken answer
     * is the call's own 60 s deadline. Expected red before the change: the 15 s timer existed.
     */
    @Test fun unadoptedAnswerEndsOnlyAtSixtySecondDeadline() {
        val rig = Rig()
        rig.answerRegistered()
        assertEquals(1, rig.deadlinePending())
        assertFalse(rig.pendingDelays(rig.now).contains(15_000L))
        rig.advanceTo(rig.created + 59_900L)
        assertEquals(emptyList<String>(), rig.terminals())
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(1, rig.unadopted.size)
        assertNull(rig.session.busyCall())
        rig.advanceTo(rig.created + 61_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
    }

    /** S3 / red test: the page takes the answer at the 16th second after the tap; the call stays and the accept still goes out. */
    @Test fun pageTakeoverAtSixteenSecondsStillReachesAccept() {
        val rig = Rig()
        val request = rig.answerRegistered()
        rig.advanceTo(rig.now + 16_000L)
        rig.resumePage(request)
        assertEquals(emptyList<String>(), rig.terminals())
        assertNotNull(rig.session.busyCall())
        assertEquals(2, rig.listens.size)
        rig.listens[0]()
        rig.listens[1]()
        assertEquals(1, rig.accepts())
    }

    @Test fun endedCallLogsOneFinishLine() {
        val lines = mutableListOf<String>()
        VoiceV4DiagLog.sink = { lines.add(it) }
        try {
            val rig = Rig()
            rig.answerRegistered()
            rig.advanceTo(rig.created + 60_000L)
            rig.advanceTo(rig.created + 60_000L)
            val finishLines = lines.filter { it.startsWith("voiceV4 finish ") }
            assertEquals(1, finishLines.size)
            assertTrue(Regex("^voiceV4 finish site=[a-z_]+ cause=connection_lost notify=(true|false)$").matches(finishLines[0]))
        } finally {
            VoiceV4DiagLog.sink = {}
        }
    }

    /** F3 / T9: the page shows its entry but never resumes or answers; the 60 s deadline ends the call with no further command. */
    @Test fun pageShownButNeverResumedEndsAtDeadline() {
        val rig = Rig()
        val request = rig.answerRegistered()
        val id = JSONObject().put("eoa", rig.me).put("callId", rig.offer.getString("callId"))
            .put("sessionId", rig.offer.getString("sessionId")).put("generation", request.getString("generation"))
        assertTrue(rig.session.shown(id))
        rig.advanceTo(rig.created + 59_900L)
        assertEquals(emptyList<String>(), rig.terminals())
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertNull(rig.session.busyCall())
    }

    /** F3 / T3: a resume after the deadline has ended is refused, revives nothing, and sends no further signal. */
    @Test fun lateResumeAfterWaitEndIsRefused() {
        val rig = Rig()
        val request = rig.answerRegistered()
        rig.advanceTo(rig.created + 60_000L)
        val before = rig.events.size
        val id = JSONObject().put("eoa", rig.me).put("callId", rig.offer.getString("callId"))
            .put("sessionId", rig.offer.getString("sessionId")).put("generation", request.getString("generation"))
        val ack = rig.session.command("voiceV4ResumeAnswer", 2L, id)
        assertEquals(ack.toString(), false, ack.opt("ok"))
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(before, rig.events.size)
        assertNull(rig.session.busyCall())
    }

    /** F3 / T3b: registered after 50 s, the original 60 s deadline ends the call; the registration does not extend it. */
    /**
     * A registration at 50 s: the call's 60 s deadline and the 10 s unlock replay fall on the same instant. Whichever fires
     * first, the call ends once with connection_lost at 60 s, and no unlock request goes out at or after 60 s.
     */
    @Test fun lateRegistrationKeepsTheSixtySecondDeadline() {
        val rig = Rig()
        rig.now = rig.created + 50_000L
        rig.answerRegistered()
        rig.advanceTo(rig.created + 59_900L)
        assertEquals(emptyList<String>(), rig.terminals())
        val unlockBefore = rig.unlockRequests()
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals("no unlock request at or after the deadline", unlockBefore, rig.unlockRequests())
        rig.advanceTo(rig.created + 65_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals("no unlock request at or after the deadline", unlockBefore, rig.unlockRequests())
        assertNull(rig.session.busyCall())
    }

    /** S5 behaviour: a refused accept gets ok=false with an error, and the call is not ended by it. */
    @Test fun refusedAcceptIsRefusedAndDoesNotEndTheCall() {
        val rig = Rig()
        val req = rig.answerRegistered()
        val args = JSONObject().put("eoa", rig.me).put("callId", rig.offer.getString("callId"))
            .put("sessionId", rig.offer.getString("sessionId")).put("generation", req.getString("generation"))
            .put("offer", rig.offer).put("accept", JSONObject().put("bogus", true))
        val ack = rig.session.command("voiceV4AcceptReceived", 3L, args)
        assertEquals(false, ack.opt("ok"))
        assertTrue("refused accept must carry an error", ack.optString("error").isNotEmpty())
        assertEquals(emptyList<String>(), rig.terminals())
    }

    /** S3: a page takeover at the 14th second does not move the deadline: the call lives to 59.9 s and ends at 60 s. */
    @Test fun pageTakeoverDoesNotExtendTheDeadline() {
        val rig = Rig()
        val request = rig.answerRegistered()
        rig.advanceTo(rig.now + 12_000L)
        rig.resumePage(request)
        rig.advanceTo(rig.created + 59_900L)
        assertEquals(emptyList<String>(), rig.terminals())
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(0, rig.unadopted.size)
        assertNull(rig.session.busyCall())
    }

    /**
     * S3: the page takes the answer over and never connects. The 60 s deadline ends the call once; no extra signal is sent to
     * the caller by this host. The caller side learns the end only through its own deadline.
     */
    @Test fun pageTakenOverButNeverConnectedEndsAtDeadline() {
        val rig = Rig()
        val request = rig.answerRegistered()
        rig.advanceTo(rig.now + 10_000L)
        rig.resumePage(request)
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(0, rig.unadopted.size)
    }

    /** S3: once connected (active), the deadline no longer ends the call. The deadline path is identified by its site. */
    @Test fun connectedCallIsNotEndedByTheDeadline() {
        val lines = mutableListOf<String>()
        VoiceV4DiagLog.sink = { lines.add(it) }
        try {
            val rig = Rig()
            rig.answerAndResume()
            rig.listens[0](); rig.listens[1]()
            rig.activeCb!!.invoke()
            rig.advanceTo(rig.created + 60_000L)
            assertFalse(lines.any { it.contains("site=end_unadopted") })
            assertNotNull(rig.session.busyCall())
        } finally {
            VoiceV4DiagLog.sink = {}
        }
    }

    /** F3 / T5: a repeated answer tap registers once and keeps one deadline. */
    @Test fun repeatedAnswerTapRegistersOnce() {
        val rig = Rig()
        rig.answerRegistered()
        assertFalse(rig.session.systemAnswer(rig.offer.getString("callId"), rig.offer.getString("sessionId")))
        assertEquals(1, rig.deadlinePending())
        assertEquals(1, rig.events.count { it.optString("action") == "incomingCallUnlockRequest" })
    }

    /** S1-c / T7: ending twice, and a deadline that fires afterwards, end the call once. */
    @Test fun endingTwiceEndsOnce() {
        val rig = Rig()
        rig.answerRegistered()
        val callId = rig.offer.getString("callId")
        val sessionId = rig.offer.getString("sessionId")
        assertTrue(rig.session.localEnd(callId, sessionId, false))
        assertFalse(rig.session.localEnd(callId, sessionId, false))
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("local_hangup"), rig.terminals())
        assertEquals(1, rig.marks.count { it == "ended:" + callId })
    }

    /** S1-d: once the deadline has ended the call the busy state clears, so a dial prepared at once is not refused as busy. */
    @Test fun endedWaitClearsTheBusyStateForTheNextDial() {
        val rig = Rig()
        val saved = BeamioNativeBusy.occupantSource
        try {
            BeamioNativeBusy.occupantSource = {
                rig.session.busyCall()?.let { listOf(BeamioNativeBusy.Occupant(it.callId, it.sessionId, counts = true)) }
                    ?: emptyList()
            }
            rig.answerRegistered()
            assertTrue(BeamioNativeBusy.isBusy())
            rig.advanceTo(rig.created + 60_000L)
            assertFalse(BeamioNativeBusy.isBusy())
        } finally {
            BeamioNativeBusy.occupantSource = saved
        }
    }

    @Test fun acceptLeavesOnceAfterBothListens() {
        val rig = Rig()
        rig.answerAndResume()
        assertEquals(2, rig.listens.size)
        assertEquals(0, rig.accepts())
        rig.listens[0]()
        assertEquals(0, rig.accepts())
        rig.listens[0]()
        assertEquals(0, rig.accepts())
        rig.listens[1]()
        assertEquals(1, rig.accepts())
        rig.listens[0](); rig.listens[1]()
        assertEquals(1, rig.accepts())
    }

    @Test fun acceptLeavesOnceWhenSecondListenFiresBeforeFirst() {
        val rig = Rig()
        rig.answerAndResume()
        assertEquals(2, rig.listens.size)
        assertEquals(0, rig.accepts())
        rig.listens[1]()
        assertEquals(0, rig.accepts())
        rig.listens[1]()
        assertEquals(0, rig.accepts())
        rig.listens[0]()
        assertEquals(1, rig.accepts())
        rig.listens[0]()
        assertEquals(1, rig.accepts())
    }

    @Test fun deadlineWithOneListenSendsNoAccept() {
        val rig = Rig()
        rig.answerAndResume()
        rig.listens[0]()
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        rig.listens[1]()
        assertEquals(0, rig.accepts())
    }

    @Test fun secondListenArrivingAtDeadlineSendsNoAccept() {
        val rig = Rig()
        rig.answerAndResume()
        rig.listens[0]()
        rig.advanceTo(rig.created + 60_000L)
        rig.listens[1]()
        assertEquals(0, rig.accepts())
    }

    @Test fun listenRefusedSendsNoAccept() {
        val rig = Rig(failListen = true)
        rig.answerAndResume()
        assertEquals(0, rig.accepts())
        assertEquals(listOf("connection_lost"), rig.terminals())
    }

    @Test fun answeredCallIsMarkedActiveInTheSdk() {
        val rig = Rig()
        rig.answerAndResume()
        assertEquals(emptyList<String>(), rig.marks)
        rig.activeCb!!.invoke()
        assertEquals(listOf("active:" + rig.offer.getString("callId")), rig.marks)
    }

    /**
     * Callee side, real session path: the transport is given the local callee account as listen signer, and the
     * callee flag is true because accept.from is the local account.
     */
    @Test fun calleeTransportCarriesLocalListenerAndCalleeFlag() {
        val rig = Rig()
        rig.answerAndResume()
        assertEquals(listOf(rig.me to true), rig.transportCalls)
    }

    @Test fun localEndOfAnsweredCallIsMarkedEnded() {
        val rig = Rig()
        rig.answerAndResume()
        rig.activeCb!!.invoke()
        val callId = rig.offer.getString("callId")
        assertEquals(true, rig.session.localEnd(callId, rig.offer.getString("sessionId"), false))
        assertEquals(listOf("active:" + callId, "ended:" + callId), rig.marks)
    }

    @Test fun connectionLostBeforeActiveIsMarkedEnded() {
        val rig = Rig()
        rig.answerAndResume()
        rig.terminalCb!!.invoke("connection_lost")
        assertEquals(listOf("ended:" + rig.offer.getString("callId")), rig.marks)
    }

    /** Session: the callee's own basis is removed when the call ends, so nothing of the finished call stays. */
    @Test fun endedCallLeavesNoBasis() {
        lateinit var rig: Rig
        rig = Rig(relayFor = { offer ->
            VoiceV4CalleeRelays.CallOwnBasis.recordBasis(offer.getString("callId"), offer.getString("to").trim().lowercase(),
                setOf("203.0.113.9"))
            rig.acceptArmors
        })
        rig.answerAndResume()
        val callId = rig.offer.getString("callId")
        val me = rig.me.trim().lowercase()
        assertNotNull(VoiceV4CalleeRelays.CallOwnBasis.basisFor(callId, me))
        assertTrue(rig.session.localEnd(callId, rig.offer.getString("sessionId"), false))
        assertNull(VoiceV4CalleeRelays.CallOwnBasis.basisFor(callId, me))
    }

    /** Session: a basis recorded after the call has already ended is cleared by the callee build's own end check. */
    @Test fun basisRecordedAfterEndIsCleared() {
        lateinit var rig: Rig
        rig = Rig(relayFor = { offer ->
            rig.session.localEnd(offer.getString("callId"), offer.getString("sessionId"), false)
            VoiceV4CalleeRelays.CallOwnBasis.recordBasis(offer.getString("callId"), offer.getString("to").trim().lowercase(),
                setOf("203.0.113.9"))
            null
        })
        rig.answerAndResume()
        assertNull(VoiceV4CalleeRelays.CallOwnBasis.basisFor(rig.offer.getString("callId"), rig.me.trim().lowercase()))
    }

    /**
     * Session: a system pair is matched by sessionId as well as callId (VoiceV4HostSession.matchesSystemPair, reached
     * through owns, identity and isActive). The same callId under another sessionId must be refused.
     * Without the sessionId condition this is accepted, so the foreign-session assertions turn red.
     */
    @Test fun systemPairWithForeignSessionIdIsRejected() {
        val rig = Rig()
        rig.answerAndResume()
        rig.activeCb!!.invoke()
        val callId = rig.offer.getString("callId")
        val sessionId = rig.offer.getString("sessionId")
        val foreign = sessionId + "-foreign"
        assertTrue(rig.session.owns(callId, sessionId))
        assertTrue(rig.session.isActive(callId, sessionId))
        assertFalse(rig.session.owns(callId, foreign))
        assertNull(rig.session.identity(callId, foreign))
        assertFalse(rig.session.isActive(callId, foreign))
    }

    // H43: lock-screen or hidden-app answer. The application passcode is not an input anywhere here.

    @Test fun lockedOrHiddenAnswerIsSentNativelyWithoutThePage() {
        val rig = Rig()
        rig.nativeAllowed = true
        rig.answerRegistered()
        assertEquals("the page is not asked to resume", 0, rig.unlockRequests())
        assertEquals(2, rig.listens.size)
        assertEquals("nothing leaves before both listens", 0, rig.nativeSends.size)
        rig.bothListens()
        assertEquals(1, rig.nativeSends.size)
        assertEquals("voice_call_accept_v1", rig.nativeSends[0].getString("type"))
        assertEquals("the page gets no accept to send", 0, rig.accepts())
        assertEquals(listOf(rig.me to true), rig.transportCalls)
        rig.bothListens()
        rig.advanceTo(rig.created + 12_000L)
        assertEquals(1, rig.nativeSends.size)
        assertEquals(0, rig.unlockRequests())
        rig.activeCb!!.invoke()
        assertEquals("active", rig.events.single { it.optString("action") == "voiceV4CallPhase" }.getString("phase"))
    }

    @Test fun visibleUnlockedAppKeepsThePagePath() {
        val rig = Rig()
        val request = rig.answerRegistered()
        assertEquals(1, rig.unlockRequests())
        assertEquals(0, rig.prepares)
        rig.resumePage(request)
        rig.bothListens()
        assertEquals(1, rig.accepts())
        assertEquals(0, rig.nativeSends.size)
    }

    /** Cold process before the page's init: needs_unlock. No native build, no accept, no hang-up; the page path stays. */
    @Test fun coldSessionNotReadyTakesThePagePath() {
        val rig = Rig()
        rig.sessionReady = false
        rig.nativeAllowed = true
        val request = rig.answerRegistered()
        assertEquals("incomingCallUnlockRequest", request.getString("action"))
        rig.advanceTo(rig.now + 4_000L)
        assertEquals(0, rig.prepares)
        assertEquals(0, rig.nativeSends.size)
        assertEquals(0, rig.accepts())
        assertEquals(0, rig.listens.size)
        assertEquals(emptyList<String>(), rig.terminals())
        assertNotNull(rig.session.busyCall())
        rig.sessionReady = true
        rig.resumePage(request)
        rig.bothListens()
        assertEquals(1, rig.accepts())
        assertEquals(0, rig.nativeSends.size)
    }

    /** The page's init finishes while the device is still locked: the next replay takes the answer natively. */
    @Test fun sessionReadyWhileStillLockedIsTakenByTheNextReplay() {
        val rig = Rig()
        rig.sessionReady = false
        rig.nativeAllowed = true
        rig.answerRegistered()
        val asked = rig.unlockRequests()
        rig.sessionReady = true
        rig.advanceTo(rig.now + 1_000L)
        rig.bothListens()
        assertEquals(1, rig.nativeSends.size)
        assertEquals(0, rig.accepts())
        assertEquals(asked, rig.unlockRequests())
    }

    /** Allowed but no accept can be built: the page path gets the answer back; nothing is hung up or sent. */
    @Test fun acceptNotBuildableFallsBackToThePageWithoutHangUp() {
        val rig = Rig()
        rig.signable = false
        rig.nativeAllowed = true
        val request = rig.answerRegistered()
        assertEquals(emptyList<String>(), rig.terminals())
        assertNotNull(rig.session.busyCall())
        assertEquals("incomingCallUnlockRequest", request.getString("action"))
        assertEquals(1, rig.unlockRequests())
        assertEquals(0, rig.nativeSends.size)
        assertEquals(0, rig.accepts())
        val tried = rig.prepares
        rig.advanceTo(rig.now + 4_000L)
        assertEquals("one native try per call", tried, rig.prepares)
        assertEquals(emptyList<String>(), rig.terminals())
        rig.signable = true
        rig.resumePage(request)
        rig.bothListens()
        assertEquals(1, rig.accepts())
        assertEquals(0, rig.nativeSends.size)
    }

    @Test fun deniedAuthorizationIsNeverAnsweredNatively() {
        val rig = Rig()
        rig.verdictWhenReady = "deny"
        rig.nativeAllowed = true
        rig.answerRegistered()
        assertEquals(0, rig.prepares)
        assertEquals(0, rig.listens.size)
        assertEquals(0, rig.nativeSends.size)
    }

    @Test fun nativeAnswerIsOneSidedAndSentOnce() {
        val rig = Rig()
        rig.nativeAllowed = true
        rig.answerRegistered()
        assertFalse("a repeated tap registers nothing", rig.tap())
        rig.session.replayUnlock()
        // A page that unlocks anyway still cannot resume an answer native has taken.
        val id = rig.heldId()
        assertTrue(rig.session.shown(id))
        assertTrue(rig.session.bindUnlock(id, 1L, "nativeIdentityCheck"))
        assertTrue(rig.session.finishUnlock(id, JSONObject().put("type", "ack").put("reqId", 1L)
            .put("generation", id.getString("generation")).put("ok", true)
            .put("result", JSONObject().put("match", true).put("eoa", rig.me))))
        val ack = rig.session.command("voiceV4ResumeAnswer", 2L, id)
        assertEquals("answer_not_authorized", ack.getString("error"))
        rig.session.afterAck("voiceV4ResumeAnswer", id, ack)
        assertEquals(2, rig.listens.size)
        rig.bothListens()
        rig.bothListens()
        assertEquals(1, rig.nativeSends.size)
        assertEquals(0, rig.accepts())
        assertEquals(1, rig.transportCalls.size)
        assertEquals(emptyList<String>(), rig.terminals())
    }

    @Test fun aPageThatAlreadyResumedKeepsTheAnswerAfterTheScreenLocks() {
        val rig = Rig()
        val request = rig.answerRegistered()
        rig.resumePage(request)
        rig.nativeAllowed = true
        rig.session.replayUnlock()
        rig.advanceTo(rig.now + 10_000L)
        rig.bothListens()
        assertEquals(1, rig.accepts())
        assertEquals(0, rig.nativeSends.size)
    }

    /** A leftover incoming screen of the page must not end the natively answered call; the native hang-up still does. */
    @Test fun pageDismissDoesNotEndANativeAnswer() {
        val rig = Rig()
        rig.nativeAllowed = true
        rig.answerRegistered()
        val callId = rig.offer.getString("callId")
        val sessionId = rig.offer.getString("sessionId")
        assertTrue(rig.session.pageEnd(callId, sessionId))
        assertEquals(emptyList<String>(), rig.terminals())
        rig.bothListens()
        assertEquals(1, rig.nativeSends.size)
        assertTrue(rig.session.localEnd(callId, sessionId, false))
        assertEquals(listOf("local_hangup"), rig.terminals())
        assertFalse(rig.stillValid!!.invoke())
    }

    @Test fun pageDismissStillEndsAPagePathAnswer() {
        val rig = Rig()
        rig.answerRegistered()
        assertTrue(rig.session.pageEnd(rig.offer.getString("callId"), rig.offer.getString("sessionId")))
        assertEquals(listOf("local_hangup"), rig.terminals())
    }

    @Test fun failedNativePostLeavesTheCallToItsDeadline() {
        val rig = Rig()
        rig.nativeAllowed = true
        rig.sendResult = false
        rig.answerRegistered()
        rig.bothListens()
        assertEquals(emptyList<String>(), rig.terminals())
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(1, rig.unadopted.size)
        assertEquals(0, rig.accepts())
    }

    @Test fun postedNativeAnswerIsAdoptedAtTheDeadline() {
        val rig = Rig()
        rig.nativeAllowed = true
        rig.answerRegistered()
        rig.bothListens()
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(0, rig.unadopted.size)
    }

    /** No passcode reading in the native answer path: set, unset, locked, unlocked and unknown are one and the same. */
    @Test fun nativeAnswerPathReadsNoPasscodeState() {
        fun code(name: String) = java.io.File("src/main/java/com/beamio/app/$name").readLines()
            .filterNot { val t = it.trim(); t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") }
            .joinToString("\n")
        for (name in listOf("VoiceV4HostSession.kt", "VoiceV4AnswerIntent.kt", "VoiceV4NativeAccept.kt")) {
            assertFalse(name, code(name).contains("passcode", ignoreCase = true))
        }
        val main = code("MainActivity.kt")
        val wiring = main.substringAfter("override fun answerNativelyAllowed()").substringBefore("callerRelays =")
        assertTrue(wiring.contains("VoiceV4NativeAccept.allowed(uiVisible)"))
        assertTrue(wiring.contains("isDeviceKeyguardLocked"))
        assertFalse(wiring.contains("passcode", ignoreCase = true))
        assertEquals("both page endings go through the guarded entry", 2,
            Regex("voiceV4\\.pageEnd\\(callId, sessionId\\)").findAll(main).count())
    }
    /** H43 R1: the page never sent the accept, so it sends no cancel either; the host tells the caller, once. */
    @Test fun nativeHangUpBeforeActiveTellsTheCallerOnce() {
        val rig = Rig()
        rig.nativelyAnswered()
        rig.hangUp()
        rig.hangUp()
        rig.advanceTo(rig.now + 1_000L)
        assertEquals(listOf("local_hangup"), rig.terminals())
        assertEquals(rig.expectedEnd(), rig.mailboxEnds)
        rig.advanceTo(rig.created + 70_000L)
        assertEquals(rig.expectedEnd(), rig.mailboxEnds)
    }

    @Test fun nativeConnectionLossBeforeActiveTellsTheCallerOnce() {
        val rig = Rig()
        rig.nativelyAnswered()
        rig.terminalCb!!.invoke("connection_lost")
        rig.terminalCb!!.invoke("connection_lost")
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(rig.expectedEnd(), rig.mailboxEnds)
    }

    /** A post that reported failure may still have arrived, and a caller it did not reach is still ringing. */
    @Test fun nativeAcceptThatDidNotPostStillTellsTheCallerAtTheDeadline() {
        val rig = Rig()
        rig.sendResult = false
        rig.nativelyAnswered()
        rig.advanceTo(rig.created + 60_000L)
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(rig.expectedEnd(), rig.mailboxEnds)
    }

    @Test fun nativeHangUpAfterActiveSendsNoCancel() {
        val rig = Rig()
        rig.nativelyAnswered()
        rig.activeCb!!.invoke()
        rig.hangUp()
        rig.advanceTo(rig.now + 5_000L)
        assertEquals(listOf("local_hangup"), rig.terminals())
        assertEquals(emptyList<List<String>>(), rig.mailboxEnds)
    }

    @Test fun pagePathLeavesTheCancelToThePage() {
        val rig = Rig()
        rig.answerAndResume()
        rig.bothListens()
        assertEquals(1, rig.accepts())
        rig.hangUp()
        rig.advanceTo(rig.now + 5_000L)
        assertEquals(listOf("local_hangup"), rig.terminals())
        assertEquals(emptyList<List<String>>(), rig.mailboxEnds)
    }

    @Test fun logoutOrAccountChangeSendsNoCancel() {
        val teardown = Rig()
        teardown.nativelyAnswered()
        teardown.session.invalidate()
        teardown.advanceTo(teardown.now + 5_000L)
        assertNull(teardown.session.busyCall())
        assertEquals(emptyList<List<String>>(), teardown.mailboxEnds)

        val switched = Rig()
        switched.nativelyAnswered()
        switched.hangUp()
        switched.signedOut = true
        switched.advanceTo(switched.now + 5_000L)
        assertEquals(emptyList<List<String>>(), switched.mailboxEnds)
    }

    /** The shell closes a call the caller ended through the same local end; that caller gets nothing back. */
    @Test fun callerThatEndedFirstGetsNothingBack() {
        val lineFirst = Rig()
        lineFirst.nativelyAnswered()
        lineFirst.callerEndLine()
        assertNotNull("the line alone ends nothing", lineFirst.session.busyCall())
        lineFirst.hangUp()
        lineFirst.advanceTo(lineFirst.now + 5_000L)
        assertEquals(emptyList<List<String>>(), lineFirst.mailboxEnds)

        val endFirst = Rig()
        endFirst.nativelyAnswered()
        endFirst.hangUp()
        endFirst.callerEndLine()
        endFirst.advanceTo(endFirst.now + 5_000L)
        assertEquals(emptyList<List<String>>(), endFirst.mailboxEnds)

        val verifiedPeerEnd = Rig()
        verifiedPeerEnd.nativelyAnswered()
        verifiedPeerEnd.terminalCb!!.invoke("authenticated_peer_end")
        verifiedPeerEnd.advanceTo(verifiedPeerEnd.now + 5_000L)
        assertEquals(listOf("authenticated_peer_end"), verifiedPeerEnd.terminals())
        assertEquals(emptyList<List<String>>(), verifiedPeerEnd.mailboxEnds)
    }

    /** Only the caller's own signed end of this call holds the cancel back. */
    @Test fun foreignEndLineDoesNotHoldTheCancel() {
        val rig = Rig()
        rig.nativelyAnswered()
        rig.callerEndLine(callId = "another-call")
        rig.callerEndLine(signer = "33".repeat(32))
        rig.hangUp()
        rig.advanceTo(rig.now + 1_000L)
        assertEquals(rig.expectedEnd(), rig.mailboxEnds)
    }
}
