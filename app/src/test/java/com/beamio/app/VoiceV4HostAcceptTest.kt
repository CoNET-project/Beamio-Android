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

    private class Rig(private val failListen: Boolean = false,
                      private val relayFor: ((JSONObject) -> Pair<String, String>?)? = null) {
        val wire = JSONObject(javaClass.classLoader!!.getResource("voice-v4/vectors/wire/offer-accept.json")!!.readText())
        val offer: JSONObject = wire.getJSONObject("offer")
        val sample: JSONObject = wire.getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val me: String = offer.getString("to")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val events = ArrayList<JSONObject>()
        val listens = ArrayList<() -> Unit>()
        val laters = ArrayList<Pair<Long, () -> Unit>>()
        val marks = ArrayList<String>()
        var activeCb: (() -> Unit)? = null
        var terminalCb: ((String) -> Unit)? = null

        private val api = object : VoiceV4CalleeAccept.Api {
            override fun prepare(sid: String): JSONObject {
                val role = if (sid == sample.getJSONObject("ev").getString("sid")) "ev" else "eV"
                return JSONObject().put("ok", true).put("channel",
                    JSONObject(sample.getJSONObject(role).toString()).apply { remove("auth") })
            }
            override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                                nowMs: Long, notAfter: Long) =
                JSONObject().put("ok", true).put("accept", sample)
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
            override fun account() = me
            override fun event(body: JSONObject) { events.add(body) }
            override fun markActive(call: VoiceV4BridgeLedger.Call) { marks.add("active:" + call.callId) }
            override fun markEnded(call: VoiceV4BridgeLedger.Call) { marks.add("ended:" + call.callId) }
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
            override fun transport(call: VoiceV4BridgeLedger.Call, peer: String, payer: String, active: () -> Unit,
                                   terminal: (String) -> Unit): VoiceV4CallRuntime.Port {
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
            VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next, relayFor ?: { _ -> acceptArmors }),
            VoiceV4AnswerIntent(ledger, { _, _ -> true }, { _, _ -> "allow" }, {}),
            platform, { now }, { _, _ -> JSONObject() },
            callerRelays = { _, _ ->
                offer.getJSONObject("cv").getString("relayArmor") to offer.getJSONObject("cV").getString("relayArmor")
            })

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

        /** The 15 s page-takeover wait (F3), as the host registers it: how many waits and how to fire them. */
        fun takeoverWaits() = laters.count { it.first == 15_000L }
        fun fireTakeoverWait() = laters.filter { it.first == 15_000L }.forEach { it.second() }
    }

    /** F3 / T2: the page never takes the answer over, so the 15 s wait ends the call once and nothing else follows. */
    @Test fun unadoptedAnswerEndsOnceAtFifteenSeconds() {
        val rig = Rig()
        rig.answerRegistered()
        assertEquals(1, rig.takeoverWaits())
        rig.now += 15_000L
        rig.fireTakeoverWait()
        assertEquals(listOf("connection_lost"), rig.terminals())
        rig.fireTakeoverWait()
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertNull(rig.session.busyCall())
    }

    @Test fun endedCallLogsOneFinishLine() {
        val lines = mutableListOf<String>()
        VoiceV4DiagLog.sink = { lines.add(it) }
        try {
            val rig = Rig()
            rig.answerRegistered()
            rig.now += 15_000L
            rig.fireTakeoverWait()
            rig.fireTakeoverWait()
            val finishLines = lines.filter { it.startsWith("voiceV4 finish ") }
            assertEquals(1, finishLines.size)
            assertTrue(Regex("^voiceV4 finish site=[a-z_]+ cause=connection_lost notify=(true|false)$").matches(finishLines[0]))
        } finally {
            VoiceV4DiagLog.sink = {}
        }
    }

    /** F3 / T9: the page shows its entry but never resumes or answers; the 15 s wait ends the call with no further command. */
    @Test fun pageShownButNeverResumedEndsAtFifteenSeconds() {
        val rig = Rig()
        val request = rig.answerRegistered()
        val id = JSONObject().put("eoa", rig.me).put("callId", rig.offer.getString("callId"))
            .put("sessionId", rig.offer.getString("sessionId")).put("generation", request.getString("generation"))
        assertTrue(rig.session.shown(id))
        assertEquals(1, rig.takeoverWaits())
        rig.now += 15_000L
        rig.fireTakeoverWait()
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertNull(rig.session.busyCall())
    }

    /** F3 / T3: a resume after the wait has ended is refused, revives nothing, and sends no further signal. */
    @Test fun lateResumeAfterWaitEndIsRefused() {
        val rig = Rig()
        val request = rig.answerRegistered()
        rig.now += 15_000L
        rig.fireTakeoverWait()
        val before = rig.events.size
        val id = JSONObject().put("eoa", rig.me).put("callId", rig.offer.getString("callId"))
            .put("sessionId", rig.offer.getString("sessionId")).put("generation", request.getString("generation"))
        val ack = rig.session.command("voiceV4ResumeAnswer", 2L, id)
        assertEquals(ack.toString(), false, ack.opt("ok"))
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(before, rig.events.size)
        assertNull(rig.session.busyCall())
    }

    /** F3 / T3b: registered after 50 s, the original 60 s deadline ends the call first, and the wait does not extend it. */
    @Test fun lateRegistrationKeepsTheSixtySecondDeadline() {
        val rig = Rig()
        rig.now = rig.offer.getLong("createdAt") + 50_000L
        rig.answerRegistered()
        assertEquals(1, rig.takeoverWaits())
        rig.now = rig.offer.getLong("createdAt") + 60_000L
        rig.laters.first().second()
        assertEquals(listOf("connection_lost"), rig.terminals())
        rig.now = rig.offer.getLong("createdAt") + 65_000L
        rig.fireTakeoverWait()
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertNull(rig.session.busyCall())
    }

    /** F3 / T3c: the page takes the answer over at the 14th second, so the 15th second ends nothing. */
    @Test fun takeoverAtFourteenSecondsCancelsTheWait() {
        val rig = Rig()
        val request = rig.answerRegistered()
        rig.now += 14_000L
        rig.resumePage(request)
        assertEquals(1, rig.takeoverWaits())
        rig.now += 1_000L
        rig.fireTakeoverWait()
        assertEquals(emptyList<String>(), rig.terminals())
        assertNotNull(rig.session.busyCall())
    }

    /** F3 / T5: a repeated answer tap registers once and starts one wait. */
    @Test fun repeatedAnswerTapRegistersOnce() {
        val rig = Rig()
        rig.answerRegistered()
        assertFalse(rig.session.systemAnswer(rig.offer.getString("callId"), rig.offer.getString("sessionId")))
        assertEquals(1, rig.takeoverWaits())
        assertEquals(1, rig.events.count { it.optString("action") == "incomingCallUnlockRequest" })
    }

    /** S1-c / T7: ending twice, and a wait that fires afterwards, end the call once. */
    @Test fun endingTwiceEndsOnce() {
        val rig = Rig()
        rig.answerRegistered()
        val callId = rig.offer.getString("callId")
        val sessionId = rig.offer.getString("sessionId")
        assertTrue(rig.session.localEnd(callId, sessionId, false))
        assertFalse(rig.session.localEnd(callId, sessionId, false))
        rig.now += 15_000L
        rig.fireTakeoverWait()
        assertEquals(listOf("local_hangup"), rig.terminals())
        assertEquals(1, rig.marks.count { it == "ended:" + callId })
    }

    /** S1-d: once the wait has ended the busy state clears, so a dial prepared at once is not refused as busy. */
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
            rig.now += 15_000L
            rig.fireTakeoverWait()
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
        rig.now = rig.offer.getLong("createdAt") + 60_000L
        rig.laters.first().second()
        assertEquals(listOf("connection_lost"), rig.terminals())
        rig.listens[1]()
        assertEquals(0, rig.accepts())
    }

    @Test fun secondListenArrivingAtDeadlineSendsNoAccept() {
        val rig = Rig()
        rig.answerAndResume()
        rig.listens[0]()
        rig.now = rig.offer.getLong("createdAt") + 60_000L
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
}
