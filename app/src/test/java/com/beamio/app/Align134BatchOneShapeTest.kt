package com.beamio.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-shape checks for the align-to-iOS-134 batch one (plan items S4, S5, S6, A2, V8, V10). Each check names the
 * text it needs; before the change that text is missing, so the check is red on the base commit.
 */
class Align134BatchOneShapeTest {
    private fun source(name: String): String = File("src/main/java/com/beamio/app/$name").readText()

    /** S4 (iOS 134 order): the relay table is taken before the two channels are generated. Expected red: keys came first. */
    @Test
    fun calleeTakesRelayTableBeforeGeneratingKeys() {
        val accept = source("VoiceV4CalleeAccept.kt")
        // H46: the table is read during the verdict wait; this is where the accept takes it.
        val route = accept.indexOf("val (evRelay, eVRelay) = waited.route ?: run")
        val keys = accept.indexOf("val ev = prepare()")
        assertTrue("relay table must come first", route >= 0 && keys > route)
    }

    /** S5: a refused accept is recorded by a fixed enumeration and does not end the call. Expected red: no such record. */
    @Test
    fun refusedAcceptIsEnumeratedAndNotEnded() {
        val session = source("VoiceV4HostSession.kt")
        // Behaviour (refused accept is answered with an error and does not end the call): VoiceV4HostAcceptTest.refusedAcceptIsRefusedAndDoesNotEndTheCall.
        assertTrue(session.contains("voiceV4 enum acceptReceived result=refused"))
    }

    /** S6: the silent return points of the caller's accept path log a fixed enumeration. Expected red: they were silent. */
    @Test
    fun acceptPathReturnPointsLogEnumerations() {
        val session = source("VoiceV4HostSession.kt")
        assertTrue(session.contains("voiceV4 enum transport state=dial_pending"))
        assertTrue(session.contains("voiceV4 enum accept emit=sent"))
        assertTrue(session.contains("voiceV4 enum afterAck result=ignored"))
    }

    /** A2: a V4 call, including an outgoing one before takeover, never sets AudioManager from the in-call screen. */
    @Test
    fun inCallRouteTreatsOutgoingV4AsTelecomOwned() {
        val inCall = source("InCallActivity.kt")
        val body = inCall.substringAfter("private fun restoreSpeakerRoute(on: Boolean) {")
            .substringBefore("\n    }\n")
        assertTrue(body.contains("MainActivity.outgoingVoiceV4Session(callId) != null"))
    }

    /** V8: media that arrives before promote is staged and delivered once the media object exists. */
    @Test
    fun earlyMediaIsOrderedGateOnPromote() {
        // Behaviour (kept packets delivered in order on open, dropped on close): VoiceV4EarlyMediaTest.
        val activity = source("MainActivity.kt")
        assertTrue(activity.contains("earlyVoiceV4Media.open(call"))
        assertTrue(activity.contains("earlyVoiceV4Media.close(call)"))
    }

    /** V10: the peer's video enable/disable control sets the peer state and reaches the in-call screen. */
    @Test
    fun peerVideoControlReachesInCallOrientation() {
        val media = source("VoiceV4AndroidMedia.kt")
        assertTrue(media.contains("\"voice_video_enable_v1\" -> true"))
        // H44: the gate moved into VoiceV4PeerVideo, which also takes the picture down.
        assertTrue(media.contains("peerVideo.control(peerVideoOn, obj.optLong(\"at\", 0L))"))
        assertTrue(source("VoiceV4PeerVideo.kt").contains("onState(!gate.off)"))
        val inCall = source("InCallActivity.kt")
        assertTrue(inCall.contains("peerVideoShowing = peerVideoActive || peerVideoControlOn"))
    }
}
