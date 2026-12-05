package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A (cold start, shell side): which page acks start the SDK, and the once-per-process cold-start claim.
 * Fixtures use the SDK's emitted envelope `{action:"chatModuleEvent", event:{...}}`, which is the shape the shell's
 * callback really receives. A bare top-level ack must not start the SDK.
 */
class ChatStartTriggerTest {
    private fun ack(reqId: String = "r1", ok: Boolean = true, error: String? = null, result: JSONObject? = null): JSONObject =
        JSONObject().put("type", "ack").put("reqId", reqId).put("ok", ok).apply {
            if (error != null) put("error", error)
            if (result != null) put("result", result)
        }

    private fun emitted(event: JSONObject): JSONObject =
        JSONObject().put("action", "chatModuleEvent").put("event", event)

    /** The chat channel's path: the envelope's `event` is the bare ack, and an envelope without it never starts the SDK. */
    private fun startsFromEmitted(command: String, emitted: JSONObject, expectedReqId: String?): Boolean {
        val ack = ChatStartKeys.unwrapAck(emitted) ?: return false
        return ChatStartTrigger.shouldStart(command, ack, expectedReqId)
    }

    @Test fun okPwaWalletSyncAckInEnvelopeStartsTheSdk() {
        assertTrue(startsFromEmitted("pwaWalletSync", emitted(ack()), "r1"))
    }

    @Test fun topLevelAckWithoutEnvelopeNeverStartsTheSdk() {
        assertFalse(startsFromEmitted("pwaWalletSync", ack(), "r1"))
        val result = JSONObject().put("unlocked", true).put("eoa", "0x" + "1".repeat(40))
        assertFalse(startsFromEmitted("passcodeUnlock", ack(result = result), "r1"))
    }

    @Test fun envelopeWithoutEventNeverStartsTheSdk() {
        assertFalse(startsFromEmitted("pwaWalletSync", JSONObject().put("action", "chatModuleEvent"), "r1"))
    }

    @Test fun failedAcksInEnvelopeNeverStartTheSdk() {
        for (code in listOf("write_failed", "untrusted_source", "bad_request")) {
            assertFalse(code, startsFromEmitted("pwaWalletSync", emitted(ack(ok = false, error = code)), "r1"))
        }
    }

    @Test fun okPasscodeUnlockAckWithUnlockedStartsTheSdk() {
        val result = JSONObject().put("unlocked", true).put("eoa", "0x" + "1".repeat(40))
        assertTrue(startsFromEmitted("passcodeUnlock", emitted(ack(result = result)), "r1"))
    }

    @Test fun passcodeUnlockWithoutUnlockedDoesNotStart() {
        assertFalse(startsFromEmitted(
            "passcodeUnlock", emitted(ack(result = JSONObject().put("unlocked", false))), "r1"))
        assertFalse(startsFromEmitted("passcodeUnlock", emitted(ack()), "r1"))
    }

    @Test fun reqIdMismatchDoesNotStart() {
        assertFalse(startsFromEmitted("pwaWalletSync", emitted(ack(reqId = "r2")), "r1"))
        assertFalse(startsFromEmitted("pwaWalletSync", emitted(ack()), null))
        assertFalse(startsFromEmitted("pwaWalletSync", emitted(ack()), ""))
    }

    @Test fun otherCommandsNeverStartTheSdk() {
        assertFalse(startsFromEmitted("walletCredential", emitted(ack()), "r1"))
        assertFalse(startsFromEmitted("nativeMnemonicPreread", emitted(ack()), "r1"))
    }
}
