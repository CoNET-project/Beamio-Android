package com.beamio.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-shape checks for the batch 1b corrections (review of batch one). Each check names the text the correction
 * needs; before the change that text is missing, so the check is red on the batch-two head.
 */
class Align134OneBShapeTest {
    private fun source(name: String): String = File("src/main/java/com/beamio/app/$name").readText()

    /** 1b-1 (S4): the callee's relay pick reads the store at most twice per answer (before, and one re-read after selection). */
    @Test
    fun relayPickReadsStoreAtMostTwice() {
        val relays = source("VoiceV4CalleeRelays.kt")
        val body = relays.substringAfter("fun forOffer(app: Context, offer: JSONObject)")
            .substringBefore("    /**\n     * Caller-side picks")
        val reads = Regex("BeamioChatPgpStore\\.load\\(app\\)").findAll(body).count()
        assertTrue("store reads in forOffer: $reads", reads <= 2)
    }

    /** 1b-2 (V8): media that arrives before promote goes through the ordered early-media gate, not a loose staging list. */
    @Test
    fun earlyMediaUsesOrderedGate() {
        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("VoiceV4EarlyMedia<"))
        assertTrue(activity.contains("earlyVoiceV4Media.open("))
        assertTrue(activity.contains("earlyVoiceV4Media.close("))
    }

    /** 1b-3 (V10): the peer video state is kept per call and read when the in-call screen shows or rebuilds. */
    @Test
    fun peerVideoControlStateIsPerCall() {
        val media = source("MainActivity.kt")
        assertTrue(media.contains("VoicePeerVideoControlState.set("))
        val inCall = source("InCallActivity.kt")
        assertTrue(inCall.contains("VoicePeerVideoControlState.get(callId, sessionId)"))
        assertTrue(inCall.contains("peerVideoShowing = peerVideoActive || peerVideoControlOn"))
    }

    /** 1b-4 (S6): command refusals each log a fixed literal in the required shape. */
    @Test
    fun commandRefusalsAreEnumerated() {
        val session = source("VoiceV4HostSession.kt")
        assertTrue(session.contains("voiceV4 enum command result=bad_request"))
        assertTrue(session.contains("voiceV4 enum command result=stale_generation"))
        assertTrue(session.contains("voiceV4 enum command result=duplicate_request"))
    }

    /** 1b-4 (S6): the accept result is logged with a fixed literal per ledger error class; the shape is word + key=value. */
    @Test
    fun acceptResultLogsUseTheRequiredShape() {
        val session = source("VoiceV4HostSession.kt")
        assertTrue(session.contains("voiceV4 enum acceptReceived result=refused"))
        assertTrue(session.contains("voiceV4 enum acceptReceived result=verified"))
        assertTrue(!session.contains("accept received result="))
    }

    /** 1b-4 (S6): the speech-effect results use fixed literals, not a name template. */
    @Test
    fun effectResultsAreFixedLiterals() {
        val media = source("VoiceV4AndroidMedia.kt")
        assertTrue(media.contains("voiceV4 enum mediaEffect aec=on"))
        assertTrue(!media.contains("media effects \$"))
    }

    /** 1b-5 (S5): a start of the transport that throws ends the call instead of leaving it stuck in constructing. */
    @Test
    fun transportConstructionFailureEndsTheCall() {
        val session = source("VoiceV4HostSession.kt")
        assertTrue(session.contains("start_transport_throw"))
    }

    /** 1b-5 (S5): work dropped after the worker pool is shut down is logged, not silent. */
    @Test
    fun droppedWorkIsLogged() {
        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("voiceV4 enum work result=dropped_after_shutdown"))
    }
}
