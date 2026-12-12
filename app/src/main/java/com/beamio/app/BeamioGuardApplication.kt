package com.beamio.app

import android.app.Application
import com.beamio.app.net.LegacyBeamioHostGuard
import network.conet.chat.VoiceV4AcceptFactory
import network.conet.chat.VoiceV4NativePayload
import network.conet.chat.VoiceV4RelaySession
import network.conet.chat.VoiceV4Wire

/**
 * Installs the legacy-host guard (2026-11-17) before any component of the process runs, including push wake-ups
 * (FirebaseMessagingService, call receivers, send-hold jobs) that can reach the chat SDK without MainActivity.
 */
class BeamioGuardApplication : Application() {
    internal val voiceV4Admission = VoiceV4Admission(
        verifyOffer = VoiceV4Wire::verifyOffer,
        verifyAccept = VoiceV4Wire::verifyAccept,
        openRelaySession = { offer, accept, localEoa, nowMs ->
            VoiceV4RelaySession.open(offer, accept, localEoa, nowMs)
        },
        verifyReceived = { offer, bridgeOffer, accept, localEoa, nowMs ->
            VoiceV4AcceptFactory.verifyReceived(offer, bridgeOffer, accept, localEoa, nowMs)
        },
        matchesOutgoing = { payload, offer, localEoa, nowMs ->
            VoiceV4NativePayload.matchesOutgoing(payload, offer, localEoa, nowMs)
        },
        matchesIncoming = { payload, offer, localEoa, nowMs ->
            VoiceV4NativePayload.matchesIncoming(payload, offer, localEoa, nowMs)
        },
    )

    override fun onCreate() {
        super.onCreate()
        LegacyBeamioHostGuard.install()
    }
}
