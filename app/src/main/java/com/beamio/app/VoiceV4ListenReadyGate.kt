package com.beamio.app

/** HTTP success opens a stream; only the bound SI voice_ready admits the listen. */
internal class VoiceV4ListenReadyGate {
    var ready: Boolean = false
        private set

    fun observe(event: VoiceV4SseParser.Event) {
        if (event == VoiceV4SseParser.Event.Ready) ready = true
    }
}
