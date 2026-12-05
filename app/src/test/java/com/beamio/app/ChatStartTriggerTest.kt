package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/** A (cold start, shell side): which page acks start the SDK, and the once-per-process cold-start claim. */
class ChatStartTriggerTest {
    private fun ack(reqId: String = "r1", ok: Boolean = true, error: String? = null, result: JSONObject? = null): JSONObject =
        JSONObject().put("type", "ack").put("reqId", reqId).put("ok", ok).apply {
            if (error != null) put("error", error)
            if (result != null) put("result", result)
        }

    @Test fun okPwaWalletSyncAckStartsTheSdk() {
        assertTrue(ChatStartTrigger.shouldStart("pwaWalletSync", ack(), "r1"))
    }

    @Test fun failedAcksNeverStartTheSdk() {
        for (code in listOf("write_failed", "untrusted_source", "bad_request")) {
            assertFalse(code, ChatStartTrigger.shouldStart("pwaWalletSync", ack(ok = false, error = code), "r1"))
        }
    }

    @Test fun okPasscodeUnlockAckWithUnlockedStartsTheSdk() {
        val result = JSONObject().put("unlocked", true).put("eoa", "0x" + "1".repeat(40))
        assertTrue(ChatStartTrigger.shouldStart("passcodeUnlock", ack(result = result), "r1"))
    }

    @Test fun passcodeUnlockWithoutUnlockedDoesNotStart() {
        assertFalse(ChatStartTrigger.shouldStart("passcodeUnlock", ack(result = JSONObject().put("unlocked", false)), "r1"))
        assertFalse(ChatStartTrigger.shouldStart("passcodeUnlock", ack(), "r1"))
    }

    @Test fun reqIdMismatchDoesNotStart() {
        assertFalse(ChatStartTrigger.shouldStart("pwaWalletSync", ack(reqId = "r2"), "r1"))
        assertFalse(ChatStartTrigger.shouldStart("pwaWalletSync", ack(), null))
        assertFalse(ChatStartTrigger.shouldStart("pwaWalletSync", ack(), ""))
    }

    @Test fun otherCommandsNeverStartTheSdk() {
        assertFalse(ChatStartTrigger.shouldStart("walletCredential", ack(), "r1"))
        assertFalse(ChatStartTrigger.shouldStart("nativeMnemonicPreread", ack(), "r1"))
    }

    @Test fun coldStartIsClaimedOncePerProcess() {
        val flag = AtomicBoolean(false)
        assertTrue(ChatStartTrigger.claimOnce(flag))
        assertFalse(ChatStartTrigger.claimOnce(flag))
        assertFalse(ChatStartTrigger.claimOnce(flag))
    }
}
