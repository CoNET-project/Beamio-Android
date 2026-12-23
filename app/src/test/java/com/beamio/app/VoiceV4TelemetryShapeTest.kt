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

    /** Every source line that carries a sink stage. */
    private fun sinkLines(text: String): List<String> =
        text.lines().filter { it.contains("voiceV4 enum opusInit") || it.contains("voiceV4 enum codecChange") || it.contains("voiceV4 enum hangup") }

    @Test
    fun sinkSentencesAreTheClosedSetEachWrittenOnce() {
        val found = sinkLiterals(media())
        assertEquals(allowed.size, found.size)
        assertEquals(allowed.toSet(), found.toSet())
    }

    @Test
    fun sinkLiteralsHaveNoTemplateAndNoNumber() {
        val fixedCall = Regex("""(?:(?:VoiceV4RxSource|VoiceV4CountTier)\.[A-Z]+ -> )?Log\.i\("BeamioVoiceCall", "voiceV4 enum (?:opusInit|codecChange|hangup) [A-Za-z]+=[a-z]+"\)""")
        for (line in sinkLines(media())) {
            assertTrue("not one fixed-literal call: $line", fixedCall.matches(line.trim()))
        }
        for (s in sinkLiterals(media())) {
            assertFalse("number in telemetry literal: $s", s.any { it.isDigit() })
        }
    }

    @Test
    fun telemetryLiteralsNameOnlyFixedEnumsAndTiers() {
        for (line in sinkLines(media())) {
            for (word in forbidden) {
                assertFalse("telemetry line must not mention '$word': $line", line.contains(word))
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
        for (sink in listOf("codecChange", "hangup")) for (s in VoiceV4RxSource.values()) {
            assertTrue(text.contains("VoiceV4RxSource.${s.name} -> Log.i(\"BeamioVoiceCall\", \"voiceV4 enum $sink rxSource=${s.name.lowercase()}\")"))
        }
        for (key in listOf("fec", "plc", "interrupt", "evict")) for (t in VoiceV4CountTier.values()) {
            assertTrue(text.contains("VoiceV4CountTier.${t.name} -> Log.i(\"BeamioVoiceCall\", \"voiceV4 enum hangup $key=${t.name.lowercase()}\")"))
        }
    }
}
