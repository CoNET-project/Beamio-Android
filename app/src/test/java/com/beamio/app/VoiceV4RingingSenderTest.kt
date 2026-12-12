package com.beamio.app

import java.io.File
import network.conet.chat.VoiceV4PreconnectGuard
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceV4RingingSenderTest {
    private val local = "0x" + "ab".repeat(20)
    private val caller = "0x" + "cd".repeat(20)
    private val callId = "1".repeat(32)
    private val sessionId = "2".repeat(32)
    private val now = 1_765_000_000_000L
    private val callerRoute = "route-for-caller"
    private val callerUserPgp = "caller-user-public-key"

    private enum class RingState { RINGING, CANCELLED, ENDED, ANSWERED, BUSY }

    private data class Captured(
        val plain: JSONObject,
        val armor: String,
        val material: VoiceV4RingingMaterial,
    )

    private class Rig(
        private val route: String = "route-for-caller",
    ) {
        var ringState = RingState.RINGING
        var offerError: String? = null
        var material: VoiceV4RingingMaterial? = VoiceV4RingingMaterial(
            "0x" + "ab".repeat(20), "caller-user-public-key", route,
        )
        var fingerprintOk = true
        var encryptAsMessage = true
        val sends = mutableListOf<Captured>()
        val pauses = mutableListOf<Long>()
        val deliveryResults = ArrayDeque<Boolean>()
        var time = 1_765_000_000_000L
        val sender = VoiceV4RingingSender(
            verifyOffer = { _, _, _ -> offerError },
            isStillRinging = { _, _ -> ringState == RingState.RINGING },
            resolveMaterial = { material },
            fingerprintMatches = { fingerprintOk },
            encryptInner = { plain, _ ->
                if (!encryptAsMessage) plain else "-----BEGIN PGP MESSAGE-----\n$plain"
            },
            deliver = { armor, sentMaterial ->
                val plain = armor.substringAfter("\n", "")
                sends += Captured(JSONObject(plain), armor, sentMaterial)
                deliveryResults.removeFirstOrNull() ?: true
            },
            clock = { time },
            pause = { pauses += it },
        )
        fun send(offer: JSONObject = ringingTestOffer()) = sender.sendIfNeeded(offer, "0x" + "ab".repeat(20))
    }

    @Test
    fun enteringRinging_sendsProtected9KeyRingingOnceToVerifiedCaller() {
        val rig = Rig()
        assertTrue(rig.send())
        assertEquals(1, rig.sends.size)
        val sent = rig.sends.single()
        assertEquals(setOf("type", "proto", "callId", "sessionId", "from", "to", "createdAt", "expiresAt", "timestamp"),
            sent.plain.keys().asSequence().toSet())
        assertEquals("voice_call_ringing_v1", sent.plain.getString("type"))
        assertEquals(4, sent.plain.getInt("proto"))
        assertEquals(callId, sent.plain.getString("callId"))
        assertEquals(sessionId, sent.plain.getString("sessionId"))
        assertEquals(local, sent.plain.getString("from"))
        assertEquals(caller, sent.plain.getString("to"))
        assertEquals(1_765_000_060_000L, sent.plain.getLong("expiresAt"))
        assertTrue(sent.armor.startsWith("-----BEGIN PGP MESSAGE-----"))
        assertTrue(VoiceV4PreconnectGuard.valid(sent.plain, local, caller, now))
        assertEquals(callerUserPgp, sent.material.callerUserPgp)
        assertEquals(callerRoute, sent.material.callerRoute)
        val hostSource = File("src/main/java/com/beamio/app/VoiceV4Ringing.kt").readText()
        assertTrue(hostSource.contains("material.localEoa, material.callerUserPgp, material.callerRoute, noPush = true"))
        assertTrue(hostSource.contains("encryptInner(text, channelArmor)"))
    }

    @Test
    fun hostRingingCallbacksAreWiredForBothV4EntryPoints() {
        val coldSource = File("src/main/java/com/beamio/app/VoiceV4ColdOffer.kt").readText()
        assertTrue(coldSource.contains(
            "onRingingEntered = { VoiceV4Ringing.sendIfNeeded(app, offer, admission) }",
        ))

        val mainSource = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        val ringBlock = mainSource.substringAfter("override fun ring(").substringBefore("override fun dial(")
        assertTrue(ringBlock.contains("val heldOffer = voiceV4.heldOffer(call.callId, call.sessionId)"))
        assertTrue(ringBlock.contains("onRingingEntered = {"))
        assertTrue(ringBlock.contains("if (heldOffer != null) VoiceV4Ringing.sendIfNeeded("))
    }

    @Test
    fun busyActiveCall_doesNotSendRinging() {
        val rig = Rig().apply { ringState = RingState.BUSY }
        assertFalse(rig.send())
        assertEquals(0, rig.sends.size)
    }

    @Test
    fun relayKeyCheckFailed_doesNotSendRinging() {
        val rig = Rig().apply { offerError = RELAY_KEY_CHECK_FAILED }
        assertFalse(rig.send())
        assertEquals(0, rig.sends.size)
    }

    @Test
    fun callerKeyJudgementFailed_doesNotSendRinging() {
        val rig = Rig().apply { material = null }
        assertFalse(rig.send())
        assertEquals(0, rig.sends.size)
    }

    @Test
    fun peerCancelledOrEndedOrAnswered_doesNotSendRinging() {
        for (state in listOf(RingState.CANCELLED, RingState.ENDED, RingState.ANSWERED)) {
            val rig = Rig().apply { ringState = state }
            assertFalse(rig.send())
            assertEquals(0, rig.sends.size)
        }
        val coldSource = File("src/main/java/com/beamio/app/VoiceV4ColdOffer.kt").readText()
        val liveGuard = coldSource.substringAfter("fun isRingingUnanswered(").substringBefore("\n    }")
        assertTrue(liveGuard.contains("BeamioIncomingPushGate.endPushSeen"))
        assertTrue(liveGuard.contains("BeamioTelecomService.wasVoiceV4Ended"))
        assertTrue(liveGuard.contains("BeamioTelecomService.isIncomingClosed"))
        assertTrue(liveGuard.contains("BeamioTelecomService.isIncomingAnsweredAny"))
        assertTrue(liveGuard.contains("BeamioTelecomService.isIncomingRinging"))
        assertTrue(liveGuard.contains("BeamioNativeBusy.isBusyExcluding"))
    }

    @Test
    fun callOrSessionMismatchOrExpiredOrUnverified_doesNotSendRinging() {
        val senderSource = File("src/main/java/com/beamio/app/VoiceV4Ringing.kt").readText()
        assertTrue(senderSource.contains("!ID.matches(sessionId)"))
        assertTrue(senderSource.contains("offer.optString(\"from\") == localEoa"))
        assertTrue(senderSource.contains("material.localEoa != localEoa"))
        val malformedSession = offer().put("sessionId", "A".repeat(32))
        val malformedSessionRig = Rig()
        assertFalse(malformedSessionRig.send(malformedSession))
        assertEquals(0, malformedSessionRig.sends.size)

        val malformedCall = offer().put("callId", "ABC")
        val malformedCallRig = Rig()
        assertFalse(malformedCallRig.send(malformedCall))
        assertEquals(0, malformedCallRig.sends.size)

        val sameIds = offer().put("sessionId", "3".repeat(32)).put("callId", "3".repeat(32))
        val sameIdsRig = Rig()
        assertFalse(sameIdsRig.send(sameIds))
        assertEquals(0, sameIdsRig.sends.size)

        val wrongRecipient = offer().put("to", caller)
        val wrongRecipientRig = Rig()
        assertFalse(wrongRecipientRig.send(wrongRecipient))
        assertEquals(0, wrongRecipientRig.sends.size)

        val selfCaller = offer().put("from", local)
        val selfCallerRig = Rig()
        assertFalse(selfCallerRig.send(selfCaller))
        assertEquals(0, selfCallerRig.sends.size)

        val expired = offer().put("expiresAt", now)
        val expiredRig = Rig()
        assertFalse(expiredRig.send(expired))
        assertEquals(0, expiredRig.sends.size)

        val ringWindowExpired = offer().put("expiresAt", now + 120_000L)
        val ringWindowExpiredRig = Rig().apply { time = now + 60_000L }
        assertFalse(ringWindowExpiredRig.send(ringWindowExpired))
        assertEquals(0, ringWindowExpiredRig.sends.size)

        val wrongLocalMaterialRig = Rig().apply {
            material = VoiceV4RingingMaterial(caller, callerUserPgp, callerRoute)
        }
        assertFalse(wrongLocalMaterialRig.send())
        assertEquals(0, wrongLocalMaterialRig.sends.size)

        val unverified = Rig().apply { offerError = "signature_invalid" }
        assertFalse(unverified.send())
        assertEquals(0, unverified.sends.size)
        val badFingerprint = Rig().apply { fingerprintOk = false }
        assertFalse(badFingerprint.send())
        assertEquals(0, badFingerprint.sends.size)
    }

    @Test
    fun actualFingerprintMismatch_doesNotSendRinging() {
        val invalidPublicArmor = "-----BEGIN PGP PUBLIC KEY BLOCK-----\ngarbage\n-----END PGP PUBLIC KEY BLOCK-----"
        var sends = 0
        val sender = VoiceV4RingingSender(
            verifyOffer = { _, _, _ -> null },
            isStillRinging = { _, _ -> true },
            resolveMaterial = { VoiceV4RingingMaterial(local, callerUserPgp, callerRoute) },
            fingerprintMatches = { incoming ->
                val cv = incoming.optJSONObject("cv") ?: return@VoiceV4RingingSender false
                VoicePgpArmorFingerprint.of(cv.optString("tempPgpArmor")) == cv.optString("tempPgpFpr")
            },
            encryptInner = { plain, _ -> "-----BEGIN PGP MESSAGE-----\n$plain" },
            deliver = { _, _ -> sends++; true },
            clock = { now },
            pause = {},
        )
        val badOffer = offer().put("cv", JSONObject()
            .put("tempPgpArmor", invalidPublicArmor)
            .put("tempPgpFpr", "a".repeat(40)))
        assertNull(VoicePgpArmorFingerprint.of(invalidPublicArmor))
        assertFalse(sender.sendIfNeeded(badOffer, local))
        assertEquals(0, sends)
    }

    @Test
    fun duplicateTriggerSameCallIdSessionId_dedupesToSingleSend() {
        val rig = Rig()
        assertTrue(rig.send())
        assertFalse(rig.send())
        assertEquals(1, rig.sends.size)
    }

    @Test
    fun deliveryFailure_retriesWithBackoffAndStopsIfEnded() {
        val retry = Rig().apply {
            deliveryResults.add(false)
            deliveryResults.add(true)
        }
        assertTrue(retry.send())
        assertEquals(2, retry.sends.size)
        assertEquals(listOf(700L), retry.pauses)
        assertFalse(retry.send())

        val allFail = Rig().apply {
            deliveryResults.add(false)
            deliveryResults.add(false)
            deliveryResults.add(false)
        }
        assertFalse(allFail.send())
        assertEquals(3, allFail.sends.size)
        assertEquals(listOf(700L, 1_400L), allFail.pauses)
        assertTrue(allFail.send()) // all-failed releases the dedup reservation

        val plaintext = Rig().apply { encryptAsMessage = false }
        assertFalse(plaintext.send())
        assertEquals(0, plaintext.sends.size)
        assertEquals(listOf(700L, 1_400L), plaintext.pauses)

        var checks = 0
        val endedSender = VoiceV4RingingSender(
            verifyOffer = { _, _, _ -> null },
            isStillRinging = { _, _ -> ++checks <= 3 },
            resolveMaterial = { VoiceV4RingingMaterial(local, callerUserPgp, callerRoute) },
            fingerprintMatches = { true },
            encryptInner = { text, _ -> "-----BEGIN PGP MESSAGE-----\n$text" },
            deliver = { _, _ -> false },
            clock = { now }, pause = {},
        )
        assertFalse(endedSender.sendIfNeeded(offer(), local))
        assertEquals(4, checks)
    }

    @Test
    fun v3OfferPath_remainsUntouchedByV4Ringing() {
        val rig = Rig()
        assertFalse(rig.send(offer().put("proto", 3)))
        assertEquals(0, rig.sends.size)
        val v3 = File("src/main/java/com/beamio/app/BeamioNativeVoiceSignaling.kt").readText()
            .substringAfter("fun sendRingingIfNeeded(").substringBefore("\n    }")
        assertTrue(v3.contains(".put(\"type\", \"voice_call_ringing_v1\")"))
        assertFalse(v3.contains(".put(\"proto\""))
        assertFalse(v3.contains(".put(\"expiresAt\""))
        assertFalse(v3.contains("encryptLiteral"))
        assertFalse(v3.contains("VoiceV4Ringing"))
    }

    @Test
    fun reportIncomingSkipOrBusy_doesNotInvokeOnRingingEntered() {
        val source = File("src/main/java/com/beamio/app/BeamioTelecomService.kt").readText()
        val body = source.substringAfter("fun reportIncoming(").substringBefore("\n        private fun")
        assertTrue(body.contains("onRingingEntered: (() -> Unit)? = null"))
        assertTrue(body.contains("runCatching { onRingingEntered?.invoke() }"))
        assertTrue(body.contains("if (submitTelecom) runCatching { onRingingEntered?.invoke() }"))
        val earlyReturnArea = body.substringBefore("if (submitTelecom && activeConnections.isEmpty())")
        assertFalse(earlyReturnArea.contains("onRingingEntered?.invoke()"))
        assertTrue(earlyReturnArea.contains("wasBusyRejected(callId, sessionId)"))
        assertTrue(earlyReturnArea.contains("BeamioNativeBusy.isBusyExcluding(listOf(callId, sessionId, nativeCallId))"))
        assertTrue(earlyReturnArea.contains("incomingAnswered(callId, sessionId) || incomingAnswered(nativeCallId, sessionId)"))
        val repeatArea = body.substringAfter("if (!refresh) {").substringBefore("// Fallback path")
        assertFalse(repeatArea.contains("onRingingEntered?.invoke()"))
    }

    private fun offer(): JSONObject = ringingTestOffer()
}

private fun ringingTestOffer(): JSONObject = JSONObject()
    .put("proto", 4)
    .put("callId", "1".repeat(32))
    .put("sessionId", "2".repeat(32))
    .put("from", "0x" + "cd".repeat(20))
    .put("to", "0x" + "ab".repeat(20))
    .put("createdAt", 1_765_000_000_000L)
    .put("expiresAt", 1_765_000_060_000L)
    .put("cv", JSONObject().put("tempPgpArmor", "public armor").put("tempPgpFpr", "a".repeat(40)))
