package com.beamio.app

import network.conet.chat.VoiceV4CallStage
import network.conet.chat.VoiceV4InboundAdmission
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/**
 * F7 relay-loss end checked by the real chat SDK admission ([VoiceV4InboundAdmission.admit]) on the callee side.
 * The offer is the shared signed vector. The SDK retains the call when the offer is admitted, the shell marks it
 * active and ended through the same public calls the host session makes, and the caller's end frame is admitted or refused.
 */
class VoicePeerEndSdkAdmissionTest {
    @get:Rule val fixtures: ExternalResource = VoiceV4RelayTestFixtures.rule()
    private val wire = JSONObject(javaClass.classLoader!!.getResource("voice-v4/vectors/wire/offer-accept.json")!!.readText())
    private val offer: JSONObject = wire.getJSONObject("offer")
    private val callId = offer.getString("callId")
    private val sessionId = offer.getString("sessionId")
    private val caller = offer.getString("from")
    private val callee = offer.getString("to")
    private val createdAt = offer.getLong("createdAt")
    private val twentyMinutesMs = 20L * 60L * 1000L

    @Before fun clearStage() = VoiceV4CallStage.clear()
    @After fun clearStageAgain() = VoiceV4CallStage.clear()

    /** The callee admits the offer; the SDK retains the call for [callee] with [caller] as its peer. */
    private fun retainOnCallee() {
        assertEquals("offer refused by the SDK", null, VoiceV4InboundAdmission.admit(offer, caller, callee, createdAt + 2_000L))
    }

    /** The caller's relay-loss end as the shell builds it: lifetime expiry from the moment it is created. */
    private fun relayLossEnd(nowMs: Long): JSONObject =
        VoicePeerEndFrame.build(caller, callee, callId, sessionId, VoicePeerEndFrame.expiresAtFor(nowMs), nowMs)

    // SDK equivalent: VoiceV4EndAfterActiveTest.kt:64-68; VoiceV4InboundAdmissionTest.kt:71-90.
    @Test fun endAfterAnswerFromCallerIsAdmitted() {
        retainOnCallee()
        VoiceV4CallStage.markActive(callId, sessionId)
        val now = createdAt + 60_000L
        assertEquals("end refused by the SDK", null, VoiceV4InboundAdmission.admit(relayLossEnd(now), caller, callee, now))
    }

    // SDK equivalent: VoiceV4EndAfterActiveTest.kt:78-83.
    @Test fun relayLossEndStillAcceptedTwentyMinutesAfterTheOffer() {
        retainOnCallee()
        VoiceV4CallStage.markActive(callId, sessionId)
        val now = createdAt + twentyMinutesMs
        assertEquals("the offer itself has expired by now", true, now > offer.getLong("expiresAt"))
        assertEquals("end refused by the SDK", null, VoiceV4InboundAdmission.admit(relayLossEnd(now), caller, callee, now))
    }

    // SDK equivalent: VoiceV4EndAfterActiveTest.kt:86-90.
    @Test fun twentyMinuteEndRefusedWhenNotAnswered() {
        retainOnCallee()
        val now = createdAt + twentyMinutesMs
        assertEquals("session", VoiceV4InboundAdmission.admit(relayLossEnd(now), caller, callee, now))
    }

    // SDK equivalent: VoiceV4EndAfterActiveTest.kt:145-148.
    @Test fun endAfterTheCallEndedIsRefused() {
        retainOnCallee()
        VoiceV4CallStage.markActive(callId, sessionId)
        VoiceV4CallStage.markEnded(callId, sessionId)
        val now = createdAt + 60_000L
        assertEquals("session", VoiceV4InboundAdmission.admit(relayLossEnd(now), caller, callee, now))
    }
}
