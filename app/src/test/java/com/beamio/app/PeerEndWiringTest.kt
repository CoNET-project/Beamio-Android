package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Call-layer wiring for a verified peer end, read from the source: the caller comes from the verified
 * sources for the exact call, the end names the screen's pair, media stops only after a match, and a
 * same-caller re-ring that matches nothing is rejected rather than presented again.
 */
class PeerEndWiringTest {
    private fun src(name: String) = File("src/main/java/com/beamio/app/$name").readText()

    private fun between(text: String, startMarker: String, endMarker: String): String {
        val a = text.indexOf(startMarker)
        assertTrue("missing $startMarker", a >= 0)
        val b = text.indexOf(endMarker, a)
        assertTrue("missing $endMarker", b > a)
        return text.substring(a, b)
    }

    @Test
    fun `the other party of a peer end comes from every verified source, not the cached offer alone`() {
        val hooks = src("BeamioNativeChatHooks.kt")
        val body = between(hooks, "private fun peerOf(", "\n    }\n")
        assertTrue(body.contains("BeamioNativeVoiceSignaling.cachedOffer(callId, sessionId)"))
        assertTrue(body.contains("VoiceV4ColdOffer.peerFor(callId, sessionId)"))
        assertTrue(body.contains("MainActivity.peerForVoiceV4(callId, sessionId)"))
        assertTrue(
            "the peer is read through peerOf",
            hooks.contains("val peer = peerOf(callId, sessionId)"),
        )
    }

    @Test
    fun `a peer end is applied with the screen identifiers and never records an authenticated peer end`() {
        val sig = src("BeamioNativeVoiceSignaling.kt")
        val body = between(sig, "fun peerDidEnd(", "\n    }\n")
        assertTrue(body.contains("val end = VoicePeerEndMatch.endPair(target, screen)"))
        assertTrue(body.contains("main.post { BeamioTelecomService.end(app, end.first, end.second) }"))
        assertTrue(body.contains("return true"))
        assertTrue(body.contains("return false"))
        assertFalse("no peer-cancel registration", body.contains("peerCancel"))
        assertFalse("the signaling layer names no authenticated_peer_end", sig.contains("authenticated_peer_end"))
    }

    @Test
    fun `the media stops only after the peer end names this device's call`() {
        val channel = src("BeamioNativeVoiceChannel.kt")
        val block = between(channel, "if (t == \"voice_end_v1\" || t == \"voice_call_reject_v1\")", "return\n                }")
        val peer = block.indexOf("BeamioNativeVoiceSignaling.peerDidEnd(")
        val stop = block.indexOf("if (matched) stop()")
        assertTrue("peer end decided first", peer >= 0 && stop > peer)
        assertEquals("stop() is called only once, after the decision", 1, Regex("""\bstop\(\)""").findAll(block).count())
    }

    @Test
    fun `a same-caller re-ring that matches nothing is rejected, not presented again`() {
        val tele = src("BeamioTelecomService.kt")
        val body = between(tele, "same caller rang again while the earlier call rings", "fun cancelIncomingRingTimeout")
        val matched = body.indexOf("if (BeamioNativeVoiceSignaling.peerDidEnd(app, primary.callId, primary.sessionId))")
        val present = body.indexOf("incomingRingHandler.post(present)")
        val reject = body.indexOf("rejectSecondaryWhileBusy(app, callId, sessionId)")
        assertTrue(matched >= 0)
        assertTrue(present > matched)
        assertTrue(reject > present)
    }

    @Test
    fun `a call ended before it connects is this device's local end, never an authenticated peer end`() {
        val main = src("MainActivity.kt")
        val body = between(main, "\"callEnded\" -> {", "\"callRejected\", \"callTimedOut\" -> {")
        assertTrue(body.contains("localEnd(callId, sessionId, false)"))
        assertFalse("no peer-cancel cause", body.contains("authenticated_peer_end"))
        assertFalse("no peer-cancel lookup", body.contains("takePeerCancel"))
        val session = src("VoiceV4HostSession.kt")
        assertTrue("localEnd ends with local_hangup", session.contains("finish(item, \"local_hangup\", \"local_end\")"))
    }
}
