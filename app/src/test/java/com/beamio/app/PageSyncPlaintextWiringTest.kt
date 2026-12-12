package com.beamio.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Decision 13 (2026-12-01, 第十一批): a trusted pwaWalletSync that carries a plaintext phrase next to a cipher forwards only the
 * cipher. Both entry points must drop the phrase after the trust gate and before the SDK sees the request: the window channel
 * (ShellRecordChannel, through PageSyncRoute.channelAnswer) and the chat entry (MainActivity.handlePageSyncCommand).
 */
class PageSyncPlaintextWiringTest {
    private val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()

    @Test
    fun handlePageSyncCommandDropsThePlaintextAfterTheGateAndBeforeTheSdk() {
        val body = main.substringAfter("private fun handlePageSyncCommand(").substringBefore("private fun handleWalletCredential")
        val gate = body.indexOf("PageSyncRoute.refusalBeforeSdk(")
        val drop = body.indexOf("PageSyncRoute.dropPlaintextBesideCipher(body)")
        val sdk = body.indexOf("BeamioConetChatModule.handleCommand(")
        assertTrue("the drop call is present", drop >= 0)
        assertTrue("the drop runs after the trust gate", gate in 0 until drop)
        assertTrue("the drop runs before the SDK", drop < sdk)
    }

    @Test
    fun shellRecordChannelAnswersThroughTheSharedPathThatDropsThePlaintext() {
        val channel = File("src/main/java/com/beamio/app/legacy/ShellRecordChannel.kt").readText()
        assertTrue(channel.contains("PageSyncRoute.channelAnswer(pageSync, trusted)"))
        val shared = File("src/main/java/com/beamio/app/credential/PageSyncRoute.kt").readText()
        val answer = shared.substringAfter("fun channelAnswer(").substringBefore("\n    }\n")
        assertTrue("the shared answer drops the plaintext before the SDK", answer.indexOf("dropPlaintextBesideCipher(body)") in 0 until answer.indexOf("sdk(body)"))
    }
}
