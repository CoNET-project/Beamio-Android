package com.beamio.app.nativekey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The shell refusal reply echoes the page's requestId only when the request carried one. */
class ShellRefusalRequestIdTest {

    @Test
    fun echoesRequestIdWhenRequestCarriesIt() {
        val r = ShellNoKeyGate.refusalReply("postPgpCiphertext", "no_key", """{"requestId":"rq-17","data":"x"}""")
        assertEquals("rq-17", r.getString("requestId"))
    }

    @Test
    fun keepsActionOkErrorUnchanged() {
        val r = ShellNoKeyGate.refusalReply("postPgpCiphertext", "no_key", """{"requestId":"rq-17"}""")
        assertEquals("postPgpCiphertext", r.getString("action"))
        assertFalse(r.getBoolean("ok"))
        assertEquals("no_key", r.getString("error"))
    }

    @Test
    fun noRequestIdKeysWhenRequestHasNone() {
        val r = ShellNoKeyGate.refusalReply("postPgpCiphertext", "not_ready", """{"data":"x"}""")
        assertFalse(r.has("requestId"))
        assertEquals(setOf("action", "ok", "error"), r.keys().asSequence().toSet())
    }

    @Test
    fun emptyOrMalformedPayloadAddsNothing() {
        assertFalse(ShellNoKeyGate.refusalReply("startSystemCall", "no_key", "").has("requestId"))
        assertFalse(ShellNoKeyGate.refusalReply("startSystemCall", "no_key", "{not json").has("requestId"))
    }

    @Test
    fun blankRequestIdIsNotEchoed() {
        assertFalse(ShellNoKeyGate.refusalReply("postPgpCiphertext", "no_key", """{"requestId":""}""").has("requestId"))
    }

    /** Source shape: only postPgpCiphertext passes its payload; the other gated entries keep the one-argument call. */
    @Test
    fun onlyPostPgpCiphertextPassesPayload() {
        val src = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        assertTrue(src.contains("open fun postPgpCiphertext(json: String) {\n            if (shellNoKey(\"postPgpCiphertext\", json)) return"))
        assertFalse(src.contains("shellNoKey(\"startSystemCall\", "))
    }
}
