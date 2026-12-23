package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The V4 telemetry lines carry fixed enums and count tiers only: no call or session id, no address, no key, no payload,
 * and no number. Shape check over the source, with the three telemetry sinks of this change: opusInit, codecChange, hangup.
 */
class VoiceV4TelemetryShapeTest {
    private fun media(): String = File("src/main/java/com/beamio/app/VoiceV4AndroidMedia.kt").readText()

    private val forbidden = listOf("callId", "sessionId", "eoa", "address", "key", "payload", "sid", "relay")

    /** The whole closed set of sentences the telemetry may write, each a fixed "stage key=value" literal. */
    private val allowed: List<String> = listOf(
        "opusInit result=ok", "opusInit result=fail",
        "codecChange codec=opus", "codecChange codec=bpcm",
        "codecChange rxSource=none", "codecChange rxSource=opus", "codecChange rxSource=bpcm",
        "hangup codec=opus", "hangup codec=bpcm",
        "hangup rxSource=none", "hangup rxSource=opus", "hangup rxSource=bpcm",
    ) + listOf("fec", "plc", "interrupt", "evict").flatMap { key ->
        listOf("none", "few", "many", "heavy").map { "hangup $key=$it" }
    }

    /** Every "voiceV4 enum" string literal of the three sinks, read from the source as a whole literal. */
    private fun sinkLiterals(text: String): List<String> =
        Regex("\"(voiceV4 enum (?:opusInit|codecChange|hangup) [^\"]*)\"").findAll(text)
            .map { it.groupValues[1].removePrefix("voiceV4 enum ") }
            .toList()

    @Test
    fun sinkSentencesAreTheClosedSetEachWrittenOnce() {
        val found = sinkLiterals(media())
        assertEquals(allowed.size, found.size)
        assertEquals(allowed.toSet(), found.toSet())
    }

    @Test
    fun sinkLiteralsHaveNoTemplateAndNoNumber() {
        val text = media()
        for (line in text.lines().filter { it.contains("voiceV4 enum opusInit") || it.contains("voiceV4 enum codecChange") || it.contains("voiceV4 enum hangup") }) {
            assertFalse("template in telemetry line: $line", line.contains("\$"))
        }
        for (s in sinkLiterals(text)) {
            assertFalse("number in telemetry literal: $s", s.any { it.isDigit() })
        }
    }

    @Test
    fun telemetryLiteralsNameOnlyFixedEnumsAndTiers() {
        for (s in sinkLiterals(media())) {
            for (word in forbidden) {
                assertFalse("telemetry literal must not mention '$word': $s", s.split(" ", "=").contains(word))
            }
        }
    }

    @Test
    fun countTiersMapEveryBoundary() {
        assertEquals(VoiceV4CountTier.NONE, voiceV4CountTier(0))
        assertEquals(VoiceV4CountTier.FEW, voiceV4CountTier(1))
        assertEquals(VoiceV4CountTier.FEW, voiceV4CountTier(9))
        assertEquals(VoiceV4CountTier.MANY, voiceV4CountTier(10))
        assertEquals(VoiceV4CountTier.MANY, voiceV4CountTier(99))
        assertEquals(VoiceV4CountTier.HEAVY, voiceV4CountTier(100))
        assertEquals(VoiceV4CountTier.NONE, voiceV4CountTier(-1))
        assertEquals(VoiceV4CountTier.NONE, voiceV4CountTier(Int.MIN_VALUE))
    }

    @Test
    fun rxSourceIsWrittenWithFixedNamesOnly() {
        val text = media()
        assertTrue(text.contains("VoiceV4RxSource.NONE -> Log.i(\"BeamioVoiceCall\", \"voiceV4 enum codecChange rxSource=none\")"))
        assertTrue(text.contains("VoiceV4RxSource.OPUS -> Log.i(\"BeamioVoiceCall\", \"voiceV4 enum hangup rxSource=opus\")"))
        assertTrue(text.contains("VoiceV4RxSource.BPCM -> Log.i(\"BeamioVoiceCall\", \"voiceV4 enum hangup rxSource=bpcm\")"))
    }
}
