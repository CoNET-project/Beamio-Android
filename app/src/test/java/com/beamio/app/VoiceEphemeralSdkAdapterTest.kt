package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VoiceEphemeralSdkAdapterTest {
    private val sid = "1".repeat(32)
    private fun channel() = JSONObject()
        .put("sid", sid).put("key", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 1 }))
        .put("wk", java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 2 }))
        .put("temp", "0x" + "a".repeat(40)).put("tempPgpFpr", "")

    @Test fun duplicatePrepareAndForgetAfterCall() {
        val erased = AtomicInteger()
        val api = object : VoiceEphemeralSdkAdapter.Api {
            override fun prepare(role: String, sid: String, needPgp: Boolean) = JSONObject().put("ok", true).put("channel", channel())
            override fun forget(sid: String) = JSONObject().put("ok", true).also { erased.incrementAndGet() }
            override fun tempSig(sid: String, text: String) = JSONObject().put("ok", true).put("sig", "0x" + "1".repeat(130))
            override fun decryptInner(sid: String, armor: String) = JSONObject().put("ok", true).put("plaintext", "x")
        }
        val adapter = VoiceEphemeralSdkAdapter(api)
        assertTrue(adapter.prepare("caller", sid, false).getBoolean("ok"))
        assertEquals("bad_request", adapter.prepare("caller", sid, false).getString("error"))
        assertTrue(adapter.tempSig(sid, "message").getBoolean("ok"))
        assertTrue(adapter.forget(sid).getBoolean("ok"))
        assertTrue(adapter.forget("f".repeat(32)).getBoolean("ok"))
        assertEquals("unknown_sid", adapter.decryptInner(sid, "armor").getString("error"))
        assertEquals(1, erased.get())
    }

    @Test fun timedOutPrepareErasesLateKey() {
        val release = CountDownLatch(1)
        val erased = CountDownLatch(1)
        val api = object : VoiceEphemeralSdkAdapter.Api {
            override fun prepare(role: String, sid: String, needPgp: Boolean): JSONObject {
                release.await(2, TimeUnit.SECONDS)
                return JSONObject().put("ok", true).put("channel", channel())
            }
            override fun forget(sid: String) = JSONObject().put("ok", true).also { erased.countDown() }
            override fun tempSig(sid: String, text: String) = JSONObject().put("ok", false).put("error", "unknown_sid")
            override fun decryptInner(sid: String, armor: String) = JSONObject().put("ok", false).put("error", "unknown_sid")
        }
        val adapter = VoiceEphemeralSdkAdapter(api, 20)
        assertEquals("timeout", adapter.prepare("caller", sid, true).getString("error"))
        assertEquals("bad_request", adapter.prepare("caller", sid, true).getString("error"))
        release.countDown()
        assertTrue(erased.await(2, TimeUnit.SECONDS))
        assertEquals("unknown_sid", adapter.tempSig(sid, "x").getString("error"))
    }
}
