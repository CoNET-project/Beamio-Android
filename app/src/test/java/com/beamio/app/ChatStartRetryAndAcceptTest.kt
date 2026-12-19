package com.beamio.app

import com.beamio.app.nativekey.NativeMnemonicAcceptance
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** VC202 nokey root: retry of a failed start (plan C); acceptance signal (plan A); replay after a successful start (plan A). */
class ChatStartRetryAndAcceptTest {
    private class ScriptedPort(
        private val results: MutableList<Boolean> = mutableListOf(),
        private val eoaOnFile: String = "0x" + "a".repeat(40),
    ) : ChatStartPort {
        val reasons = mutableListOf<String>()
        var accepted = false
        var replays = 0
        var legal: Boolean? = null
        override fun runOffMain(task: () -> Unit) = task()
        override fun postMain(task: () -> Unit) = task()
        override fun storedEoa(): String = eoaOnFile
        override fun startFromStore(reason: String): Boolean {
            reasons += reason
            return if (results.isEmpty()) true else results.removeAt(0)
        }
        override fun noteStoredEoaLegal(legal: Boolean) {
            this.legal = legal
        }
        override fun noteMnemonicAccepted() {
            accepted = true
        }
        override fun replayPendingPushBind() {
            replays += 1
        }
    }

    private fun ack(ok: Boolean = true): JSONObject = JSONObject().put("type", "ack").put("reqId", "r1").put("ok", ok)

    @After fun resetAcceptance() {
        NativeMnemonicAcceptance.accepted = false
    }

    /** R-T1: a start the SDK did not report is released, so the next pwaWalletSync ack starts again. */
    @Test fun failedStartIsRetriedByTheNextAck() {
        val port = ScriptedPort(mutableListOf(false, true))
        val core = ChatStartCore(port) { 1L }
        core.onWindowAnswer(true, "pwaWalletSync", ack(), "r1")
        core.onWindowAnswer(true, "pwaWalletSync", ack(), "r1")
        assertEquals(listOf("pwaWalletSync", "pwaWalletSync"), port.reasons)
    }

    /** Plan A: only an ok pwaWalletSync ack that the shell accepts marks the mnemonic as accepted. */
    @Test fun okPwaWalletSyncAckMarksTheMnemonicAccepted() {
        val port = ScriptedPort()
        val core = ChatStartCore(port) { 1L }
        core.onWindowAnswer(true, "pwaWalletSync", ack(ok = false), "r1")
        assertFalse(port.accepted)
        core.onWindowAnswer(true, "pwaWalletSync", ack(), "r1")
        assertTrue(port.accepted)
    }

    /** Plan A: the cold start records whether the stored eoa is a legal address. */
    @Test fun coldStartRecordsWhetherTheStoredEoaIsLegal() {
        val legalPort = ScriptedPort()
        ChatStartCore(legalPort) { 1L }.onForeground()
        assertEquals(true, legalPort.legal)
        val emptyPort = ScriptedPort(eoaOnFile = "")
        ChatStartCore(emptyPort) { 1L }.onForeground()
        assertEquals(false, emptyPort.legal)
    }

    /** Plan A replay: a successful start replays the pending bindPushIdentity once. */
    @Test fun successfulStartReplaysThePendingPushOnce() {
        val port = ScriptedPort(mutableListOf(true))
        val core = ChatStartCore(port) { 1L }
        core.onWindowAnswer(true, "pwaWalletSync", ack(), "r1")
        core.onWindowAnswer(true, "pwaWalletSync", ack(), "r1")
        assertEquals(1, port.replays)
    }

    /** Plan A replay: a start that is not reported does not replay. */
    @Test fun failedStartDoesNotReplay() {
        val port = ScriptedPort(mutableListOf(false))
        ChatStartCore(port) { 1L }.onWindowAnswer(true, "pwaWalletSync", ack(), "r1")
        assertEquals(0, port.replays)
    }
}
