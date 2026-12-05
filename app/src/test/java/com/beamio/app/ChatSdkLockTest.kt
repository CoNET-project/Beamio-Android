package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**: the chat SDK is pinned in app/chat-sdk.lock and the build checks the resolved AAR against it. */
class ChatSdkLockTest {
    private val lock = File("chat-sdk.lock").readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") && it.contains("=") }
        .associate { it.substringBefore("=") to it.substringAfter("=") }

    @Test
    fun lockHasVersionShaAndCommits() {
        assertTrue(lock["chat_sdk_version"]!!.isNotBlank())
        assertTrue(Regex("^[0-9a-f]{64}$").matches(lock["chat_sdk_aar_sha256"]!!))
        assertTrue(Regex("^[0-9a-f]{40}$").matches(lock["chat_sdk_source_commit"]!!))
        assertTrue(Regex("^[0-9a-f]{40}$").matches(lock["chat_sdk_code_commit"]!!))
        assertTrue(lock["chat_sdk_qa"] == "true" || lock["chat_sdk_qa"] == "false")
        // no private path in the lock
        assertFalse(File("chat-sdk.lock").readText().contains("/Users/"))
    }

    @Test
    fun gradleUsesTheLockAndHasNoOldDefault() {
        val g = File("build.gradle.kts").readText()
        assertFalse(g.contains("getOrElse(\"0.2.6\")"))
        assertTrue(g.contains("implementation(\"network.conet:chat:\$chatSdkVersion\")"))
        assertTrue(g.contains("tasks.matching { it.name == \"preBuild\" }.configureEach { dependsOn(verifyChatSdkLock) }"))
        assertTrue(g.contains("if (sha != chatSdkLockedSha)"))
        assertTrue(g.contains("store packaging refused"))
    }

    @Test
    fun theBuiltSdkIsThePinnedOne() {
        // The SDK on the test classpath reports its own version; it must be the locked one.
        assertEquals(lock["chat_sdk_version"]!!.substringBefore('-'), network.conet.chat.BeamioConetChatProtocol.SDK_VERSION)
    }

    /**
     * Pins the internal QA AAR A of the startFromStore(B) F1/F2 fix (SDK 23576356, 2026-12-05), as committed in app/chat-sdk.lock.
     * The method name is kept from the earlier pin so the history stays searchable; the values follow the lock, and the
     * previous pins remain in the lock's history for rollback.
     */
    @Test
    fun lockPinsLocalVoiceV4Candidate() {
        assertEquals("0.2.35-startfromstore-b-fixF1F2-20261205", lock["chat_sdk_version"])
        assertEquals("552611b661b65ef37e2fb3543ac120462837fdc560c29b1a7d4ada2c16ca9422", lock["chat_sdk_aar_sha256"])
        assertEquals("23576356fd1fd822b0235ab24fadf6883be5d8e4", lock["chat_sdk_source_commit"])
        assertEquals("23576356fd1fd822b0235ab24fadf6883be5d8e4", lock["chat_sdk_code_commit"])
        assertEquals("true", lock["chat_sdk_qa"])
    }
}
