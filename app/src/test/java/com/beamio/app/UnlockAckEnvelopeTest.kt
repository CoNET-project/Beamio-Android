package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The retired passcodeUnlock ack formerly released an incoming call's unlock. Only the pure check
 * isUnlockBareOk is still tested here; no production caller remains (PM to decide removal). The bare ack is what the
 * window channel answers; the chat channel's envelope `{action:"chatModuleEvent", event:{...}}` is unwrapped to the same bare ack.
 * A release needs the same reqId, ok true, unlocked true and the same non-blank eoa; anything else never releases it.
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

    @Test fun bareOkUnlockedAckOfSameReqIdAndEoaReleasesTheUnlock() {
        assertTrue(UnlockAckEnvelope.isUnlockBareOk(ack(), "r1", eoa))
    }

    @Test fun chatEnvelopeUnwrapsToTheSameReleasingAck() {
        val bare = ChatStartKeys.unwrapAck(emitted(ack()))
        assertTrue(bare != null && UnlockAckEnvelope.isUnlockBareOk(bare, "r1", eoa))
    }

    @Test fun envelopeIsNeverReadAsTheBareAck() {
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(emitted(ack()), "r1", eoa))
    }

    @Test fun envelopeWithoutEventNeverReleasesTheUnlock() {
        assertTrue(ChatStartKeys.unwrapAck(JSONObject().put("action", "chatModuleEvent")) == null)
    }

    @Test fun failedAckNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(ok = false), "r1", eoa))
    }

    @Test fun notAnAckNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(type = "event"), "r1", eoa))
    }

    @Test fun unlockedFalseNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(unlocked = false), "r1", eoa))
    }

    @Test fun reqIdMismatchOrMissingNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(reqId = "r2"), "r1", eoa))
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(), null, eoa))
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(), "", eoa))
    }

    @Test fun eoaMismatchNeverReleasesTheUnlock() {
        val other = "0x" + "b".repeat(40)
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(resultEoa = other), "r1", eoa))
    }

    @Test fun blankEoaOnEitherSideNeverReleasesTheUnlock() {
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(resultEoa = ""), "r1", ""))
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(resultEoa = ""), "r1", eoa))
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(ack(), "r1", "  "))
        val noResultEoa = JSONObject().put("type", "ack").put("reqId", "r1").put("ok", true)
            .put("result", JSONObject().put("unlocked", true))
        assertFalse(UnlockAckEnvelope.isUnlockBareOk(noResultEoa, "r1", eoa))
    }

    @Test fun resultEoaIsTrimmedAndLowercasedLikeTheCaller() {
        assertTrue(UnlockAckEnvelope.isUnlockBareOk(ack(resultEoa = " " + eoa.uppercase() + " "), "r1", eoa))
    }
}
