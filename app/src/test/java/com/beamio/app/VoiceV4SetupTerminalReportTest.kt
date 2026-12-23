package com.beamio.app

import network.conet.chat.VoiceV4AcceptFactory
import network.conet.chat.nativekey.Eip191Signer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/**
 * Setup failures before the call is active must report one voiceV4Terminal with cause connection_lost.
 * The host never sends voice_end_v1 natively here: the port's endDelivery is reached only through
 * VoiceV4CallRuntime.takeLocalHangup, so a zero count pins that no native sender is used.
 */
class VoiceV4SetupTerminalReportTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private class CalleeRig(private val failListen: Boolean = false) {
        val wire = JSONObject(javaClass.classLoader!!.getResource("voice-v4/vectors/wire/offer-accept.json")!!.readText())
        val offer: JSONObject = wire.getJSONObject("offer")
        val sample: JSONObject = wire.getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val me: String = offer.getString("to")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val events = ArrayList<JSONObject>()
        val listens = ArrayList<() -> Unit>()
        val laters = ArrayList<Pair<Long, () -> Unit>>()
        var endDeliveries = 0
        /** Runs inside the transport factory, before the runtime is created. Tests use it to move the clock. */
        var onTransport: () -> Unit = {}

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
            override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? {
                endDeliveries++
                return null
            }
            override fun media(kind: Int, payload: ByteArray) = Unit
            override fun active() = Unit
            override fun terminal(cause: String) = Unit
            override fun close() = Unit
        }
        private val platform = object : VoiceV4HostSession.Platform {
            override fun account() = me
            override fun event(body: JSONObject) { events.add(body) }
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
            override fun transport(call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean, active: () -> Unit,
                                   terminal: (String) -> Unit): VoiceV4CallRuntime.Port {
                onTransport()
                return port
            }
            override fun sign(account: String, text: String) = BeamioNativeEthSigner.signEip191("22".repeat(32), text)
        }
        private val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        private val acceptArmors =
            sample.getJSONObject("ev").getString("relayArmor") to sample.getJSONObject("eV").getString("relayArmor")
        val session = VoiceV4HostSession(VoiceV4RelayTestFixtures.admission(), ledger, VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger),
            VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next, { acceptArmors }),
            VoiceV4AnswerIntent(ledger, { _, _ -> true }, { _, _ -> "allow" }, {}),
            platform, { now }, { _, _ -> JSONObject() },
            callerRelays = { _, _ ->
                offer.getJSONObject("cv").getString("relayArmor") to offer.getJSONObject("cV").getString("relayArmor")
            })

        fun answerAndResume() {
            check(session.ready(me))
            val body = JSONObject().put("proto", 4).put("callId", offer.getString("callId"))
                .put("sessionId", offer.getString("sessionId")).put("peerAddress", offer.getString("from"))
                .put("to", me).put("offer", offer)
            assertEquals(null, session.incoming(body))
            check(session.systemAnswer(offer.getString("callId"), offer.getString("sessionId")))
            val request = events.last()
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

        fun accepts() = events.count { it.optString("action") == "voiceV4AcceptReady" }
        fun terminals() = events.filter { it.optString("action") == "voiceV4Terminal" }.map { it.getString("cause") }
    }

    internal class CallerRig {
        val wire = JSONObject(javaClass.classLoader!!.getResource("voice-v4/vectors/wire/offer-accept.json")!!.readText())
        val sample: JSONObject = wire.getJSONObject("offer")
        val accept: JSONObject = wire.getJSONObject("accept")
        var now = 1796256001000L
        val me: String = sample.getString("from")
        val peer: String = sample.getString("to")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val events = ArrayList<JSONObject>()
        val laters = ArrayList<Pair<Long, () -> Unit>>()
        val marks = ArrayList<String>()
        var switchAccountOnSign: String? = null
        private var accountOverride: String? = null
        // Four identifiers per offer: the first offer takes a..d, a second offer in the same rig takes 1..4.
        private val ids = listOf("a", "b", "c", "d", "1", "2", "3", "4").map { it.repeat(32) }

        private val offerApi = object : VoiceV4CallerOffer.Api {
            private var prepared = 0
            override fun prepare(sid: String): JSONObject {
                // VoiceV4CallerOffer.create prepares cv then cV for each offer, so the role follows the parity per offer.
                val role = if (prepared++ % 2 == 0) "cv" else "cV"
                return JSONObject().put("ok", true).put("channel", JSONObject(sample.getJSONObject(role).toString())
                    .put("sid", sid).apply { remove("auth") })
            }
            override fun sign(eoa: String, canonical: String): String? {
                switchAccountOnSign?.let { accountOverride = it }
                return Eip191Signer.sign(ByteArray(32) { 0x11 }, canonical.toByteArray(Charsets.UTF_8))
            }
            override fun forget(sid: String) = Unit
        }
        private val calleeApi = object : VoiceV4CalleeAccept.Api {
            override fun prepare(sid: String): JSONObject = error("callee path is not used by this rig")
            override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                                nowMs: Long, notAfter: Long): JSONObject =
                error("callee path is not used by this rig")
            override fun forget(sid: String) = Unit
        }
        private val platform = object : VoiceV4HostSession.Platform {
            override fun account() = accountOverride ?: me
            override fun event(body: JSONObject) { events.add(body) }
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
            override fun transport(call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean, active: () -> Unit,
                                   terminal: (String) -> Unit): VoiceV4CallRuntime.Port =
                error("transport is not reached before an accepted announce")
            override fun sign(account: String, text: String) = BeamioNativeEthSigner.signEip191("22".repeat(32), text)
        }
        private val iterator = ids.iterator()
        private val offerArmors =
            sample.getJSONObject("cv").getString("relayArmor") to sample.getJSONObject("cV").getString("relayArmor")
        val session = VoiceV4HostSession(VoiceV4RelayTestFixtures.admission(), ledger, VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger, offerApi, iterator::next),
            VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, calleeApi, { error("unused") }, { error("unused") }),
            VoiceV4AnswerIntent(ledger, { _, _ -> true }, { _, _ -> "allow" }, {}),
            platform, { now }, { _, _ -> JSONObject() },
            callerRelays = { _, _ -> offerArmors })

        fun terminals() = events.filter { it.optString("action") == "voiceV4Terminal" }.map { it.getString("cause") }
    }

    /** Setup timeout, accept announced, runtime installed, not active: the retained deadline timer reports. */
    @Test fun setupTimeoutAfterAcceptAnnouncedReportsConnectionLostOnce() {
        val rig = CalleeRig()
        rig.answerAndResume()
        rig.listens[0]()
        rig.listens[1]()
        assertEquals(1, rig.accepts())
        rig.now = rig.offer.getLong("createdAt") + 60_000L
        rig.laters.first().second()
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(0, rig.endDeliveries)
    }

    /** Accept built, but the own relay listen is refused: runtime start fails and the host reports at start. */
    @Test fun listenRefusedBeforeActiveReportsConnectionLostOnce() {
        val rig = CalleeRig(failListen = true)
        rig.answerAndResume()
        assertEquals(0, rig.accepts())
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(0, rig.endDeliveries)
    }

    /** Runtime installed and not active; the liveness tick runs after the deadline and reports. */
    @Test fun livenessTickAfterDeadlineReportsConnectionLostOnce() {
        val rig = CalleeRig()
        rig.answerAndResume()
        rig.now = rig.offer.getLong("createdAt") + 60_000L
        rig.laters.last().second()
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(0, rig.endDeliveries)
    }

    /** The clock passes the deadline inside the transport factory: the install guard reports, runtime never installed. */
    @Test fun installGuardAfterDeadlineReportsConnectionLostOnce() {
        val rig = CalleeRig()
        rig.onTransport = { rig.now = rig.offer.getLong("createdAt") + 60_000L }
        rig.answerAndResume()
        assertEquals(listOf("connection_lost"), rig.terminals())
        assertEquals(0, rig.endDeliveries)
    }

    /**
     * Caller: the callee's accept fails the bridge check (acceptReceived refuses, the call is not ended at once).
     * The retained deadline timer reports connection_lost exactly once.
     */
    @Test fun refusedCallerAcceptReportsConnectionLostOnceAtDeadline() {
        val rig = CallerRig()
        check(rig.session.ready(rig.me))
        val created = rig.session.createOffer(1L, JSONObject().put("eoa", rig.me).put("to", rig.peer))
        assertEquals(created.toString(), true, created.opt("ok"))
        val offer = created.getJSONObject("result").getJSONObject("offer")
        val args = JSONObject().put("eoa", rig.me).put("callId", offer.getString("callId"))
            .put("sessionId", offer.getString("sessionId")).put("generation", created.getString("generation"))
            .put("offer", offer).put("accept", rig.accept)
        val ack = rig.session.command("voiceV4AcceptReceived", 2L, args)
        assertEquals(ack.toString(), false, ack.opt("ok"))
        rig.now += 120_000L
        rig.laters.first().second()
        assertEquals(listOf("connection_lost"), rig.terminals())
    }

    /**
     * Caller: the account changes while the offer is being signed, so the refusal branch of createOffer ends the call
     * and reports the end to the SDK mark.
     */
    @Test fun offerRefusedWhenAccountChangesWhileSigningIsMarkedEnded() {
        val rig = CallerRig()
        check(rig.session.ready(rig.me))
        rig.switchAccountOnSign = "0x" + "9".repeat(40)
        val created = rig.session.createOffer(1L, JSONObject().put("eoa", rig.me).put("to", rig.peer))
        assertEquals(created.toString(), false, created.opt("ok"))
        assertEquals(listOf("ended"), rig.marks.map { it.substringBefore(":") })
    }

    private fun CallerRig.terminals(): List<String> =
        events.filter { it.optString("action") == "voiceV4Terminal" }.map { it.getString("cause") }

    /** The offer of an outgoing call the host holds, created the way the page creates it. */
    private fun heldOutgoing(rig: CallerRig): JSONObject {
        check(rig.session.ready(rig.me))
        val created = rig.session.createOffer(1L, JSONObject().put("eoa", rig.me).put("to", rig.peer))
        assertEquals(created.toString(), true, created.opt("ok"))
        return created.getJSONObject("result").getJSONObject("offer")
    }

    /** A startSystemCall body for [offer]. Without a prepareId the handoff is incomplete and the dial is refused. */
    private fun dialArgs(offer: JSONObject, withPrepareId: Boolean): JSONObject {
        val args = JSONObject().put("dialerProto", 4).put("displayName", "Peer")
            .put("callId", offer.getString("callId")).put("sessionId", offer.getString("sessionId"))
            .put("peerAddress", offer.getString("to")).put("offerCreatedAt", offer.getLong("createdAt"))
            .put("dialId", "dial-1").put("offer", offer)
        if (withPrepareId) args.put("prepareId", "prepare-1")
        return args
    }

    /**
     * G2 / U1: a V4 dial whose handoff fails before the system dialer starts ends the held call once, through the
     * existing local end. A new offer is then not refused as busy.
     */
    @Test fun failedDialHandoffReleasesTheHeldOutgoingCall() {
        val rig = CallerRig()
        val offer = heldOutgoing(rig)
        assertEquals("missing_handoff_field", rig.session.dial(dialArgs(offer, withPrepareId = false)))
        assertNull(rig.session.busyCall())
        assertEquals(listOf("local_hangup"), rig.terminals())
        assertEquals(listOf("ended:" + offer.getString("callId")), rig.marks)
        val again = rig.session.createOffer(2L, JSONObject().put("eoa", rig.me).put("to", rig.peer))
        assertEquals(again.toString(), true, again.opt("ok"))
    }

    /** G3 / U2: a failed dial for an offer that is not the held call is refused as stale, and the held call stays. */
    @Test fun failedDialForAnotherOfferLeavesTheHeldCall() {
        val rig = CallerRig()
        val offer = heldOutgoing(rig)
        val other = JSONObject(offer.toString()).put("callId", "e".repeat(32))
        assertEquals("stale_generation", rig.session.dial(dialArgs(other, withPrepareId = false)))
        assertEquals(offer.getString("callId"), rig.session.busyCall()?.callId)
        assertEquals(emptyList<String>(), rig.terminals())
    }

    /** G4 / U4: after the release, the page's own end of the same call sends no second terminal event. */
    @Test fun endAfterReleaseSendsNoSecondTerminal() {
        val rig = CallerRig()
        val offer = heldOutgoing(rig)
        rig.session.dial(dialArgs(offer, withPrepareId = false))
        assertFalse(rig.session.localEnd(offer.getString("callId"), offer.getString("sessionId"), beforeConnectOnly = false))
        assertEquals(listOf("local_hangup"), rig.terminals())
    }
}
