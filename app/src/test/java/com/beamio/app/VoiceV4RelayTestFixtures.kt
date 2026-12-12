package com.beamio.app

import network.conet.chat.BeamioChatPgpStore
import org.json.JSONObject
import org.junit.rules.ExternalResource
import java.util.Base64

/**
 * Installs the voice-v4 conformance export's synthetic infrastructure node table and
 * test-only mailbox key exclusion set for plain JVM unit tests that lack an Android Context.
 * Also wires [VoiceV4RelayKeyIds] so host code can resolve armor ↔ keyID without the SDK's
 * internal [network.conet.chat.BeamioGuardianNodeWatch.keyIdOfArmor].
 */
object VoiceV4RelayTestFixtures {
    private val loader = requireNotNull(VoiceV4RelayTestFixtures::class.java.classLoader)

    private fun readJson(relPath: String): JSONObject =
        JSONObject(requireNotNull(loader.getResourceAsStream("voice-v4/$relPath")).use {
            it.readBytes().toString(Charsets.UTF_8)
        })

    val nodes: List<BeamioChatPgpStore.SiNode> by lazy {
        val rows = readJson("vectors/wire/infra-node-table.json").getJSONArray("rows")
        (0 until rows.length()).map { i ->
            val r = rows.getJSONObject(i).getJSONObject("row")
            val armor = String(Base64.getDecoder().decode(r.getString("PGP")), Charsets.UTF_8)
            BeamioChatPgpStore.SiNode(
                ip = r.getString("ip_addr"),
                domain = r.getString("PGPKey"),
                region = r.getString("region"),
                armoredPublicKey = armor,
            )
        }
    }

    val hostRelays: List<BeamioVoiceV3.Relay> by lazy {
        nodes.map { BeamioVoiceV3.Relay(domain = it.domain, ip = it.ip, armor = it.armoredPublicKey) }
    }

    val mailboxKeyIds: Set<String> by lazy {
        val mb = readJson("fixtures/test-only-relay-pgp.json").getJSONArray("mailbox")
        (0 until mb.length()).map { mb.getJSONObject(it).getString("keyID").uppercase() }.toSet()
    }

    private val armorToKeyId: Map<String, String> by lazy {
        hostRelays.associate { it.armor.replace("\r", "").trim() to it.domain.uppercase() }
    }

    private val keyIdToArmor: Map<String, String> by lazy {
        hostRelays.associate { it.domain.uppercase() to it.armor }
    }

    fun install() {
        VoiceV4RelayKeyIds.override = { armor -> armorToKeyId[armor.replace("\r", "").trim()] }
        VoiceV4RelayKeyIds.overrideArmorByKeyId = { keyId -> keyIdToArmor[keyId.uppercase()] }
    }

    fun clear() {
        VoiceV4RelayKeyIds.clearOverrides()
    }

    internal fun admission(offerError: String? = null, acceptError: String? = null) = VoiceV4Admission(
        verifyOffer = { _, _, _ -> offerError },
        verifyAccept = { _, _, _, _ -> acceptError },
        openRelaySession = VoiceV4SdkVerifierTestHelper::openRelaySession,
        verifyReceived = VoiceV4SdkVerifierTestHelper::verifyReceived,
        matchesOutgoing = VoiceV4SdkVerifierTestHelper::matchesOutgoing,
        matchesIncoming = VoiceV4SdkVerifierTestHelper::matchesIncoming,
    )

    fun rule(): ExternalResource = object : ExternalResource() {
        override fun before() = install()
        override fun after() = clear()
    }

    /**
     * Temporary accept clone with stub `*_pay` objects so CallRuntime.openListen can still read pay
     * until item 3 drops accept pay and self-signs listen. Production fixtures omit `*_pay`.
     * [offer] supplies cv/cV channel temps (those channels live on the offer, not the accept).
     */
    fun withStubPays(accept: JSONObject, offer: JSONObject? = null): JSONObject {
        val copy = JSONObject(accept.toString())
        for (role in listOf("cv", "cV", "ev", "eV")) {
            if (!copy.has("${role}_pay")) {
                val channel = when {
                    copy.has(role) -> copy.getJSONObject(role)
                    offer != null && offer.has(role) -> offer.getJSONObject(role)
                    else -> null
                }
                val temp = channel?.optString("temp")?.takeIf { it.isNotEmpty() }
                    ?: channel?.optString("sid")?.takeIf { it.isNotEmpty() }
                    ?: "0x" + "00".repeat(20)
                copy.put("${role}_pay", JSONObject()
                    .put("role", role)
                    .put("temp", temp)
                    .put("notAfter", 0L)
                    .put("maxBytes", 0)
                    .put("maxSeconds", 0)
                    .put("sig", "stub"))
            }
        }
        return copy
    }
}
