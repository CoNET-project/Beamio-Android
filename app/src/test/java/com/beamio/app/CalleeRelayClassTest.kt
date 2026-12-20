package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/**
 * Host-internal cases that need the relay-announce API (added with the change). Kept apart from [RelayAnnounceTest] so that
 * the source-wiring cases compile against the start commit.
 */
class CalleeRelayClassTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()

    private val wire by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText()) }
    private val acceptArmors by lazy {
        val a = wire.getJSONObject("accept")
        a.getJSONObject("ev").getString("relayArmor") to a.getJSONObject("eV").getString("relayArmor")
    }

    /** SDK `relay` is classed as host `channel` for internal use only. Other codes pass through unchanged. */
    @Test fun b6_relay_class_is_host_channel_only() {
        assertEquals("channel", VoiceV4RelayErrorClass.hostClass("relay"))
        assertEquals("keygen_failed", VoiceV4RelayErrorClass.hostClass("keygen_failed"))
        assertNull(VoiceV4RelayErrorClass.hostClass(null))
    }

    /** A failed SDK create classes its `relay` error as `channel` and emits no voiceV4AcceptReady (build returns null). */
    @Test fun b6_relay_error_is_host_channel_no_accept() {
        val offer = wire.getJSONObject("offer")
        val sample = wire.getJSONObject("accept")
        val now = offer.getLong("createdAt") + 2_000L
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val callee = offer.getString("to")
        ledger.setRuntimeReady(callee, true)
        val call = checkNotNull(ledger.openCallee(callee, offer, now))
        val sids = listOf(sample.getJSONObject("ev").getString("sid"), sample.getJSONObject("eV").getString("sid"))
        val api = RelayFailingApi(sample)
        val coordinator = VoiceV4CalleeAccept(VoiceV4RelayTestFixtures.admission(), ledger, api, sids.iterator()::next, { acceptArmors })
        assertNull(coordinator.build(call, now) { true })
        assertEquals(1, api.created)
        assertEquals("channel", coordinator.lastFailureClass)
    }

    /**
     * B6 §5.2: a listen that cannot open never reports voice_ready, so the both-listens callback stays silent and the
     * callee's accept is never released. The second listen here fails to open.
     */
    @Test fun b6_failed_listen_never_releases_the_accept() {
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val t = offer.getLong("createdAt") + 2_000L
        var listens = 0
        val terminals = ArrayList<String>()
        val port = object : VoiceV4CallRuntime.Port {
            override fun choose(exclude: Set<String>): String? = listOf("TESTRELAY1", "TESTRELAY2").firstOrNull { it !in exclude }
            override fun isKnown(relay: String): Boolean = relay.startsWith("TESTRELAY")
            override fun cancel(sid: String) = Unit
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
                if (nextPay(false) == null) return false
                return ++listens == 1
            }
            override fun send(sid: String, relay: String, literal: ByteArray) = VoiceV4RelayReply.TargetMissing
            override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = null
            override fun media(kind: Int, payload: ByteArray) = Unit
            override fun active() = Unit
            override fun terminal(cause: String) { terminals.add(cause) }
            override fun close() = Unit
        }
        var fired = 0
        val runtime = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), t, offer.getLong("createdAt"),
            port, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { t }, onOwnListensReady = { fired++ }, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertEquals(false, runtime.start(t))
        // Before the accept is sent the callee may re-choose a relay (relay announce 5.2): the second own listen fails,
        // then TESTRELAY1 and TESTRELAY2 are tried in turn and no candidate is left. The accept is never released.
        assertEquals(4, listens)
        assertEquals(0, fired)
        assertEquals(listOf("connection_lost"), terminals)
    }

    /** The runtime's both-listens callback fires exactly once, after the second own listen reports ready. */
    @Test fun b6_listens_callback_fires_once_after_both() {
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        val t = offer.getLong("createdAt") + 2_000L
        val pending = HashMap<String, () -> Unit>()
        val sids = ArrayList<String>()
        val port = object : VoiceV4CallRuntime.Port {
            override fun choose(exclude: Set<String>): String? = listOf("TESTRELAY1", "TESTRELAY2").firstOrNull { it !in exclude }
            override fun isKnown(relay: String): Boolean = relay.startsWith("TESTRELAY")
            override fun cancel(sid: String) = Unit
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit, onBlob: (ByteArray) -> Unit): Boolean {
            val pay = nextPay(false) ?: return false
                sids.add(sid); pending[sid] = onReady; return true
            }
            override fun send(sid: String, relay: String, literal: ByteArray) = VoiceV4RelayReply.TargetMissing
            override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = null
            override fun media(kind: Int, payload: ByteArray) = Unit
            override fun active() = Unit
            override fun terminal(cause: String) = Unit
            override fun close() = Unit
        }
        var fired = 0
        val runtime = checkNotNull(VoiceV4CallRuntime.create(offer, accept, offer.getString("to"), t, offer.getLong("createdAt"),
            port, { BeamioNativeEthSigner.signEip191("22".repeat(32), it) }, { t }, onOwnListensReady = { fired++ }, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertEquals(true, runtime.start(t))
        pending.getValue(sids[0]).invoke()
        assertEquals(0, fired)
        pending.getValue(sids[1]).invoke()
        assertEquals(1, fired)
        pending.getValue(sids[1]).invoke()
        assertEquals(1, fired)
    }

    private class RelayFailingApi(private val sample: JSONObject) : VoiceV4CalleeAccept.Api {
        var created = 0
        override fun prepare(sid: String): JSONObject {
            val role = if (sid == sample.getJSONObject("ev").getString("sid")) "ev" else "eV"
            return JSONObject().put("ok", true).put("channel", JSONObject(sample.getJSONObject(role).toString()).apply {
                remove("auth")
            })
        }
        override fun create(offer: JSONObject, ev: JSONObject, eV: JSONObject, evRelay: String, eVRelay: String,
                            nowMs: Long, notAfter: Long): JSONObject {
            created++
            return JSONObject().put("ok", false).put("error", "relay")
        }
        override fun forget(sid: String) = Unit
    }
}
