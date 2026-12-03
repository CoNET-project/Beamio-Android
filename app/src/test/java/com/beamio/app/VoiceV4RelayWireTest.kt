package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceV4RelayWireTest {
    private val wire by lazy { JSONObject(checkNotNull(javaClass.classLoader
        ?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json")).bufferedReader().readText()) }

    @Test fun listenUsesSdkTempSignerAndAddsPayerOnlyToRelayCommand() {
        val accept = wire.getJSONObject("accept")
        val ev = accept.getJSONObject("ev")
        val pay = accept.getJSONObject("ev_pay")
        val before = accept.toString()
        val command = checkNotNull(VoiceV4RelayWire.listenCommand(ev, pay, accept.getString("from"),
            "ABCDEF0123456789", 1796256002L) { _, text -> BeamioNativeEthSigner.signEip191("55".repeat(32), text) })
        assertEquals("voice_listen", command.getString("command"))
        assertEquals(3, command.getInt("v"))
        assertEquals(ev.getString("sid"), command.getString("sessionId"))
        assertEquals(accept.getString("from"), command.getJSONObject("pay").getString("payer"))
        assertFalse(pay.has("payer"))
        assertEquals(before, accept.toString())
        val canonical = VoiceV4RelayWire.listenCanonical(ev.getString("sid"), ev.getString("wk"),
            "ABCDEF0123456789", 1796256002L)
        assertTrue(BeamioNativeEthSigner.signedBy(canonical, command.getString("tempSig"), ev.getString("temp")))
    }

    @Test fun signerFailureCannotBecomeEmptySignatureOrSuccess() {
        val accept = wire.getJSONObject("accept")
        assertNull(VoiceV4RelayWire.listenCommand(accept.getJSONObject("ev"), accept.getJSONObject("ev_pay"),
            accept.getString("from"), "ABCDEF0123456789", 1796256002L) { _, _ -> null })
    }
}
