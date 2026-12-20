package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** C/A2: relay choice is warm first, and a live probe runs only when no pool node is warm. */
class VoiceV4RelayLiveOneTest {
    private val pool = listOf(
        BeamioVoiceV3.Relay("ALPHA", "203.0.113.10", "armor-alpha"),
        BeamioVoiceV3.Relay("BRAVO", "203.0.113.20", "armor-bravo"),
    )

    @Test fun warmNodeIsReturnedWithoutAnyProbe() {
        var probes = 0
        val picked = BeamioVoiceV3.RelayNodes.liveOne(pool, emptySet(),
            warm = { setOf("203.0.113.20") },
            probe = { _, _ -> probes++; null })
        assertEquals("BRAVO", picked?.domain)
        assertEquals(0, probes)
    }

    @Test fun probeRunsOnlyWhenNoPoolNodeIsWarm() {
        var probes = 0
        val picked = BeamioVoiceV3.RelayNodes.liveOne(pool, emptySet(),
            warm = { emptySet() },
            probe = { nodes, _ ->
                probes++
                nodes.firstOrNull { it.ip == "203.0.113.10" }
            })
        assertEquals("ALPHA", picked?.domain)
        assertEquals(1, probes)
    }

    @Test fun unprobedNodeIsNeverReturned() {
        val picked = BeamioVoiceV3.RelayNodes.liveOne(pool, emptySet(),
            warm = { emptySet() },
            probe = { _, _ -> null })
        assertNull(picked)
    }
}
