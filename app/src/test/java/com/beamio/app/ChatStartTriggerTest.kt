package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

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

    @Test fun okPwaWalletSyncAckInEnvelopeStartsTheSdk() {
        assertTrue(ChatStartTrigger.shouldStartFromEmitted("pwaWalletSync", emitted(ack()), "r1"))
    }

    @Test fun topLevelAckWithoutEnvelopeNeverStartsTheSdk() {
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("pwaWalletSync", ack(), "r1"))
        val result = JSONObject().put("unlocked", true).put("eoa", "0x" + "1".repeat(40))
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("passcodeUnlock", ack(result = result), "r1"))
    }

    @Test fun envelopeWithoutEventNeverStartsTheSdk() {
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("pwaWalletSync", JSONObject().put("action", "chatModuleEvent"), "r1"))
    }

    @Test fun failedAcksInEnvelopeNeverStartTheSdk() {
        for (code in listOf("write_failed", "untrusted_source", "bad_request")) {
            assertFalse(code, ChatStartTrigger.shouldStartFromEmitted("pwaWalletSync", emitted(ack(ok = false, error = code)), "r1"))
        }
    }

    @Test fun okPasscodeUnlockAckWithUnlockedStartsTheSdk() {
        val result = JSONObject().put("unlocked", true).put("eoa", "0x" + "1".repeat(40))
        assertTrue(ChatStartTrigger.shouldStartFromEmitted("passcodeUnlock", emitted(ack(result = result)), "r1"))
    }

    @Test fun passcodeUnlockWithoutUnlockedDoesNotStart() {
        assertFalse(ChatStartTrigger.shouldStartFromEmitted(
            "passcodeUnlock", emitted(ack(result = JSONObject().put("unlocked", false))), "r1"))
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("passcodeUnlock", emitted(ack()), "r1"))
    }

    @Test fun reqIdMismatchDoesNotStart() {
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("pwaWalletSync", emitted(ack(reqId = "r2")), "r1"))
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("pwaWalletSync", emitted(ack()), null))
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("pwaWalletSync", emitted(ack()), ""))
    }

    @Test fun otherCommandsNeverStartTheSdk() {
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("walletCredential", emitted(ack()), "r1"))
        assertFalse(ChatStartTrigger.shouldStartFromEmitted("nativeMnemonicPreread", emitted(ack()), "r1"))
    }

    @Test fun coldStartIsClaimedOncePerProcess() {
        val flag = AtomicBoolean(false)
        assertTrue(ChatStartTrigger.claimOnce(flag))
        assertFalse(ChatStartTrigger.claimOnce(flag))
        assertFalse(ChatStartTrigger.claimOnce(flag))
    }
}
