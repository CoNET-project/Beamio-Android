package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shell A gate pieces (pure JVM): the bounded start-once gate, the one-retry-per-class cold start, and the start keys for
 * the native create and register events. No SDK call happens in these tests.
 */
class ChatStartGateTest {

    // StartOnceGate

    @Test fun firstClaimOfAKeyIsTrueAndRepeatsAreFalse() {
        val gate = StartOnceGate()
        assertTrue(gate.claim("start|pwaWalletSync|r1"))
        assertFalse(gate.claim("start|pwaWalletSync|r1"))
        assertFalse(gate.claim("start|pwaWalletSync|r1"))
    }

    @Test fun distinctKeysEachClaimOnce() {
        val gate = StartOnceGate()
        assertTrue(gate.claim("start|pwaWalletSync|r1"))
        assertTrue(gate.claim("start|pwaWalletSync|r2"))
        assertTrue(gate.claim("start|accountCreateRegister|r3"))
        assertFalse(gate.claim("start|accountCreateRegister|r3"))
    }

    @Test fun boundedGateDropsTheLeastRecentlyUsedKey() {
        val gate = StartOnceGate(capacity = 2)
        assertTrue(gate.claim("a"))
        assertTrue(gate.claim("b"))
        assertFalse(gate.claim("a")) // refreshes "a"; "b" is now the oldest
        assertTrue(gate.claim("c")) // evicts "b"
        assertFalse(gate.claim("a"))
        // Known limit: an evicted key that comes back is allowed again.
        assertTrue(gate.claim("b"))
    }

    // ColdStartRetry

    @Test fun coldStartAttemptIsTakenOncePerProcess() {
        val retry = ColdStartRetry()
        assertTrue(retry.takeAttempt())
        retry.recordResult(true)
        assertFalse(retry.takeAttempt())
    }

    @Test fun noRetryBeforeTheAttempt() {
        val retry = ColdStartRetry()
        assertFalse(retry.takeRetry(ColdStartRetry.Event.FOREGROUND))
        assertFalse(retry.takeRetry(ColdStartRetry.Event.UNLOCK))
    }

    @Test fun noRetryWhileTheAttemptIsInFlight() {
        val retry = ColdStartRetry()
        assertTrue(retry.takeAttempt())
        assertFalse(retry.takeRetry(ColdStartRetry.Event.FOREGROUND))
        assertFalse(retry.takeRetry(ColdStartRetry.Event.UNLOCK))
    }

    @Test fun afterAFailedAttemptEachEventClassRetriesOnce() {
        val retry = ColdStartRetry()
        assertTrue(retry.takeAttempt())
        retry.recordResult(false)
        assertTrue(retry.takeRetry(ColdStartRetry.Event.FOREGROUND))
        assertFalse(retry.takeRetry(ColdStartRetry.Event.FOREGROUND))
        assertTrue(retry.takeRetry(ColdStartRetry.Event.UNLOCK))
        assertFalse(retry.takeRetry(ColdStartRetry.Event.UNLOCK))
    }

    @Test fun aStartedSdkStopsAllRetries() {
        val retry = ColdStartRetry()
        assertTrue(retry.takeAttempt())
        retry.recordResult(true)
        assertFalse(retry.takeRetry(ColdStartRetry.Event.FOREGROUND))
        assertFalse(retry.takeRetry(ColdStartRetry.Event.UNLOCK))
    }

    @Test fun aRetryThatStartsTheSdkStopsLaterRetries() {
        val retry = ColdStartRetry()
        assertTrue(retry.takeAttempt())
        retry.recordResult(false)
        assertTrue(retry.takeRetry(ColdStartRetry.Event.FOREGROUND))
        retry.recordResult(true)
        assertFalse(retry.takeRetry(ColdStartRetry.Event.UNLOCK))
    }

    // ChatStartKeys

    private fun envelope(event: JSONObject): JSONObject =
        JSONObject().put("action", "chatModuleEvent").put("event", event)

    private fun createResult(ok: Boolean, reqId: Any? = "c1"): JSONObject =
        JSONObject().put("type", "nativeAccountCreateResult").put("reqId", reqId ?: JSONObject.NULL)
            .put("ok", ok).put("result", JSONObject().put("code", "ok").put("cleanupPending", false))

    @Test fun okNativeCreateResultGivesOneKeyPerReqId() {
        assertEquals("start|nativeAccountCreateResult|c1", ChatStartKeys.nativeCreateKey(envelope(createResult(true))))
    }

    @Test fun failedOrForeignNativeEventsGiveNoKey() {
        assertNull(ChatStartKeys.nativeCreateKey(envelope(createResult(false))))
        assertNull(ChatStartKeys.nativeCreateKey(envelope(createResult(true, reqId = null))))
        assertNull(ChatStartKeys.nativeCreateKey(envelope(createResult(true, reqId = ""))))
        assertNull(ChatStartKeys.nativeCreateKey(envelope(JSONObject().put("type", "ack").put("reqId", "c1").put("ok", true))))
        // A bare event without the envelope is not what the module's observer delivers, so it gives no key.
        assertNull(ChatStartKeys.nativeCreateKey(createResult(true)))
    }

    @Test fun okAccountRegisterAckGivesOneKeyPerReqId() {
        val ack = JSONObject().put("type", "ack").put("ok", true)
        assertEquals("start|accountCreateRegister|g7", ChatStartKeys.accountRegisterKey("g7", ack))
        assertEquals("start|accountCreateRegister|42", ChatStartKeys.accountRegisterKey(42, ack))
    }

    @Test fun failedOrUnidentifiedAccountRegisterAckGivesNoKey() {
        assertNull(ChatStartKeys.accountRegisterKey("g7", JSONObject().put("type", "ack").put("ok", false).put("error", "not_ready")))
        assertNull(ChatStartKeys.accountRegisterKey(null, JSONObject().put("ok", true)))
        assertNull(ChatStartKeys.accountRegisterKey("  ", JSONObject().put("ok", true)))
    }

    @Test fun ackKeyIsTheSameForTheSameCommandAndReqId() {
        assertEquals(ChatStartKeys.ackKey("pwaWalletSync", "r1"), ChatStartKeys.ackKey("pwaWalletSync", "r1"))
        assertFalse(ChatStartKeys.ackKey("pwaWalletSync", "r1") == ChatStartKeys.ackKey("accountCreateRegister", "r1"))
        assertFalse(ChatStartKeys.ackKey("pwaWalletSync", "r1") == ChatStartKeys.ackKey("pwaWalletSync", "r2"))
    }
}
