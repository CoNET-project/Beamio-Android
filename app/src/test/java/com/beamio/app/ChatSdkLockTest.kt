package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**: the chat SDK is pinned in app/chat-sdk.lock and the build checks the resolved AAR against it. */
class ChatSdkLockTest {
    private val lockFile = File("chat-sdk.lock")
    private val lockText = lockFile.readText()
    private val lock = lockText.lineSequence()
        .filter { it.isNotBlank() && !it.startsWith("#") && it.contains("=") }
        .associate { it.substringBefore("=") to it.substringAfter("=") }

    @Test
    fun lockHasVersionShaAndCommits() {
        assertTrue(lock["chat_sdk_version"]!!.isNotBlank())
        assertTrue(Regex("^[0-9a-f]{64}$").matches(lock["chat_sdk_aar_sha256"]!!))
        assertTrue(Regex("^[0-9a-f]{40}$").matches(lock["chat_sdk_source_commit"]!!))
        assertTrue(Regex("^[0-9a-f]{40}$").matches(lock["chat_sdk_code_commit"]!!))
        // The formal SDK lock must omit the non-formal channel key.
        assertFalse("chat_sdk_qa must be absent from a formal lock", lock.containsKey("chat_sdk_qa"))
        assertFalse("chat-sdk.lock must not contain absolute filesystem paths", containsAbsolutePath(lockText))
    }

    @Test
    fun lockRejectsAbsoluteFilesystemPaths() {
        assertFalse(containsAbsolutePath("chat_sdk_local_repo=../relative/path"))
        assertTrue(containsAbsolutePath("chat_sdk_local_repo=/x"))
        assertTrue(containsAbsolutePath("chat_sdk_local_repo=C:\\x"))
    }

    private fun containsAbsolutePath(text: String): Boolean =
        Regex("""(?:^|[\s=])/(?:[^\s#]*)|(?:^|[\s=])[A-Za-z]:[\\/](?:[^\s#]*)""", RegexOption.MULTILINE)
            .containsMatchIn(text)

    /** The README's declared formal SDK version is the locked version; a README/lock mismatch fails here. */
    @Test
    fun readmeDeclaresTheLockedSdkVersion() {
        val declared = Regex("pins the formal public chat SDK `network\\.conet:chat:([0-9.]+)`")
            .find(File("../README.md").readText())?.groupValues?.get(1)
        assertEquals(lock["chat_sdk_version"], declared)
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
     * Pins the AAR of SDK 0.2.55 (formal chat-sdk-android source commit 2da710f7, code commit
     * 348d285f = git rev-parse SOURCE:chat), as committed in app/chat-sdk.lock. The method name is
     * kept from the earlier pin so the history stays searchable; the values follow the lock.
     */
    @Test
    fun lockPinsLocalVoiceV4Candidate() {
        assertEquals("0.2.55", lock["chat_sdk_version"])
        assertEquals("62c5e9f206edd01646cc4d8c7d3133b197427efd51f1da7ad7ec5ed110bed9dc", lock["chat_sdk_aar_sha256"])
        assertEquals("2da710f79d5de775477015a8d472aa8d8076792a", lock["chat_sdk_source_commit"])
        assertEquals("348d285fbd8366b1c4fce760037ffd5f7fecccb8", lock["chat_sdk_code_commit"])
        assertFalse("chat_sdk_qa must be absent", lock.containsKey("chat_sdk_qa"))
    }
}
