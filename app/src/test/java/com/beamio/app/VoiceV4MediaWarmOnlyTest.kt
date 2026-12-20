package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** D: the media frame uses warm nodes only, never a live probe; an empty pool asks the SDK to warm and the frame drops. */
class VoiceV4MediaWarmOnlyTest {
    private val all = listOf(
        BeamioVoiceV3.Relay("ALPHA", "203.0.113.10", "armor-alpha"),
        BeamioVoiceV3.Relay("BRAVO", "203.0.113.20", "armor-bravo"),
    )

    @Test fun noWarmNodeMeansNoMediaCandidate() {
        assertEquals(emptyList<BeamioVoiceV3.Relay>(), warmMediaCandidates(all, emptySet(), emptySet()))
    }

    @Test fun onlyWarmNodesAreMediaCandidates() {
        assertEquals(listOf("BRAVO"), warmMediaCandidates(all, emptySet(), setOf("203.0.113.20")).map { it.domain })
    }

    @Test fun mediaFrameSourceNeverProbesLive() {
        val source = File("src/main/java/com/beamio/app/VoiceV4HttpPort.kt").readText()
        val frame = source.substringAfter("override fun mediaFrame(").substringBefore("override fun ", missingDelimiterValue = "")
        assertTrue("frame body must be read", frame.isNotEmpty())
        assertTrue("frame must ask the SDK to warm on empty", frame.contains("VoiceEntryWarmGate.request()"))
        assertTrue("frame must not live-probe", !frame.contains("liveOne") && !frame.contains("getRandomNode"))
        val eligible = source.substringAfter("override fun eligibleEntries(").substringBefore("override fun mailboxExclusionKeys(")
        assertTrue("media eligibility must not live-probe", !eligible.contains("liveOne") && !eligible.contains("getRandomNode"))
    }
}
