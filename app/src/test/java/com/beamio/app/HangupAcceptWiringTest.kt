package com.beamio.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring checks (source anchors) for PLAN-H46-r2/r3/r4 on the hang-up, dial, accept and port paths.
 * Status: 未运行 (not run). Written 2026-12-22 with no Android SDK here, so Gradle has not compiled this file.
 * These read source text only: they do not prove the runtime behaviour. The fake-clock thread assertions
 * (hang-up, control, audio each return at 0 with zero chain reads) are NOT covered by this file.
 */
class HangupAcceptWiringTest {
    private fun main(path: String): String = File("src/main/java/com/beamio/app/$path").readText()

    /** The text of one function: from its declaration to the next top-level-indent declaration. */
    private fun fn(src: String, head: String): String {
        val start = src.indexOf(head)
        assertTrue("missing $head", start >= 0)
        val end = src.indexOf("\n    }\n", start)
        return src.substring(start, if (end > 0) end else src.length)
    }

    @Test fun oneShotLookupIsGone() {
        for (name in listOf("BeamioAddressPgp.kt", "BeamioNativeVoiceSignaling.kt", "BeamioNativeVoiceChannel.kt", "VoiceV4HttpPort.kt")) {
            assertFalse("$name still calls searchKeyOnce", main(name).contains("searchKeyOnce"))
        }
    }

    @Test fun hangupMailboxReadsCacheOnlyOnItsThread() {
        val body = fn(main("BeamioNativeVoiceSignaling.kt"), "private fun postHangupToMailbox(")
        assertTrue("hang-up must read the cache", body.contains("BeamioAddressPgp.peek("))
        assertFalse("hang-up thread must not do a full lookup", body.contains("BeamioAddressPgp.searchKey("))
        assertTrue("a miss must go to the background sender", body.contains("sendMailboxLater("))
    }

    @Test fun f7MailboxReadsCacheOnlyAndDefersTheMiss() {
        val body = fn(main("BeamioNativeVoiceSignaling.kt"), "fun endPeerMailboxAfterRelayLoss(")
        assertTrue(body.contains("BeamioAddressPgp.peek("))
        assertTrue(body.contains("sendMailboxLater("))
        assertFalse("F7 thread must not do a full lookup", body.substringBefore("sendMailboxLater(").contains("searchKey("))
    }

    @Test fun laterSendIsOncePerCallAndExpires() {
        val src = main("BeamioNativeVoiceSignaling.kt")
        val body = fn(src, "private fun sendMailboxLater(")
        assertTrue("must dedupe per call", body.contains("mailboxLaterCalls.add(callKey)"))
        assertTrue("must expire after 30 s", body.contains("MAILBOX_LATER_MAX_AGE_MS"))
        assertTrue("must run on the dedicated thread, not io", body.contains("mailboxLater.execute"))
        assertTrue(src.contains("MAILBOX_LATER_MAX_AGE_MS = 30_000L"))
    }

    @Test fun v3UplinkSkipsOnAMissInsteadOfTreatingItAsEmpty() {
        val src = main("BeamioNativeVoiceChannel.kt")
        val body = fn(src, "private fun v3UplinkExcludes(")
        assertTrue(body.contains("BeamioAddressPgp.peek(peer)"))
        assertTrue(body.contains("return null"))
        assertTrue("v3 uplink miss must prefetch", body.contains("BeamioAddressPgp.prefetch(peer)"))
    }

    @Test fun acceptRouteLookupIsEightSecondsNotTwelve() {
        val body = fn(main("VoiceV4CalleeRelays.kt"), "private fun select(")
        assertTrue("accept chain read must use the dial table (8 s)", body.contains("AddressPgpRpcPolicy.Kind.DIAL"))
        assertFalse("accept chain read must not use the 12 s wait table", body.contains("searchKey(offer.optString(\"from\"))"))
    }

    @Test fun dialRouteLookupIsEightSeconds() {
        val body = fn(main("VoiceV4CalleeRelays.kt"), "fun forCaller(")
        assertTrue(body.contains("AddressPgpRpcPolicy.Kind.DIAL"))
    }

    @Test fun hangupPickWaitsEightSecondsOnTheTerminalWorker() {
        assertTrue(main("VoiceV4HttpPort.kt").contains("System.currentTimeMillis() + 8_000L"))
    }

    @Test fun notApprovedAcceptEndsExplicitly() {
        val src = main("VoiceV4HostSession.kt")
        assertTrue(src.contains("NativeAnswerFailure.endsExplicitly("))
        assertTrue(src.contains("platform.answerNotApproved(item.call)"))
    }
}
