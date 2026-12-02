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
     * The HA V4 r2 branch uses a local, QA-only AAR. The preceding formal 0.2.33 lock is
     * preserved in this branch's parent commit for rollback.
     */
    @Test
    fun lockPinsLocalVoiceV4Candidate() {
        assertEquals("0.2.34-v4-ha-r2", lock["chat_sdk_version"])
        assertEquals("b62b67d84650f907201253d4663dc5ed837efeaa3d37a65083f478dd3ffb4d1f", lock["chat_sdk_aar_sha256"])
        assertEquals("df28e88c9a5da5a381f3f92c11a9009c414c9d29", lock["chat_sdk_source_commit"])
        assertEquals(lock["chat_sdk_source_commit"], lock["chat_sdk_code_commit"])
        assertEquals("true", lock["chat_sdk_qa"])
    }
}
