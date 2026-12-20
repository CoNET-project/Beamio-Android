package com.beamio.app

import network.conet.chat.VoiceV4Wire
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** Items 3–4: local listen pay (no accept `*_pay`) and P13 resign (+172500s). */
class VoiceV4ListenPayTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()
    private val caller = "0x19e7e376e7c213b7e7e7e46cc70a5dd086daff2a"
    private val callee = "0x1563915e194d8cfba1943570603f7606a3115508"
    private val callerKey = "11".repeat(32)
    private val calleeKey = "22".repeat(32)

    private fun channel(temp: String) = JSONObject()
        .put("sid", "11111111111111111111111111111111")
        .put("temp", temp)
        .put("wk", "BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQU=")

    @Test fun first_listen_notAfter_is_floor_offer_expiresAt() {
        val expiresAt = 1_796_256_900_000L
        assertEquals(1_796_256_900L, VoiceV4ListenPay.firstNotAfterSec(expiresAt))
        val temp = "0x5cbdd86a2fa8dc4bddd8a8f69dba48572eec07fb"
        val pay = checkNotNull(VoiceV4ListenPay.forListen(
            "cv", channel(temp), expiresAt, caller,
            { BeamioNativeEthSigner.signEip191(callerKey, it) }, reconnect = false, nowMs = 1_796_256_002_000L))
        assertEquals(1_796_256_900L, pay.getLong("notAfter"))
        assertEquals(temp, pay.getString("temp"))
        assertEquals("cv", pay.getString("role"))
        assertFalse(pay.has("payer"))
        assertEquals(caller, VoiceV4Wire.recover(VoiceV4Wire.payCanonical(pay), pay.getString("sig")))
    }

    @Test fun p13_resign_notAfter_is_now_plus_172500() {
        val nowMs = 1_796_257_200_000L
        assertEquals(172_500L, VoiceV4ListenPay.RESIGN_VALID_SEC)
        assertEquals(1_796_429_700L, VoiceV4ListenPay.resignNotAfterSec(nowMs))
        val temp = "0xe1fae9b4fab2f5726677ecfa912d96b0b683e6a9"
        val pay = checkNotNull(VoiceV4ListenPay.forListen(
            "ev", channel(temp), offerExpiresAtMs = 1_796_256_900_000L, callee,
            { BeamioNativeEthSigner.signEip191(calleeKey, it) }, reconnect = true, nowMs = nowMs))
        assertEquals(1_796_429_700L, pay.getLong("notAfter"))
        assertTrue(pay.getLong("notAfter") > 1_796_256_900L)
        assertEquals(callee, VoiceV4Wire.recover(VoiceV4Wire.payCanonical(pay), pay.getString("sig")))
    }

    @Test fun runtime_openListen_does_not_read_accept_pay() {
        val wire = JSONObject(checkNotNull(javaClass.classLoader
            ?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())
        val offer = wire.getJSONObject("offer")
        val accept = wire.getJSONObject("accept")
        for (k in listOf("cv_pay", "cV_pay", "ev_pay", "eV_pay")) assertFalse(accept.has(k))
        val pays = ArrayList<JSONObject>()
        val port = object : VoiceV4CallRuntime.Port {
            override fun choose(exclude: Set<String>) = listOf("TESTRELAY1", "TESTRELAY2").firstOrNull { it !in exclude }
            override fun isKnown(relay: String) = true
            override fun listen(sid: String, relay: String, channel: JSONObject, nextPay: (Boolean) -> JSONObject?,
                                onReady: () -> Unit, onDrop: () -> Unit, onRelayFailed: () -> Unit,
                                onBlob: (ByteArray) -> Unit): Boolean {
                val pay = nextPay(false) ?: return false
                pays.add(pay)
                onReady()
                return true
            }
            override fun cancel(sid: String) = Unit
            override fun send(sid: String, relay: String, literal: ByteArray) = VoiceV4RelayReply.Accepted
            override fun endDelivery(sid: String, relay: String): ((ByteArray) -> Unit)? = null
            override fun media(kind: Int, payload: ByteArray) = Unit
            override fun active() = Unit
            override fun terminal(cause: String) = Unit
            override fun close() = Unit
        }
        val now = offer.getLong("createdAt") + 2_000L
        val runtime = checkNotNull(VoiceV4CallRuntime.create(
            offer, accept, offer.getString("from"), now, offer.getLong("createdAt"), port,
            { BeamioNativeEthSigner.signEip191(callerKey, it) }, { now }, admission = VoiceV4RelayTestFixtures.admission(), readySender = VoiceV4RelayTestFixtures.inlineReadySender))
        assertTrue(runtime.start(now))
        assertEquals(2, pays.size)
        pays.forEach {
            assertFalse(it.has("payer"))
            assertEquals(offer.getLong("expiresAt") / 1000L, it.getLong("notAfter"))
            assertEquals(caller, VoiceV4Wire.recover(VoiceV4Wire.payCanonical(it), it.getString("sig")))
        }
    }

    @Test fun unsigned_with_payer_or_sig_rejected() {
        val bad = VoiceV4ListenPay.unsigned("cv", "0x5cbdd86a2fa8dc4bddd8a8f69dba48572eec07fb", 1L)
            .put("payer", caller)
        assertNull(VoiceV4ListenPay.sign(bad, caller) { BeamioNativeEthSigner.signEip191(callerKey, it) })
        assertNotNull(VoiceV4ListenPay.sign(
            VoiceV4ListenPay.unsigned("cv", "0x5cbdd86a2fa8dc4bddd8a8f69dba48572eec07fb", 1L),
            caller) { BeamioNativeEthSigner.signEip191(callerKey, it) })
    }
}
