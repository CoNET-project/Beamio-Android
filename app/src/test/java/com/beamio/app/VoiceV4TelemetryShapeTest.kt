package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The V4 telemetry lines carry fixed enums and counts only: no call or session id, no address, no key, no payload.
 * Shape check over the source, with the named sinks of this change.
 */
class VoiceV4TelemetryShapeTest {
    private fun media(): String = File("src/main/java/com/beamio/app/VoiceV4AndroidMedia.kt").readText()

    private val forbidden = listOf("callId", "sessionId", "eoa", "address", "key", "payload", "sid", "relay")

    /**
     * The statements of the three telemetry sinks: each starts at its `voiceV4 enum` line and continues on the following
     * lines that open with a string literal (the Kotlin concatenation this change uses).
     */
    private fun telemetryLines(text: String): List<String> {
        val all = text.lines()
        val starts = listOf("voiceV4 enum opusInit=", "voiceV4 enum codec=", "voiceV4 enum hangup codec=")
        val out = ArrayList<String>()
        all.forEachIndexed { i, line ->
            if (starts.any { line.contains(it) }) {
                out.add(line)
                var j = i + 1
                while (j < all.size && all[j].trim().startsWith("\"")) { out.add(all[j]); j++ }
            }
        }
        return out
    }

    @Test
    fun telemetrySinksAreTheThreeNamedStatements() {
        val starts = telemetryLines(media()).filter { it.contains("voiceV4 enum") }
        assertEquals(3, starts.size)
    }

    @Test
    fun telemetryLinesNameOnlyFixedEnumsAndCounts() {
        for (line in telemetryLines(media())) {
            for (word in forbidden) {
                assertFalse("telemetry line must not mention '$word': $line", line.contains(word, ignoreCase = false))
            }
        }
    }

    @Test
    fun rxSourceIsWrittenWithFixedNamesOnly() {
        val text = media()
        assertTrue(text.contains("VoiceV4RxSource.NONE -> \"none\""))
        assertTrue(text.contains("VoiceV4RxSource.OPUS -> \"opus\""))
        assertTrue(text.contains("VoiceV4RxSource.BPCM -> \"bpcm\""))
    }
}
