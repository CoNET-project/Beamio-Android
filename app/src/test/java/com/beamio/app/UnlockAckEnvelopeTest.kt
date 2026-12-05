package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J51: the passcodeUnlock ack that releases an incoming call's unlock. The shell's callback receives the SDK envelope
 * `{action:"chatModuleEvent", event:{...}}`, so the ack is read from `event`. A bare top-level ack must not release it.
 */
class UnlockAckEnvelopeTest {
    private val eoa = "0x" + "a".repeat(40)

    private fun ack(
        reqId: String = "r1",
        ok: Boolean = true,
        type: String = "ack",
        unlocked: Boolean = true,
        resultEoa: String = eoa,
    ): JSONObject = JSONObject().put("type", type).put("reqId", reqId).put("ok", ok).put(
        "result", JSONObject().put("unlocked", unlocked).put("eoa", resultEoa),
    )

    private fun emitted(event: JSONObject): JSONObject =
        JSONObject().put("action", "chatModuleEvent").put("event", event)

    @Test fun envelopeWithOkUnlockedAckOfSameReqIdAndEoaReleasesTheUnlock() {
        assertTrue(UnlockAckEnvelope.isUnlockOk(emitted(ack()), "r1", eoa))
    }

    @Test fun topLevelAckWithoutEnvelopeNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockOk(ack(), "r1", eoa))
    }

    @Test fun envelopeWithoutEventNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockOk(JSONObject().put("action", "chatModuleEvent"), "r1", eoa))
    }

    @Test fun failedAckNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockOk(emitted(ack(ok = false)), "r1", eoa))
    }

    @Test fun notAnAckNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockOk(emitted(ack(type = "event")), "r1", eoa))
    }

    @Test fun unlockedFalseNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockOk(emitted(ack(unlocked = false)), "r1", eoa))
    }

    @Test fun reqIdMismatchOrMissingNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockOk(emitted(ack(reqId = "r2")), "r1", eoa))
        assertFalse(UnlockAckEnvelope.isUnlockOk(emitted(ack()), null, eoa))
        assertFalse(UnlockAckEnvelope.isUnlockOk(emitted(ack()), "", eoa))
    }

    @Test fun eoaMismatchNeverReleasesTheUnlock() {
        val other = "0x" + "b".repeat(40)
        assertFalse(UnlockAckEnvelope.isUnlockOk(emitted(ack(resultEoa = other)), "r1", eoa))
    }

    @Test fun resultEoaIsTrimmedAndLowercasedLikeTheCaller() {
        assertTrue(UnlockAckEnvelope.isUnlockOk(emitted(ack(resultEoa = " " + eoa.uppercase() + " ")), "r1", eoa))
    }
}
