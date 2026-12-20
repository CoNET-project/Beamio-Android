package com.beamio.app

import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters
import org.bouncycastle.openpgp.PGPEncryptedDataList
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPLiteralDataGenerator
import org.bouncycastle.openpgp.PGPEncryptedDataGenerator
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPrivateKey
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyEncryptedData
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import org.bouncycastle.openpgp.operator.bc.BcPGPDataEncryptorBuilder
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyDataDecryptorFactory
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyKeyEncryptionMethodGenerator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Date

/** A pre-connect outgoing call ends once on the callee's verified refusal, with the inner layer opened by the call's own keys. */
class VoiceV4OutgoingRefusalTest {
    private class TempKey(val publicArmor: String, val pub: PGPPublicKey, val priv: PGPPrivateKey)

    private val callerKey = "11".repeat(32)
    private val calleeKey = "22".repeat(32)
    private val caller = BeamioNativeEthSigner.address(callerKey)!!
    private val callee = BeamioNativeEthSigner.address(calleeKey)!!
    private val callId = "call-refuse-1"
    private val sessionId = "sess-refuse-1"

    private fun tempKey(): TempKey {
        val gen = RSAKeyPairGenerator()
        gen.init(RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), SecureRandom(), 2048, 80))
        val kp: AsymmetricCipherKeyPair = gen.generateKeyPair()
        val pair = BcPGPKeyPair(PGPPublicKey.RSA_GENERAL, kp, Date())
        val bytes = ByteArrayOutputStream()
        ArmoredOutputStream(bytes).use { pair.publicKey.encode(it) }
        return TempKey(bytes.toString(Charsets.US_ASCII), pair.publicKey, pair.privateKey)
    }

    private val cv = tempKey()
    private val cV = tempKey()

    private fun offer(): JSONObject = JSONObject()
        .put("callId", callId).put("sessionId", sessionId).put("from", caller).put("to", callee)
        .put("cv", JSONObject().put("sid", "cv-sid").put("tempPgpArmor", cv.publicArmor))
        .put("cV", JSONObject().put("sid", "cV-sid").put("tempPgpArmor", cV.publicArmor))

    private fun encryptTo(pub: PGPPublicKey, plain: String): String {
        val bytes = plain.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        val armor = ArmoredOutputStream(out)
        val enc = PGPEncryptedDataGenerator(BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256).setWithIntegrityPacket(true))
        enc.addMethod(BcPublicKeyKeyEncryptionMethodGenerator(pub))
        val cos = enc.open(armor, ByteArray(4096))
        val lit = PGPLiteralDataGenerator().open(cos, PGPLiteralData.UTF8, "", bytes.size.toLong(), Date())
        lit.write(bytes)
        lit.close()
        cos.close()
        armor.close()
        return out.toString(Charsets.US_ASCII)
    }

    private fun decryptWith(priv: PGPPrivateKey, armor: String): String {
        val factory = PGPObjectFactory(PGPUtil.getDecoderStream(ByteArrayInputStream(armor.toByteArray())), BcKeyFingerprintCalculator())
        val first = factory.nextObject()
        val list = (first as? PGPEncryptedDataList) ?: (factory.nextObject() as PGPEncryptedDataList)
        val data = list.encryptedDataObjects.next() as PGPPublicKeyEncryptedData
        val clear = data.getDataStream(BcPublicKeyDataDecryptorFactory(priv))
        val literal = PGPObjectFactory(clear, BcKeyFingerprintCalculator()).nextObject() as PGPLiteralData
        return String(literal.inputStream.readBytes(), Charsets.UTF_8)
    }

    private fun inner(type: String, reason: String, from: String = callee, to: String = caller, proto: Int = 4) = JSONObject()
        .put("proto", proto).put("type", type).put("reason", reason)
        .put("callId", callId).put("sessionId", sessionId).put("from", from).put("to", to)
        .put("createdAt", System.currentTimeMillis()).put("timestamp", System.currentTimeMillis())

    /** Same inner message with the protocol key removed. */
    private fun withoutProto(type: String, reason: String): JSONObject =
        inner(type, reason).also { it.remove("proto") }

    @Test fun protoLessDeclineIsAccepted() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, withoutProto("voice_call_reject_v1", "declined").toString())
        assertEquals(VoiceV4OutgoingRefusal.Action.CALL_REJECTED, decide(line(payload, calleeKey), calls))
    }

    @Test fun protoLessTimeoutIsStillRejected() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, withoutProto("voice_call_timeout_v1", "timeout").toString())
        assertNull(decide(line(payload, calleeKey), calls))
    }

    @Test fun protoMustBeTheIntegerFour() {
        val calls = mutableListOf<String>()
        for (bad in listOf<Any>("4", 4.5, true, 3, JSONObject.NULL)) {
            val body = inner("voice_call_reject_v1", "declined").put("proto", bad)
            assertNull("proto=$bad must be refused", decide(line(body.toString(), calleeKey), calls))
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun staleOrFutureOrUntimedInnerIsRefused() {
        val calls = mutableListOf<String>()
        val now = System.currentTimeMillis()
        val expired = inner("voice_call_reject_v1", "declined").put("expiresAt", now - 1_000L)
        assertNull(decide(line(expired.toString(), calleeKey), calls))
        val stale = withoutProto("voice_call_reject_v1", "declined").put("timestamp", now - 16 * 60_000L)
            .also { it.remove("createdAt") }
        assertNull(decide(line(stale.toString(), calleeKey), calls))
        val future = inner("voice_call_reject_v1", "declined").put("timestamp", now + 6 * 60_000L)
            .also { it.remove("createdAt") }
        assertNull(decide(line(future.toString(), calleeKey), calls))
        val untimed = inner("voice_call_reject_v1", "declined").also {
            it.remove("createdAt")
            it.remove("timestamp")
        }
        assertNull(decide(line(untimed.toString(), calleeKey), calls))
        assertTrue(calls.isEmpty())
    }

    /** A chat line: the envelope text is the inner payload (armored or plaintext), signed by [signer] over that text. */
    private fun line(payload: String, signer: String, envelopeFrom: String = callee): String = JSONObject()
        .put("text", payload).put("from", envelopeFrom)
        .put("signMessage", BeamioNativeEthSigner.signEip191(signer, payload)!!).toString()

    private fun realApi(calls: MutableList<String>): (String, String) -> JSONObject = { sid, armor ->
        calls.add(sid)
        val key = if (sid == "cv-sid") cv.priv else if (sid == "cV-sid") cV.priv else error("unknown sid $sid")
        JSONObject().put("ok", true).put("plaintext", decryptWith(key, armor))
    }

    private fun decide(line: String, calls: MutableList<String>, active: Boolean = false, callIdArg: String = callId): VoiceV4OutgoingRefusal.Action? =
        VoiceV4OutgoingRefusal.decide(line, callee, offer(), callIdArg, sessionId, caller, active, realApi(calls))

    @Test fun encryptedDeclineFromTheCalleeIsOpenedWithTheCallsOwnTempKeyAndEndsTheRing() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined").toString())
        assertEquals(VoiceV4OutgoingRefusal.Action.CALL_REJECTED, decide(line(payload, calleeKey), calls))
        assertEquals(listOf("cv-sid"), calls)
    }

    @Test fun encryptedBusyIsItsOwnAction() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, inner("voice_call_reject_v1", "busy").toString())
        assertEquals("assertion B1: a verified busy refusal maps to CALL_BUSY, not CALL_REJECTED",
            VoiceV4OutgoingRefusal.Action.CALL_BUSY, decide(line(payload, calleeKey), calls))
    }

    @Test fun encryptedTimeoutEndsTheRingAsTimedOut() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, inner("voice_call_timeout_v1", "timeout").toString())
        assertEquals(VoiceV4OutgoingRefusal.Action.CALL_TIMED_OUT, decide(line(payload, calleeKey), calls))
    }

    @Test fun base64WrappedEnvelopeIsOpenedToo() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined").toString())
        val wrapped = java.util.Base64.getEncoder().encodeToString(line(payload, calleeKey).toByteArray(Charsets.UTF_8))
        assertEquals(VoiceV4OutgoingRefusal.Action.CALL_REJECTED, decide(wrapped, calls))
        assertEquals(listOf("cv-sid"), calls)
    }

    @Test fun plaintextInnerIsAcceptedWithoutAnyDecryption() {
        val calls = mutableListOf<String>()
        val payload = inner("voice_call_reject_v1", "declined").toString()
        assertEquals(VoiceV4OutgoingRefusal.Action.CALL_REJECTED, decide(line(payload, calleeKey), calls))
        assertTrue(calls.isEmpty())
    }

    @Test fun activeCallNeverOpensTheInnerLayer() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined").toString())
        assertNull(decide(line(payload, calleeKey), calls, active = true))
        assertTrue("no decrypt once the call is active", calls.isEmpty())
    }

    @Test fun otherCallIdOrSessionIsIgnored() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined").toString())
        assertNull(decide(line(payload, calleeKey), calls, callIdArg = "other-call"))
        val wrongSession = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined").put("sessionId", "other").toString())
        assertNull(decide(line(wrongSession, calleeKey), calls))
    }

    @Test fun refusalSignedByAnyoneButThePeerIsIgnored() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined").toString())
        // Signed by the caller's own key while claiming the callee as sender: the signer does not match.
        assertNull(decide(line(payload, callerKey), calls))
    }

    @Test fun nonRefusalTypesReasonsAndProtocolsAreIgnored() {
        val calls = mutableListOf<String>()
        val accept = encryptTo(cv.pub, inner("voice_call_accept_v1", "declined").toString())
        assertNull(decide(line(accept, calleeKey), calls))
        val wrongReason = encryptTo(cv.pub, inner("voice_call_timeout_v1", "declined").toString())
        assertNull(decide(line(wrongReason, calleeKey), calls))
        val proto3 = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined", proto = 3).toString())
        assertNull(decide(line(proto3, calleeKey), calls))
    }

    @Test fun innerFromOrToMustBeThePeerAndThisDevice() {
        val calls = mutableListOf<String>()
        val fromCaller = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined", from = caller).toString())
        assertNull(decide(line(fromCaller, calleeKey), calls))
        val wrongTo = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined", to = callee).toString())
        assertNull(decide(line(wrongTo, calleeKey), calls))
    }

    /** A device that is not the caller of this offer admits no refusal and opens no inner layer. */
    @Test fun deviceThatIsNotTheCallerOfTheOfferIgnoresTheRefusal() {
        val calls = mutableListOf<String>()
        val payload = encryptTo(cv.pub, inner("voice_call_reject_v1", "declined").toString())
        assertEquals("precondition N1c: the same refusal is admitted on the caller device",
            VoiceV4OutgoingRefusal.Action.CALL_REJECTED, decide(line(payload, calleeKey), calls))
        val notCalls = mutableListOf<String>()
        assertNull("assertion N1d: the callee-side device (local is not the offer's from) admits nothing",
            VoiceV4OutgoingRefusal.decide(line(payload, calleeKey), callee, offer(), callId, sessionId, callee, false, realApi(notCalls)))
        assertTrue("assertion N1e: no decrypt when the local device is not the caller", notCalls.isEmpty())
    }

    /** The raw-line pre-filter must not drop an encrypted refusal before the V4 check (B). */
    @Test fun encryptedRefusalIsHandedToTheV4SideBeforeTheRawLinePrefilter() {
        val source = File("src/main/java/com/beamio/app/BeamioNativeVoiceSignaling.kt").readText()
        val handOff = source.indexOf("VoiceV4PeerDecline.deliver(line, from)")
        val prefilter = source.indexOf("if (!line.contains(\"voice_call_accept_v1\") && !line.contains(\"voice_call_reject_v1\")")
        assertTrue("hand-off must exist", handOff > 0)
        assertTrue("hand-off must come before the raw-line prefilter", handOff < prefilter)
        assertFalse("hand-off must not depend on the raw line text", source.substring(handOff - 80, handOff).contains("if (line.contains"))
        assertTrue("the v3 dialer path must stay in place", source.contains("dialerDidReceiveRejectV3(context, type,"))
    }
}
