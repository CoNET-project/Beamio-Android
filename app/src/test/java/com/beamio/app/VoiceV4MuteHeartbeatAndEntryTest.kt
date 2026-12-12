package com.beamio.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Items 7–8: mute heartbeat cadence and entry exclude are already present; lock the contracts. */
class VoiceV4MuteHeartbeatAndEntryTest {
    private fun source(name: String): String {
        val roots = listOf(
            File("app/src/main/java/com/beamio/app/$name"),
            File("src/main/java/com/beamio/app/$name"),
        )
        return roots.first { it.isFile }.readText()
    }

    @Test fun mute_heartbeat_interval_is_one_second() {
        val media = source("VoiceV4AndroidMedia.kt")
        assertTrue(
            "muted uplink must pace frames at 1_000 ms",
            media.contains("if (muted && now - lastMutedAt < 1_000L) continue"),
        )
        assertTrue(media.contains("if (muted) lastMutedAt = now"))
    }

    @Test fun http_port_excludes_mailbox_and_relay_ips() {
        val http = source("VoiceV4HttpPort.kt")
        assertTrue("choose must take an exclude set", http.contains("fun choose(exclude: Set<String>)"))
        assertTrue("entry pool must drop own mailbox IP", http.contains("sec.mailboxIp"))
        assertTrue("entry pool must drop announced relay.ip", http.contains("relay.ip"))
        assertTrue(
            "random entry must exclude peer mailbox + own mailbox + relay",
            http.contains("blocked + relay.ip"),
        )
    }
}
