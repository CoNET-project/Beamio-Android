package com.beamio.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** Relay announce pure rules (protocol §1, §2, §3, §6, §14). Runtime wiring is covered by the call runtime tests. */
class VoiceV4RelayAnnounceTest {
    private val callId = "11111111111111111111111111111111"
    private val sessionId = "22222222222222222222222222222222"
    private val from = "0x00000000000000000000000000000000000000aa"

    private fun canonical(voice: String, video: String, seq: Long = 3L) = VoiceV4RelayAnnounce.readyCanonical(
        "voice_channel_ready_v3", callId, sessionId, from, 1_700_000_000_000L, seq, voice, video)

    @Test fun b6_ready_canonical_bytes() {
        val expected = listOf(
            "CoNET voice_frame_v2",
            "type:voice_channel_ready_v3",
            "callId:$callId",
            "sessionId:$sessionId",
            "from:$from",
            "at:1700000000000",
            "seq:3",
            "voiceRelay:NODE-A",
            "videoRelay:NODE-B",
        ).joinToString("\n")
        assertEquals(expected, canonical("NODE-A", "NODE-B"))
    }

    @Test fun b6_announce_signed_relay_values_are_covered() {
        val base = canonical("NODE-A", "NODE-B")
        assertFalse(base == canonical("NODE-C", "NODE-B"))
        assertFalse(base == canonical("NODE-A", "NODE-C"))
    }

    @Test fun b6_ready_canonical_prefix_matches_end_gate() {
        val frame = JSONObject()
            .put("type", "voice_channel_ready_v3").put("callId", callId).put("sessionId", sessionId)
            .put("from", from).put("at", 1_700_000_000_000L).put("seq", 3L)
        val endText = VoiceV4HangupGate.canonical(frame).split("\n")
        val readyText = canonical("NODE-A", "NODE-B").split("\n")
        assertEquals(endText, readyText.take(7))
    }

    @Test fun b6_node_identifier_format() {
        assertTrue(VoiceV4RelayAnnounce.idOk("A"))
        assertTrue(VoiceV4RelayAnnounce.idOk("NODE-1"))
        assertTrue(VoiceV4RelayAnnounce.idOk("A".repeat(63)))
        assertFalse(VoiceV4RelayAnnounce.idOk("A".repeat(64)))
        assertFalse(VoiceV4RelayAnnounce.idOk("node-1"))
        assertFalse(VoiceV4RelayAnnounce.idOk("aB"))
        assertFalse(VoiceV4RelayAnnounce.idOk("Ab"))
        assertFalse(VoiceV4RelayAnnounce.idOk("-A"))
        assertFalse(VoiceV4RelayAnnounce.idOk("A-"))
        assertFalse(VoiceV4RelayAnnounce.idOk("1.2.3.4"))
        assertFalse(VoiceV4RelayAnnounce.idOk(""))
        assertFalse(VoiceV4RelayAnnounce.idOk(null))
    }

    @Test fun b6_migrate_adopts_only_higher_seq() {
        val table = VoiceV4RelayAnnounce.Table.of(null, null)
        assertTrue(table.adopt(1, "NODE-A", "NODE-B"))
        assertFalse(table.adopt(1, "NODE-C", "NODE-D"))
        assertFalse(table.adopt(0, "NODE-C", "NODE-D"))
        assertTrue(table.adopt(2, "NODE-C", "NODE-D"))
        assertFalse(table.adopt(1, "NODE-E", "NODE-F"))
        assertEquals("NODE-C", table.voice)
        assertEquals("NODE-D", table.video)
    }

    @Test fun b6_first_ready_must_match_accept_seed() {
        val table = VoiceV4RelayAnnounce.Table.of("NODE-A", "NODE-B")
        assertFalse(table.adopt(1, "NODE-X", "NODE-B"))
        assertTrue(table.adopt(1, "NODE-A", "NODE-B"))
        assertEquals("NODE-A", table.voice)
    }

    @Test fun b6_invalid_announce_never_adopts() {
        val table = VoiceV4RelayAnnounce.Table.of(null, null)
        assertFalse(table.adopt(1, "bad", "NODE-B"))
        assertFalse(table.adopt(1, "NODE-A", "node-b"))
        assertNull(table.voice)
        val seeded = VoiceV4RelayAnnounce.Table.of("bad", null)
        assertNull(seeded.voice)
        assertTrue(seeded.adopt(1, "NODE-A", "NODE-B"))
    }

    /** Relay announce §14.7: three misses in a row ask for a replacement once; a ready attempt clears the count. */
    @Test fun b6_three_misses_in_a_row_report_once() {
        val failures = VoiceV4RelayAnnounce.EntryFailures()
        assertFalse(failures.attempt(false))
        assertFalse(failures.attempt(false))
        assertTrue(failures.attempt(false))
        assertFalse(failures.attempt(false))
        assertFalse(failures.attempt(true))
        assertFalse(failures.attempt(false))
        assertFalse(failures.attempt(false))
        assertTrue(failures.attempt(false))
    }

    /** b6_vectors (pure part): the shared relay-announce vector agrees with the rules byte for byte. */
    @Test fun b6_vectors_ready_canonical_and_identifier_rules() {
        val vector = JSONObject(checkNotNull(javaClass.classLoader?.getResource("voice-v4/vectors/wire/relay-announce.json")).readText())
        val ready = vector.getJSONObject("ready")
        for (side in listOf("caller", "callee")) {
            val item = ready.getJSONObject(side)
            val text = item.getString("canonical")
            val lines = text.split("\n")
            assertEquals("CoNET voice_frame_v2", lines[0])
            fun field(index: Int, key: String) = lines[index].removePrefix("$key:")
            val rebuilt = VoiceV4RelayAnnounce.readyCanonical(field(1, "type"), field(2, "callId"), field(3, "sessionId"),
                field(4, "from"), field(5, "at").toLong(), field(6, "seq").toLong(),
                field(7, "voiceRelay"), field(8, "videoRelay"))
            assertEquals(text, rebuilt)
            assertEquals(item.getString("canonicalSha256"), sha256Hex(text.toByteArray(Charsets.UTF_8)))
        }
        val regex: JSONArray = vector.getJSONArray("relayRegex")
        for (i in 0 until regex.length()) {
            val row = regex.getJSONObject(i)
            val expect = row.getString("expect") == "accept"
            assertEquals("relayRegex row $i (${row.getString("value")})", expect, VoiceV4RelayAnnounce.idOk(row.getString("value")))
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
