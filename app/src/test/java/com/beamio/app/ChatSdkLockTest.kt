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
     * Pins the AAR of SDK 0.2.58 (formal chat-sdk-android source commit e034c290, code commit
     * 5e023d15 = git rev-parse SOURCE:chat), as committed in app/chat-sdk.lock. The method name is
     * kept from the earlier pin so the history stays searchable; the values follow the lock.
     */
    @Test
    fun lockPinsLocalVoiceV4Candidate() {
        assertEquals("0.2.58", lock["chat_sdk_version"])
        assertEquals("97f29898e9e4a2ebc86ab3158536a973cdb16b4c23a61f7609b5c87ff7a39c78", lock["chat_sdk_aar_sha256"])
        assertEquals("e034c290fc65276a6f77a9cbf1085c40794f64d2", lock["chat_sdk_source_commit"])
        assertEquals("5e023d15c87634e23bda6ff74ecf79af3ee1027d", lock["chat_sdk_code_commit"])
        assertFalse("chat_sdk_qa must be absent", lock.containsKey("chat_sdk_qa"))
    }
}
