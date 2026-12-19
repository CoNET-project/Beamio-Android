package com.beamio.app

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** VC202 nokey root, plan D: a verified V4 offer from the push wake is remembered; an unverified one is not. */
class VoiceV4PushOfferCacheTest {
    private val caller = "0x" + "c".repeat(40)

    private fun v4(callId: String, sessionId: String, verified: Boolean) = BeamioVoiceOfferIdentity.ResolvedIdentity(
        callerEoa = caller,
        beamioTag = null,
        shortAddress = "0xcccc",
        callId = callId,
        sessionId = sessionId,
        to = "",
        proto = 4,
        callerPgpArmored = "",
        callerRouteArmored = "",
        verified = verified,
    )

    /** R-T5: a verified V4 push offer is cached, so the peer of its end control frame is known. */
    @Test fun verifiedV4PushOfferIsRemembered() {
        val callId = "3".repeat(32)
        val sessionId = "4".repeat(32)
        BeamioNativeVoiceSignaling.rememberOffer(v4(callId, sessionId, verified = true))
        assertNotNull(BeamioNativeVoiceSignaling.cachedOffer(callId, sessionId))
    }

    /** N2 (negative control): an unverified V4 offer is still dropped, never cached. */
    @Test fun unverifiedV4OfferIsNotRemembered() {
        val callId = "5".repeat(32)
        val sessionId = "6".repeat(32)
        BeamioNativeVoiceSignaling.rememberOffer(v4(callId, sessionId, verified = false))
        assertNull(BeamioNativeVoiceSignaling.cachedOffer(callId, sessionId))
    }
}
