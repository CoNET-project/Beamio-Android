package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The two call sites that hold a verified protocol 3 offer, read from the source. Each one seals the offer:
 * a protocol 3 offer is declined with its own keys, never cached and never rung. Exercising the call sites
 * needs the device context and the network, so the JVM tests read them as the repo's other call-site tests do.
 * [offerRouteFor] itself is checked in VoiceProto3DeclineTest.
 */
class VoiceProto3CallSiteWiringTest {
    private fun src(name: String) = File("src/main/java/com/beamio/app/$name").readText()

    private fun between(text: String, startMarker: String, endMarker: String): String {
        val a = text.indexOf(startMarker)
        assertTrue("missing $startMarker", a >= 0)
        val b = text.indexOf(endMarker, a)
        assertTrue("missing $endMarker", b > a)
        return text.substring(a, b)
    }

    @Test
    fun thePushPathSealsProtocolThreeBeforeAnyCacheOrRing() {
        val identity = src("BeamioVoiceOfferIdentity.kt")
        val declineArm = between(identity, "when (offerRouteFor(resolved.proto)) {", "OfferRoute.CONTINUE -> {")
        assertTrue(
            "the decline arm declines directly with the shell's keys",
            declineArm.contains("BeamioNativeVoiceSignaling.declineOfferDirectly(app, resolved)"),
        )
        assertFalse("the decline arm caches nothing", declineArm.contains("rememberOffer"))
        assertFalse("the decline arm rings nothing", declineArm.contains("sendRingingIfNeeded"))
        assertFalse("the decline arm sets no identity", declineArm.contains("identity = resolved"))
        val continueArm = between(identity, "OfferRoute.CONTINUE -> {", "Log.i(")
        assertTrue("the continue arm keeps the existing route", continueArm.contains("identity = resolved"))
        assertTrue(continueArm.contains("BeamioNativeVoiceSignaling.rememberOffer(resolved)"))
        assertTrue(continueArm.contains("BeamioNativeVoiceSignaling.sendRingingIfNeeded(app, resolved)"))
    }

    @Test
    fun thePagePathSealsProtocolThreeBeforeTheRingPath() {
        val main = src("MainActivity.kt")
        val block = between(
            main,
            "if (callId.isNotBlank() && offerRouteFor(offerProto) == OfferRoute.DECLINE_DIRECTLY) {",
            "/** PWA banner: re-send the push delivery check",
        )
        assertTrue(
            "the page's protocol 3 offer is declined with its own keys",
            block.contains("BeamioNativeVoiceSignaling.declineOfferDirectly(applicationContext, pageOffer)"),
        )
        assertFalse("the sealed page offer is not cached", block.contains("rememberOffer"))
        assertFalse("the sealed page offer does not ring", block.contains("sendRingingIfNeeded"))
        assertFalse("the sealed page offer does not reach Telecom", block.contains("reportIncoming"))
        assertFalse("the sealed page offer sets no identity", block.contains("identity = "))
    }
}
