package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Item 2 red tests: offer/accept channels carry [relayArmor]; ready announces keyIDs derived from those armors;
 * Port/ownRelay still use keyID domains. Accept must not require [*_pay] for ChannelState admission.
 */
class VoiceV4RelayArmorHostTest {
    @get:Rule val fixtures = VoiceV4RelayTestFixtures.rule()

    private fun wire() = JSONObject(checkNotNull(javaClass.classLoader
        ?.getResource("voice-v4/vectors/wire/offer-accept.json")).readText())

    @Test fun offer_and_accept_channels_carry_relayArmor_not_legacy_relay() {
        val body = wire()
        val offer = body.getJSONObject("offer")
        val accept = body.getJSONObject("accept")
        for (role in listOf("cv", "cV")) {
            val c = offer.getJSONObject(role)
            assertTrue(c.has("relayArmor"))
            assertFalse(c.has("relay"))
            assertNotNull(VoiceV4RelayKeyIds.of(c.getString("relayArmor")))
        }
        for (role in listOf("ev", "eV")) {
            val c = accept.getJSONObject(role)
            assertTrue(c.has("relayArmor"))
            assertFalse(c.has("relay"))
            assertNotNull(VoiceV4RelayKeyIds.of(c.getString("relayArmor")))
        }
        for (pay in listOf("cv_pay", "cV_pay", "ev_pay", "eV_pay")) {
            assertFalse(accept.has(pay))
        }
    }

    @Test fun channel_state_seeds_peer_table_from_relayArmor_keyIds() {
        val body = wire()
        val offer = body.getJSONObject("offer")
        val accept = body.getJSONObject("accept")
        val now = offer.getLong("createdAt") + 2_000L
        val caller = checkNotNull(VoiceV4ChannelState.create(offer, accept, offer.getString("from"), now,
            VoiceV4RelayTestFixtures.admission()) { VoiceV4RelayAnnounce.idOk(it) })
        val voiceKey = VoiceV4RelayKeyIds.of(accept.getJSONObject("ev").getString("relayArmor"))!!
        val videoKey = VoiceV4RelayKeyIds.of(accept.getJSONObject("eV").getString("relayArmor"))!!
        assertEquals(voiceKey, caller.peerRelay(0))
        assertEquals(videoKey, caller.peerRelay(1))
    }

    @Test fun callee_relays_choose_returns_armors_not_domains() {
        val armorA = VoiceV4RelayTestFixtures.hostRelays[0].armor
        val armorB = VoiceV4RelayTestFixtures.hostRelays[1].armor
        val nodes = VoiceV4RelayTestFixtures.hostRelays
        val picked = checkNotNull(VoiceV4CalleeRelays.selectFor(
            nodes, ownRoute = "-----BEGIN PGP PUBLIC KEY BLOCK-----\nown\n-----END PGP PUBLIC KEY BLOCK-----",
            callerRoute = "-----BEGIN PGP PUBLIC KEY BLOCK-----\ncaller\n-----END PGP PUBLIC KEY BLOCK-----",
            // Every table IP is warm, so the pick never probes: no network in a unit test.
            mailboxIp = null, warm = nodes.map { it.ip }))
        assertTrue(picked.first.contains("BEGIN PGP PUBLIC KEY"))
        assertTrue(picked.second.contains("BEGIN PGP PUBLIC KEY"))
        assertNull(VoiceV4RelayKeyIds.of(picked.first)?.takeIf { it == picked.first })
        assertNotNull(VoiceV4RelayKeyIds.of(picked.first))
        assertNotNull(VoiceV4RelayKeyIds.of(picked.second))
        assertTrue(picked.first == armorA || picked.first == armorB ||
            VoiceV4RelayTestFixtures.hostRelays.any { it.armor == picked.first })
    }

    @Test fun caller_offer_attaches_relayArmor_before_auth_sign() {
        val relays = VoiceV4RelayTestFixtures.hostRelays[0].armor to VoiceV4RelayTestFixtures.hostRelays[1].armor
        val signed = ArrayList<String>()
        val api = object : VoiceV4CallerOffer.Api {
            override fun prepare(sid: String): JSONObject {
                // Empty tempPgpFpr (no armor): SDK channelOk rejects non-empty fpr without tempPgpArmor.
                return JSONObject().put("ok", true).put("channel", JSONObject()
                    .put("sid", sid)
                    .put("key", "QQ==")
                    .put("wk", "QQ==")
                    .put("temp", "0x1111111111111111111111111111111111111111")
                    .put("tempPgpFpr", ""))
            }
            override fun sign(eoa: String, canonical: String): String? {
                signed.add(canonical)
                return BeamioNativeEthSigner.signEip191("11".repeat(32), canonical)
            }
            override fun forget(sid: String) = Unit
        }
        val ledger = VoiceV4BridgeLedger(VoiceV4RelayTestFixtures.admission())
        val eoa = "0x19e7e376e7c213b7e7e7e46cc70a5dd086daff2a"
        val to = "0x1563915e194d8cfba1943570603f7606a3115508"
        ledger.setRuntimeReady(eoa, true)
        val factory = VoiceV4CallerOffer(VoiceV4RelayTestFixtures.admission(), ledger, api) {
            ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
                .joinToString("") { b -> "%02x".format(b) }
        }
        val now = 1_796_256_002_000L
        val created = factory.create(eoa, to, now, relays)
        assertNotNull(created)
        val offer = created!!.second
        assertTrue(offer.getJSONObject("cv").has("relayArmor"))
        assertTrue(offer.getJSONObject("cV").has("relayArmor"))
        assertEquals(relays.first, offer.getJSONObject("cv").getString("relayArmor"))
        assertEquals(relays.second, offer.getJSONObject("cV").getString("relayArmor"))
        // SDK binds relayArmor inside channelsDigest (offerCanonical), not as a top-level authCanonical field.
        val offerCanon = network.conet.chat.VoiceV4Wire.offerCanonical(offer)
        assertTrue(offerCanon.contains("chansDigest:"))
        assertTrue(signed.contains(offerCanon))
    }
}
