package com.beamio.app

import network.conet.chat.BeamioConetChatModule

/**
 * Narrow seam for the SDK's `setNativeBusyProvider` (G1, contract). SDK 0.2.38 takes a non-null provider, so the sink's
 * parameter is non-null as well. [BeamioBusyProviderBinding.install] takes the sink; production passes nothing and gets the SDK sink.
 */
internal fun interface BeamioBusyProviderSink {
    fun setNativeBusyProvider(provider: (excludingCallId: String, excludingSessionId: String) -> Boolean)
}

internal object BeamioBusyProviderBinding {
    /** Registers [BeamioNativeBusy.provider] on [sink]. Called once the SDK is wired at cold start; the SDK calls the provider on its own thread. */
    fun install(sink: BeamioBusyProviderSink = SdkBusyProviderSink) {
        sink.setNativeBusyProvider(BeamioNativeBusy.provider())
    }
}

private object SdkBusyProviderSink : BeamioBusyProviderSink {
    override fun setNativeBusyProvider(provider: (excludingCallId: String, excludingSessionId: String) -> Boolean) {
        BeamioConetChatModule.setNativeBusyProvider(provider)
    }
}
