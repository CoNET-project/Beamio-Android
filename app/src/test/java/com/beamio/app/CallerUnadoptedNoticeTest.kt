package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.Executor

/** The caller notice after an unadopted answer. Not executed by the author; the designated seat runs it. */
class CallerUnadoptedNoticeTest {

    private val callee = "0x1111111111111111111111111111111111111111"
    private val caller = "0x2222222222222222222222222222222222222222"
    private val other = "0x3333333333333333333333333333333333333333"
    private val offer = JSONObject().put("to", callee).put("from", caller)

    private class Recorder {
        val sends = mutableListOf<List<String>>()
        var result = true
        fun sender(ctx: String, local: String, peer: String, callId: String, sessionId: String): Boolean {
            sends += listOf(ctx, local, peer, callId, sessionId)
            return result
        }
    }

    private val syncExecutor = Executor { it.run() }

    private fun notice(account: String?, rec: Recorder) =
        CallerUnadoptedNotice<String>(accountOf = { account }, sender = rec::sender, worker = syncExecutor)

    @Test
    fun accountEqualToOfferToSendsOnce() {
        val rec = Recorder()
        val n = notice(callee, rec)
        n.notify("ctx", offer, "c1", "s1")
        assertEquals(1, rec.sends.size)
        assertEquals(listOf("ctx", callee, caller, "c1", "s1"), rec.sends[0])
    }

    @Test
    fun repeatedCallForSameCallIdAndSessionDoesNotResend() {
        val rec = Recorder()
        val n = notice(callee, rec)
        n.notify("ctx", offer, "c1", "s1")
        n.notify("ctx", offer, "c1", "s1")
        assertEquals(1, rec.sends.size)
    }

    @Test
    fun differentSessionForSameCallIsSentSeparately() {
        val rec = Recorder()
        val n = notice(callee, rec)
        n.notify("ctx", offer, "c1", "s1")
        n.notify("ctx", offer, "c1", "s2")
        assertEquals(2, rec.sends.size)
    }

    @Test
    fun missingAccountDoesNotSend() {
        val rec = Recorder()
        notice(null, rec).notify("ctx", offer, "c1", "s1")
        assertEquals(0, rec.sends.size)
        assertEquals(CallerUnadoptedNotice.Decision.SKIP_NO_ACCOUNT,
            notice(null, rec).decide(null, offer, "c1", "s1"))
    }

    @Test
    fun accountDifferentFromOfferToDoesNotSend() {
        val rec = Recorder()
        notice(other, rec).notify("ctx", offer, "c1", "s1")
        assertEquals(0, rec.sends.size)
    }

    @Test
    fun callerIsTakenOnlyFromOfferFrom() {
        val rec = Recorder()
        val spoofed = JSONObject().put("to", callee).put("from", other).put("caller", caller)
        notice(callee, rec).notify("ctx", spoofed, "c1", "s1")
        assertEquals(other, rec.sends[0][2])
    }

    @Test
    fun invalidOrMissingFromDoesNotSend() {
        val rec = Recorder()
        val n = notice(callee, rec)
        n.notify("ctx", JSONObject().put("to", callee), "c1", "s1")
        n.notify("ctx", JSONObject().put("to", callee).put("from", "not-an-address"), "c2", "s1")
        assertEquals(0, rec.sends.size)
    }

    @Test
    fun senderFailureDoesNotThrowAndDoesNotResend() {
        val rec = Recorder().apply { result = false }
        val n = notice(callee, rec)
        n.notify("ctx", offer, "c1", "s1")
        n.notify("ctx", offer, "c1", "s1")
        assertEquals(1, rec.sends.size)
    }

    @Test
    fun senderExceptionIsSwallowed() {
        val n = CallerUnadoptedNotice<String>(
            accountOf = { callee },
            sender = { _, _, _, _, _ -> throw IllegalStateException("boom") },
            worker = syncExecutor,
        )
        n.notify("ctx", offer, "c1", "s1")
    }
}
