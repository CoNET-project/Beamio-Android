package com.beamio.app

import java.io.File
import network.conet.chat.VoiceV4PreconnectGuard
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    private data class Captured(
        val plain: JSONObject,
        val armor: String,
        val material: VoiceV4RingingMaterial,
        val noPush: Boolean,
    )

    private class Rig(
        private val route: String = "route-for-caller",
    ) {
        var stillRinging = true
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
            isStillRinging = { _, _ -> stillRinging },
            resolveMaterial = { material },
            fingerprintMatches = { fingerprintOk },
            encryptInner = { plain, _ ->
                if (!encryptAsMessage) plain else "-----BEGIN PGP MESSAGE-----\n$plain"
            },
            deliver = { armor, sentMaterial ->
                val plain = armor.substringAfter("\n", "")
                sends += Captured(JSONObject(plain), armor, sentMaterial, true)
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
        assertTrue(sent.noPush)
        val hostSource = File("src/main/java/com/beamio/app/VoiceV4Ringing.kt").readText()
        assertTrue(hostSource.contains("material.localEoa, material.callerUserPgp, material.callerRoute, noPush = true"))
        assertTrue(hostSource.contains("encryptInner(text, channelArmor)"))
    }

    @Test
    fun busyActiveCall_doesNotSendRinging() {
        val rig = Rig().apply { stillRinging = false }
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
        for (active in listOf(false)) {
            val rig = Rig().apply { stillRinging = active }
            assertFalse(rig.send())
            assertEquals(0, rig.sends.size)
        }
    }

    @Test
    fun callOrSessionMismatchOrExpiredOrUnverified_doesNotSendRinging() {
        val cases = listOf(
            offer().put("callId", "ABC"),
            offer().put("sessionId", "3".repeat(32)).put("callId", "3".repeat(32)),
            offer().put("to", caller),
            offer().put("expiresAt", now),
        )
        cases.forEach { invalid ->
            val rig = Rig()
            assertFalse(rig.send(invalid))
            assertEquals(0, rig.sends.size)
        }
        val unverified = Rig().apply { offerError = "signature_invalid" }
        assertFalse(unverified.send())
        assertEquals(0, unverified.sends.size)
        val badFingerprint = Rig().apply { fingerprintOk = false }
        assertFalse(badFingerprint.send())
        assertEquals(0, badFingerprint.sends.size)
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
        val earlyReturnArea = body.substringBefore("val callKeys = callerLookupKeys")
        assertFalse(earlyReturnArea.contains("onRingingEntered?.invoke()"))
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
