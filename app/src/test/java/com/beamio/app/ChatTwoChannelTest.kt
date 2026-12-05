package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two-channel wiring (protocol 2/3, J51, J57): the same ack from the window channel (the SDK's bare answer) and from the chat
 * channel (the SDK's envelope, unwrapped as ChatStartTrigger.onChatAck does) acts once. Pure JVM: no SDK call and no
 * main-thread unlock is made here; the keys and the unlock state machine are what is tested.
 */
class ChatTwoChannelTest {
    private val eoa = "0x" + "a".repeat(40)

    private fun ack(reqId: String = "r1", ok: Boolean = true, unlocked: Boolean? = null, error: String? = null): JSONObject {
        val a = JSONObject().put("type", "ack").put("reqId", reqId).put("ok", ok)
        if (error != null) a.put("error", error)
        if (unlocked != null) a.put("result", JSONObject().put("unlocked", unlocked).put("eoa", eoa))
        return a
    }

    private fun envelope(event: JSONObject): JSONObject = JSONObject().put("action", "chatModuleEvent").put("event", event)

    /** Window channel: the SDK's bare answer, as ShellRecordChannel passes it. */
    private fun windowKey(command: String, answer: JSONObject, rid: String): String? =
        ChatStartKeys.startKey(command, answer, rid)

    /** Chat channel: the envelope, unwrapped the same way ChatStartTrigger.onChatAck does it. */
    private fun chatKey(command: String, emitted: JSONObject, rid: String): String? =
        ChatStartKeys.unwrapAck(emitted)?.let { ChatStartKeys.startKey(command, it, rid) }

    @Test fun sameAckOnBothChannelsStartsOnce() {
        val gate = StartOnceGate()
        val w = windowKey("pwaWalletSync", ack(), "r1")
        val c = chatKey("pwaWalletSync", envelope(ack()), "r1")
        assertNotNull(w)
        assertEquals(w, c)
        assertEquals(1, listOfNotNull(w, c).count { gate.claim(it) })
    }

    @Test fun sameChannelDuplicateStartsOnce() {
        val gate = StartOnceGate()
        val keys = List(3) { chatKey("pwaWalletSync", envelope(ack()), "r1") }
        assertEquals(1, keys.count { it != null && gate.claim(it) })
    }

    @Test fun differentReqIdsEachStart() {
        val gate = StartOnceGate()
        val keys = listOf(
            chatKey("pwaWalletSync", envelope(ack(reqId = "r1")), "r1"),
            windowKey("pwaWalletSync", ack(reqId = "r2"), "r2"),
        )
        assertEquals(2, keys.count { it != null && gate.claim(it) })
    }

    @Test fun aFailedAckDoesNotConsumeTheKey() {
        val gate = StartOnceGate()
        assertNull(windowKey("pwaWalletSync", ack(ok = false, error = "write_failed"), "r1"))
        val later = chatKey("pwaWalletSync", envelope(ack()), "r1")
        assertTrue(later != null && gate.claim(later))
    }

    @Test fun theWindowAnswerMustBeBare() {
        assertNull(windowKey("pwaWalletSync", envelope(ack()), "r1"))
    }

    @Test fun passcodeUnlockOkOnBothChannelsStartsOnce() {
        val gate = StartOnceGate()
        val w = windowKey("passcodeUnlock", ack(unlocked = true), "r1")
        val c = chatKey("passcodeUnlock", envelope(ack(unlocked = true)), "r1")
        assertEquals(w, c)
        assertEquals(1, listOfNotNull(w, c).count { gate.claim(it) })
    }

    @Test fun passcodeUnlockWithoutUnlockedGivesNoKey() {
        assertNull(windowKey("passcodeUnlock", ack(unlocked = false), "r1"))
        assertNull(chatKey("passcodeUnlock", envelope(ack()), "r1"))
    }

    @Test fun nativeCreateAndRegisterKeysDoNotCollideWithAckKeys() {
        val native = ChatStartKeys.nativeCreateKey(
            envelope(JSONObject().put("type", "nativeAccountCreateResult").put("reqId", "r1").put("ok", true)),
        )
        val register = ChatStartKeys.accountRegisterKey("r1", JSONObject().put("ok", true))
        assertNotNull(native)
        assertNotNull(register)
        assertTrue(native != register)
        assertTrue(native != windowKey("pwaWalletSync", ack(), "r1"))
    }

    // Unlock: the call's single authorize across both channels. UnlockMachine is the flow's state machine.

    /** A callId the timer accepts (8 to 128 characters of [A-Za-z0-9_-]). */
    private val callId = "call-0001-abcd"

    @Test fun unlockIsAuthorizedOnceAcrossBothChannels() {
        val machine = UnlockMachine { 0L }
        assertTrue("the flow must open a request for this call", machine.start(callId, eoa).any { it.kind == UnlockMachine.Kind.REQUEST })
        val windowOk = UnlockAckEnvelope.isUnlockBareOk(ack(unlocked = true), "r1", eoa)
        val chatOk = ChatStartKeys.unwrapAck(envelope(ack(unlocked = true)))
            ?.let { UnlockAckEnvelope.isUnlockBareOk(it, "r1", eoa) } ?: false
        assertTrue(windowOk && chatOk)
        val effects = (if (windowOk) machine.unlockOk(callId, eoa) else emptyList()) +
            (if (chatOk) machine.unlockOk(callId, eoa) else emptyList())
        assertEquals(1, effects.count { it.kind == UnlockMachine.Kind.AUTHORIZE })
    }

    @Test fun unlockForAnotherCallOrEoaNeverAuthorizes() {
        val machine = UnlockMachine { 0L }
        assertTrue(machine.start(callId, eoa).any { it.kind == UnlockMachine.Kind.REQUEST })
        assertTrue(machine.unlockOk("call-0002-abcd", eoa).isEmpty())
        assertTrue(machine.unlockOk(callId, "0x" + "b".repeat(40)).isEmpty())
        assertEquals(1, machine.unlockOk(callId, eoa).count { it.kind == UnlockMachine.Kind.AUTHORIZE })
    }
}
