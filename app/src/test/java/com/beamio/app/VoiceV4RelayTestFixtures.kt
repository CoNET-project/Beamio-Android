package com.beamio.app

import network.conet.chat.BeamioChatPgpStore
import org.json.JSONObject
import org.junit.rules.ExternalResource
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * Installs the voice-v4 conformance export's synthetic infrastructure node table and
 * test-only mailbox key exclusion set for plain JVM unit tests that lack an Android Context.
 * Also wires [VoiceV4RelayKeyIds] so host code can resolve armor ↔ keyID without the SDK's
 * internal [network.conet.chat.BeamioGuardianNodeWatch.keyIdOfArmor].
 */
object VoiceV4RelayTestFixtures {
    /** Ready sends run on the caller's thread, so a test's synchronous assertions after tick/start hold. */
    internal val inlineReadySender = VoiceV4ReadySender { it() }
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

    /** The SDK-verified table as the prefs hold it (`siNodesJson`): the shell reads only this table. */
    fun siNodesJson(): String {
        val arr = org.json.JSONArray()
        nodes.forEach {
            arr.put(JSONObject().put("ip", it.ip).put("domain", it.domain).put("region", it.region)
                .put("armoredPublicKey", it.armoredPublicKey))
        }
        return arr.toString()
    }

    /** Each [refreshNodeTable] moves the node-table clock this far on, so the table published before is always past its TTL. */
    private const val NODE_TABLE_STEP_MS = 2L * 3_600_000L
    private val nodeTableClock = AtomicLong(System.currentTimeMillis())

    /**
     * Test-only: moves the [BeamioVoiceV3.RelayNodes] clock past the table TTL, so the next read starts one refresh, then
     * waits until `all()` shows this fixture's table. Use [restoreNodeTableClock] when the test ends.
     */
    fun refreshNodeTable(timeoutMs: Long = 5_000L) {
        nodeTableClock.addAndGet(NODE_TABLE_STEP_MS)
        BeamioVoiceV3.RelayNodes.clock = nodeTableClock::get
        awaitNodeTable(timeoutMs)
    }

    /** Test-only: puts back the real clock and the SDK loader, so no test-injected clock or loader outlives its test. */
    fun restoreNodeTableClock() {
        BeamioVoiceV3.RelayNodes.clock = System::currentTimeMillis
        BeamioVoiceV3.RelayNodes.loader = null
    }

    /**
     * Polls `all()` until it shows this fixture's table; fails with the reason after [timeoutMs]. Every 500 ms without
     * it, the test clock moves one step on, so a refresh that recorded an old table as fresh is answered by a new one.
     */
    private fun awaitNodeTable(timeoutMs: Long) {
        // The SDK's parseSiNodes trims domain, region and armoredPublicKey; the expected table mirrors that.
        val trimmed = nodes.map {
            it.copy(domain = it.domain.trim(), region = it.region.trim(), armoredPublicKey = it.armoredPublicKey.trim())
        }
        val expected = BeamioVoiceV3.RelayNodes.relaysFrom(trimmed)
        val end = System.currentTimeMillis() + timeoutMs
        var nextStep = System.currentTimeMillis() + 500L
        while (BeamioVoiceV3.RelayNodes.all() != expected) {
            val nowMs = System.currentTimeMillis()
            if (nowMs >= end) {
                org.junit.Assert.fail("RelayNodes table did not show the fixture table within ${timeoutMs} ms after the clock moved")
            }
            if (nowMs >= nextStep) {
                nodeTableClock.addAndGet(NODE_TABLE_STEP_MS)
                nextStep = nowMs + 500L
            }
            Thread.sleep(10)
        }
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
