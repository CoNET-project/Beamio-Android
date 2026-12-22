package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** H43: who may answer natively, and the one post of the accept native built. */
class VoiceV4NativeAcceptTest {
    private val me = "0x1111111111111111111111111111111111111111"
    private val caller = "0x2222222222222222222222222222222222222222"

    private fun offer() = JSONObject().put("callId", "a".repeat(32)).put("sessionId", "b".repeat(32))
        .put("from", caller).put("to", me).put("cv", JSONObject().put("tempPgpArmor", "CV-ARMOR"))

    private fun accept() = JSONObject().put("type", "voice_call_accept_v1").put("proto", 4)
        .put("callId", "a".repeat(32)).put("sessionId", "b".repeat(32)).put("from", me).put("to", caller)

    private class Posts(var fingerprint: Boolean = true, var owner: String, var succeedAt: Int = 1) {
        val delivered = ArrayList<String>()
        val encrypted = ArrayList<Pair<String, String>>()
        val pauses = ArrayList<Long>()
        var resolved = 0
        val sender = VoiceV4NativeAcceptSender(
            resolveMaterial = { resolved += 1; VoiceV4RingingMaterial(owner, "USER-PGP", "ROUTE-PGP") },
            fingerprintMatches = { fingerprint },
            encryptInner = { plain, armor -> encrypted.add(plain to armor); "-----BEGIN PGP MESSAGE-----\nx" },
            deliver = { armor, _ -> delivered.add(armor); delivered.size >= succeedAt },
            pause = { pauses.add(it) },
        )
    }

    @Test fun onlyAHiddenOrLockedDeviceAnswersNatively() {
        assertFalse(VoiceV4NativeAccept.allowed(uiVisible = true) { false })
        assertTrue(VoiceV4NativeAccept.allowed(uiVisible = true) { true })
        assertTrue(VoiceV4NativeAccept.allowed(uiVisible = false) { false })
        assertTrue(VoiceV4NativeAccept.allowed(uiVisible = false) { true })
        assertFalse(VoiceV4NativeAccept.allowed(uiVisible = true) { error("unreadable") })
    }

    @Test fun theAcceptIsEncryptedToTheCvKeyAndPostedOnce() {
        val posts = Posts(owner = me)
        assertTrue(posts.sender.send(me, offer(), accept()) { true })
        assertFalse("one send run per call", posts.sender.send(me, offer(), accept()) { true })
        assertEquals(1, posts.delivered.size)
        assertEquals("CV-ARMOR", posts.encrypted.single().second)
        assertEquals("voice_call_accept_v1", JSONObject(posts.encrypted.single().first).getString("type"))
    }

    @Test fun anAcceptOfAnotherAccountOrCallIsNeverPosted() {
        val cases = listOf(
            accept().put("from", caller), accept().put("to", me), accept().put("callId", "c".repeat(32)),
            accept().put("sessionId", "c".repeat(32)), accept().put("type", "voice_call_reject_v1"), accept().put("proto", 3),
        )
        for (bad in cases) {
            val posts = Posts(owner = me)
            assertFalse(bad.toString(), posts.sender.send(me, offer(), bad) { true })
            assertEquals(0, posts.resolved)
            assertEquals(0, posts.delivered.size)
        }
        val foreign = Posts(owner = me)
        assertFalse(foreign.sender.send(caller, offer(), accept()) { true })
        assertEquals(0, foreign.delivered.size)
    }

    @Test fun unmatchedKeyOrRouteOwnerPostsNothing() {
        val key = Posts(owner = me, fingerprint = false)
        assertFalse(key.sender.send(me, offer(), accept()) { true })
        assertEquals(0, key.delivered.size)
        val route = Posts(owner = caller)
        assertFalse(route.sender.send(me, offer(), accept()) { true })
        assertEquals(0, route.delivered.size)
    }

    @Test fun retriesReuseOneCiphertextAndStopWhenTheCallEnds() {
        val failing = Posts(owner = me, succeedAt = 99)
        assertFalse(failing.sender.send(me, offer(), accept()) { true })
        assertEquals(4, failing.delivered.size)
        assertEquals(1, failing.encrypted.size)
        assertEquals(listOf(500L, 1_000L, 2_000L), failing.pauses)
        val ended = Posts(owner = me, succeedAt = 99)
        assertFalse(ended.sender.send(me, offer(), accept()) { ended.delivered.size < 2 })
        assertEquals(2, ended.delivered.size)
    }
}
