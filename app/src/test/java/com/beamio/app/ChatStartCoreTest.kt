package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Production decisions of the shell's start and unlock triggers, run through [ChatStartCore] with a fake [ChatStartPort].
 * The fake runs the executor inline and keeps the main-thread posts in a queue, so the order is visible: a release is never
 * made inline, only after [FakePort.flushMain]. The unlock release drives a real [UnlockMachine] the way
 * IncomingUnlockFlow.unlockOk does (runEffects of machine.unlockOk), so "authorized once" is the flow's own rule.
 */
class ChatStartCoreTest {
    private val eoa = "0x" + "a".repeat(40)
    private val callId = "call-0001-abcd"

    private class FakePort(
        private var eoaOnFile: String = "0x" + "a".repeat(40),
        private val startResult: Boolean = true,
    ) : ChatStartPort {
        val reasons = mutableListOf<String>()
        var eoaReads = 0
        var authorizes = 0
        val machine = UnlockMachine { 0L }
        private val mainQueue = mutableListOf<() -> Unit>()

        override fun runOffMain(task: () -> Unit) = task()

        override fun postMain(task: () -> Unit) {
            mainQueue += task
        }

        override fun storedEoa(): String {
            eoaReads += 1
            return eoaOnFile
        }

        override fun startFromStore(reason: String): Boolean {
            reasons += reason
            return startResult
        }

        override fun releaseUnlock(callId: String, eoa: String) {
            authorizes += machine.unlockOk(callId, eoa).count { it.kind == UnlockMachine.Kind.AUTHORIZE }
        }

        fun flushMain() {
            while (mainQueue.isNotEmpty()) mainQueue.removeAt(0)()
        }
    }

    private fun ack(reqId: String = "r1", ok: Boolean = true, unlocked: Boolean? = null): JSONObject {
        val a = JSONObject().put("type", "ack").put("reqId", reqId).put("ok", ok)
        if (unlocked != null) a.put("result", JSONObject().put("unlocked", unlocked).put("eoa", eoa))
        return a
    }

    private fun emitted(event: JSONObject): JSONObject = JSONObject().put("action", "chatModuleEvent").put("event", event)

    @Test fun okPwaWalletSyncOnBothChannelsStartsOnce() {
        val port = FakePort()
        val core = ChatStartCore(port) { 1L }
        core.onWindowAnswer(true, "pwaWalletSync", ack(), "r1")
        core.onChatAck("pwaWalletSync", emitted(ack()), "r1")
        assertEquals(listOf("pwaWalletSync"), port.reasons)
    }

    @Test fun untrustedWindowAnswerNeverStartsOrReleases() {
        val port = FakePort()
        port.machine.start(callId, eoa)
        val core = ChatStartCore(port) { 1L }
        core.onWindowAnswer(false, "pwaWalletSync", ack(), "r1")
        core.onWindowAnswer(false, "passcodeUnlock", ack(unlocked = true), "r1", callId, eoa)
        port.flushMain()
        assertEquals(emptyList<String>(), port.reasons)
        assertEquals(0, port.authorizes)
    }

    @Test fun failedAcksAndBareEnvelopesNeverStart() {
        val port = FakePort()
        val core = ChatStartCore(port) { 1L }
        core.onWindowAnswer(true, "pwaWalletSync", ack(ok = false), "r1")
        core.onChatAck("pwaWalletSync", JSONObject().put("action", "chatModuleEvent"), "r1")
        core.onChatAck("pwaWalletSync", emitted(ack(ok = false)), "r1")
        assertEquals(emptyList<String>(), port.reasons)
    }

    @Test fun sameReqIdInAnotherPageGenerationStartsAgain() {
        val port = FakePort()
        var generation = 1L
        val core = ChatStartCore(port) { generation }
        core.onWindowAnswer(true, "pwaWalletSync", ack(), "r1")
        core.onWindowAnswer(true, "pwaWalletSync", ack(), "r1") // same generation: no second start
        generation = 2L
        core.onChatAck("pwaWalletSync", emitted(ack()), "r1")   // new generation, same reqId: starts once more
        core.onChatAck("pwaWalletSync", emitted(ack()), "r1")   // and no more within it
        assertEquals(listOf("pwaWalletSync", "pwaWalletSync"), port.reasons)
    }

    @Test fun unlockReleaseIsPostedToMainNotRunInline() {
        val port = FakePort()
        port.machine.start(callId, eoa)
        val core = ChatStartCore(port) { 1L }
        core.onWindowAnswer(true, "passcodeUnlock", ack(unlocked = true), "r1", callId, eoa)
        assertEquals(0, port.authorizes)
        port.flushMain()
        assertEquals(1, port.authorizes)
    }

    @Test fun unlockAuthorizesOnceWhenBothChannelsAck() {
        val port = FakePort()
        port.machine.start(callId, eoa)
        val core = ChatStartCore(port) { 1L }
        core.onWindowAnswer(true, "passcodeUnlock", ack(unlocked = true), "r1", callId, eoa)
        core.onChatAck("passcodeUnlock", emitted(ack(unlocked = true)), "r1", callId, eoa)
        port.flushMain()
        assertEquals(1, port.authorizes)
        assertEquals(listOf("pwaWalletSync"), port.reasons)
    }

    @Test fun coldStartRetriesOnceOnForegroundWhileNotStarted() {
        val port = FakePort(startResult = false)
        val core = ChatStartCore(port) { 1L }
        core.onForeground()
        core.onForeground()
        core.onForeground()
        assertEquals(listOf("coldStart", "coldStart"), port.reasons)
    }

    @Test fun startedColdStartNeverRetries() {
        val port = FakePort(startResult = true)
        val core = ChatStartCore(port) { 1L }
        core.onForeground()
        core.onForeground()
        assertEquals(listOf("coldStart"), port.reasons)
    }

    @Test fun unreadableAccountNeverCallsTheSdkAndRetriesOnce() {
        val port = FakePort(eoaOnFile = "")
        val core = ChatStartCore(port) { 1L }
        core.onForeground()
        core.onForeground()
        core.onForeground()
        assertEquals(emptyList<String>(), port.reasons)
        assertEquals(2, port.eoaReads) // the attempt and its one foreground retry; no third read
    }

    @Test fun passcodeUnlockOkGivesTheOneTimeUnlockRetry() {
        val port = FakePort(startResult = false)
        val core = ChatStartCore(port) { 1L }
        core.onForeground()
        port.machine.start(callId, eoa)
        core.onWindowAnswer(true, "passcodeUnlock", ack(unlocked = true), "r1", callId, eoa)
        assertEquals(listOf("coldStart", "pwaWalletSync", "coldStart"), port.reasons)
        port.flushMain()
        assertEquals(1, port.authorizes)
    }

    @Test fun nativeCreateAndRegisterStartOncePerReqId() {
        val port = FakePort()
        val core = ChatStartCore(port) { 1L }
        val native = emitted(JSONObject().put("type", "nativeAccountCreateResult").put("reqId", "r9").put("ok", true))
        core.onNativeEvent(native)
        core.onNativeEvent(native)
        core.onAccountRegisterAck("r9", JSONObject().put("ok", true))
        core.onAccountRegisterAck("r9", JSONObject().put("ok", true))
        assertEquals(listOf("pwaWalletSync", "pwaWalletSync"), port.reasons)
    }
}
