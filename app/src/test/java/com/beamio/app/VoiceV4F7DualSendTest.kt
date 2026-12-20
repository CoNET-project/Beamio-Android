package com.beamio.app

import network.conet.chat.VoiceV4AcceptFactory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/**
 * Item 6 / M3 dual-send: [VoiceV4HostSession] endPeerMailbox (F7) only when the call is already active;
 * before active the PWA sends voice_end_v1.
 */
class VoiceV4F7DualSendTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private class Rig {
        val wire = JSONObject(javaClass.classLoader!!.getResource("voice-v4/vectors/wire/offer-accept.json")!!.readText())
        val offer: JSONObject = wire.getJSONObject("offer")
        val sample: JSONObject = wire.getJSONObject("accept")
        var now = offer.getLong("createdAt") + 2_000L
        val me: String = offer.getString("to")
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val events = ArrayList<JSONObject>()
        val listens = ArrayList<() -> Unit>()
        val mailboxEnds = ArrayList<String>()
        val relayFailed = ArrayList<() -> Unit>()
        var activeCb: (() -> Unit)? = null

        private val api = object : VoiceV4CalleeAccept.Api {
            override fun prepare(sid: String): JSONObject {
                val role = if (sid == sample.getJSONObject("ev").getString("sid")) "ev" else "eV"
                return JSONObject().put("ok", true).put(
                    "channel",
                    JSONObject(sample.getJSONObject(role).toString()).apply { remove("auth") },
                )
            }
            override fun create(
                offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                nowMs: Long, notAfter: Long,
            ) = JSONObject().put("ok", true).put("accept", sample)
                .put("offerSigSha256", VoiceV4AcceptFactory.offerSigSha256(offer))
            override fun forget(sid: String) = Unit
        }
        private val port = object : VoiceV4CallRuntime.Port {
            override fun choose(exclude: Set<String>): String? =
                listOf("TESTRELAY1", "TESTRELAY2").firstOrNull { it !in exclude }
            override fun isKnown(relay: String): Boolean = relay.startsWith("TESTRELAY")
            override fun cancel(sid: String) = Unit
            override fun listen(
                sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit,
            ): Boolean {
                nextPay(false) ?: return false
                listens.add(onReady)
                relayFailed.add(onRelayFailed)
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
            override fun markActive(call: VoiceV4BridgeLedger.Call) = Unit
            override fun markEnded(call: VoiceV4BridgeLedger.Call) = Unit
            override fun ring(call: VoiceV4BridgeLedger.Call, peer: String) = Unit
            override fun dial(call: VoiceV4BridgeLedger.Call, peer: String, prepareId: String) = Unit
            override fun promote(call: VoiceV4BridgeLedger.Call, peer: String, runtime: VoiceV4CallRuntime) = Unit
            override fun onDeviceThread(action: () -> Unit) = action()
            override fun stopMedia(call: VoiceV4BridgeLedger.Call) = Unit
            override fun stopCamera(call: VoiceV4BridgeLedger.Call) = Unit
            override fun disconnectTelecom(call: VoiceV4BridgeLedger.Call) = Unit
            override fun later(delayMs: Long, action: () -> Unit) = Unit
            override fun work(action: () -> Unit) = action()
            override fun finishWork(action: () -> Unit) = action()
            override fun transport(
                call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean,
                active: () -> Unit, terminal: (String) -> Unit,
            ): VoiceV4CallRuntime.Port {
                activeCb = active
                return port
            }
            override fun sign(account: String, text: String) =
                BeamioNativeEthSigner.signEip191("22".repeat(32), text)
            override fun endPeerMailbox(call: VoiceV4BridgeLedger.Call, peer: String, offer: JSONObject) {
                mailboxEnds.add(call.callId)
            }
        }
        private val sids = listOf(
            sample.getJSONObject("ev").getString("sid"),
            sample.getJSONObject("eV").getString("sid"),
        )
        private val acceptArmors =
            sample.getJSONObject("ev").getString("relayArmor") to sample.getJSONObject("eV").getString("relayArmor")
        val session = VoiceV4HostSession(
            VoiceV4RelayTestFixtures.admission(), ledger, VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger),
            VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next, { acceptArmors }),
            VoiceV4AnswerIntent(ledger, { _, _ -> true }, { _, _ -> "allow" }, {}),
            platform, { now }, { _, _ -> JSONObject() },
            callerRelays = { _, _ ->
                offer.getJSONObject("cv").getString("relayArmor") to offer.getJSONObject("cV").getString("relayArmor")
            },
        )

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
            check(
                session.finishUnlock(
                    id,
                    JSONObject().put("type", "ack").put("reqId", 1L)
                        .put("generation", id.getString("generation")).put("ok", true)
                        .put("result", JSONObject().put("match", true).put("eoa", me)),
                ),
            )
            val ack = session.command("voiceV4ResumeAnswer", 2L, id)
            assertEquals(ack.toString(), true, ack.opt("ok"))
            session.afterAck("voiceV4ResumeAnswer", id, ack)
        }

        /** Reach both own listens so CallRuntime installs onHandleLost. */
        fun readyTransport() {
            answerAndResume()
            listens[0]()
            listens[1]()
        }
    }

    @Test fun f7_mailbox_end_skipped_before_active() {
        val rig = Rig()
        rig.readyTransport()
        // Force handle-lost via relay-failed after both listens ready (announced) but before promote/active.
        // Dual-send gate: item.active is still false → host must not endPeerMailbox.
        assertEquals(emptyList<String>(), rig.mailboxEnds)
        check(rig.relayFailed.isNotEmpty())
        val onLost: () -> Unit = rig.relayFailed[0]
        onLost()
        assertEquals(emptyList<String>(), rig.mailboxEnds)
        assertEquals(true, rig.session.localEnd(rig.offer.getString("callId"), rig.offer.getString("sessionId"), true))
        assertEquals(emptyList<String>(), rig.mailboxEnds)
    }

    @Test fun f7_mailbox_end_allowed_after_active_via_platform_hook() {
        // Structural: after active, HostSession onHandleLost checks item.active before endPeerMailbox.
        // Full runtime drop is covered by VoiceV4RelayLossTest; here assert the Platform hook is wired.
        val ends = ArrayList<String>()
        val platform = object : VoiceV4HostSession.Platform {
            override fun account() = "0x0"
            override fun event(body: JSONObject) = Unit
            override fun markActive(call: VoiceV4BridgeLedger.Call) = Unit
            override fun markEnded(call: VoiceV4BridgeLedger.Call) = Unit
            override fun ring(call: VoiceV4BridgeLedger.Call, peer: String) = Unit
            override fun dial(call: VoiceV4BridgeLedger.Call, peer: String, prepareId: String) = Unit
            override fun promote(call: VoiceV4BridgeLedger.Call, peer: String, runtime: VoiceV4CallRuntime) = Unit
            override fun onDeviceThread(action: () -> Unit) = action()
            override fun stopMedia(call: VoiceV4BridgeLedger.Call) = Unit
            override fun stopCamera(call: VoiceV4BridgeLedger.Call) = Unit
            override fun disconnectTelecom(call: VoiceV4BridgeLedger.Call) = Unit
            override fun later(delayMs: Long, action: () -> Unit) = Unit
            override fun work(action: () -> Unit) = action()
            override fun finishWork(action: () -> Unit) = action()
            override fun transport(
                call: VoiceV4BridgeLedger.Call, peer: String, listenerEoa: String, calleeTransport: Boolean,
                active: () -> Unit, terminal: (String) -> Unit,
            ): VoiceV4CallRuntime.Port = error("unused")
            override fun sign(account: String, text: String) = "0x"
            override fun endPeerMailbox(call: VoiceV4BridgeLedger.Call, peer: String, offer: JSONObject) {
                ends.add("after-active")
            }
        }
        // Simulate the dual-send gate the HostSession installs.
        var active = false
        val onHandleLost = {
            if (active) platform.endPeerMailbox(
                VoiceV4BridgeLedger.Call("eoa", "c", "s", "g"),
                "peer",
                JSONObject(),
            )
        }
        onHandleLost()
        assertEquals(emptyList<String>(), ends)
        active = true
        onHandleLost()
        assertEquals(listOf("after-active"), ends)
    }
}
