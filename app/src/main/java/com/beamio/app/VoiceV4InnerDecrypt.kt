package com.beamio.app

import org.bouncycastle.openpgp.PGPEncryptedDataList
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPublicKeyEncryptedData
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** Select one retained caller sid by OpenPGP recipient key ID before native decryption. */
internal object VoiceV4InnerDecrypt {
    fun selectSid(offer: JSONObject, armor: String): String? {
      return try {
        if (armor.length !in 32..65_536 || !armor.startsWith("-----BEGIN PGP MESSAGE-----")) return null
        val factory = PGPObjectFactory(PGPUtil.getDecoderStream(ByteArrayInputStream(armor.toByteArray())),
            BcKeyFingerprintCalculator())
        val first = factory.nextObject()
        val encrypted = (first as? PGPEncryptedDataList) ?: (factory.nextObject() as? PGPEncryptedDataList) ?: return null
        val recipientIds = encrypted.encryptedDataObjects.asSequence()
            .filterIsInstance<PGPPublicKeyEncryptedData>().map { it.keyID }.toSet()
        if (recipientIds.size != 1 || 0L in recipientIds || encrypted.encryptedDataObjects.asSequence()
                .filterIsInstance<PGPPublicKeyEncryptedData>().none { it.isIntegrityProtected }) return null
        val matches = listOf("cv", "cV").mapNotNull { role ->
            val c = offer.getJSONObject(role)
            val ring = PGPPublicKeyRing(PGPUtil.getDecoderStream(ByteArrayInputStream(
                c.getString("tempPgpArmor").toByteArray())), BcKeyFingerprintCalculator())
            val keyIds = ring.publicKeys.asSequence().filter { it.isEncryptionKey }.map { it.keyID }.toSet()
            c.getString("sid").takeIf { recipientIds.single() in keyIds }
        }
        matches.singleOrNull()
      } catch (_: Exception) { null }
    }

    fun decrypt(ledger: VoiceV4BridgeLedger, call: VoiceV4BridgeLedger.Call, armor: String,
                api: (String, String) -> JSONObject = VoiceV4Keys.shared::decryptInner): JSONObject? {
        val offer = ledger.retainedOffer(call) ?: return null
        if (offer.optString("from") != call.eoa) return null
        val sid = selectSid(offer, armor) ?: return null
        val result = api(sid, armor)
        val plaintext = result.opt("plaintext") as? String ?: return null
        if (result.opt("ok") != true || plaintext.length !in 1..16_384 || ledger.retainedOffer(call) == null) return null
        return JSONObject().put("plaintext", plaintext)
    }
}
