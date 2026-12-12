package com.beamio.app

/** Active V4 link ends only after both authenticated peer receive and accepted uplink are stale. */
internal class VoiceV4LinkHealth {
    private var active = false
    private var lastPeer = 0L
    private var lastUplink = 0L
    private var fired = false

    @Synchronized fun activate(nowMs: Long) {
        active = true
        lastPeer = nowMs
        lastUplink = nowMs
        fired = false
    }

    @Synchronized fun noteAuthenticatedPeerFrame(nowMs: Long) {
        if (active && !fired && nowMs > lastPeer) lastPeer = nowMs
    }

    @Synchronized fun noteAcceptedUplink(nowMs: Long) {
        if (active && !fired && nowMs > lastUplink) lastUplink = nowMs
    }

    /** Returns true once; callers must end Telecom, media, page and local sid immediately. */
    @Synchronized fun lost(nowMs: Long): Boolean {
        if (!active || fired || nowMs - lastPeer < 25_000L || nowMs - lastUplink < 25_000L) return false
        fired = true
        return true
    }
}
