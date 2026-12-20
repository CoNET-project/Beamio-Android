package com.beamio.app

import android.webkit.PermissionRequest

/**
 * Decides which WebView media requests the shell grants.
 *
 * Camera requests are granted as before. A microphone is granted only to a PWA-owned call (a connected Telecom call the
 * shell's own call screen does not own). Otherwise a microphone is granted only for a chat voice message that the user
 * started with a tap on the chat WebView, and only while the device is idle, the activity is in the foreground and both
 * the request origin and the main document are trusted. The shell records its own calls with its AudioRecord, so the
 * WebView microphone is never opened for ringing or native calls.
 */
internal object BeamioWebMicGate {
    /** A connected call exists in Telecom, and it is not the shell's own call. */
    fun pwaCallLive(telecomCallLive: Boolean, nativeCallLive: Boolean): Boolean =
        telecomCallLive && !nativeCallLive

    /** The resources of [requested] the shell may grant; others are refused. */
    fun allowedResources(requested: Array<String>, pwaCallLive: Boolean): Array<String> =
        requested.filter { res ->
            when (res) {
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> true
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> pwaCallLive
                else -> true
            }
        }.toTypedArray()

    fun refusesMicrophone(requested: Array<String>, allowed: Array<String>): Boolean =
        PermissionRequest.RESOURCE_AUDIO_CAPTURE in requested &&
            PermissionRequest.RESOURCE_AUDIO_CAPTURE !in allowed

    /** Snapshot of the call state read before a chat voice message may use the microphone. */
    data class CallSignals(
        val telecomRinging: Boolean = false,
        val telecomLive: Boolean = false,
        val nativeBusy: Boolean = false,
        val inCallLive: Boolean = false,
        val incomingShowing: Boolean = false,
        val incomingInFlight: Boolean = false,
        val voiceV4Busy: Boolean = false,
        val pageRinging: Boolean = false,
    ) {
        /** Busy when any signal is set. A ringing call counts, with or without its window. */
        val busy: Boolean
            get() = telecomRinging || telecomLive || nativeBusy || inCallLive ||
                incomingShowing || incomingInFlight || voiceV4Busy || pageRinging
    }

    /** Why a chat voice message is refused. [tag] is the fixed log value. */
    enum class VoiceDeny(val tag: String) {
        NOT_MIC_ONLY("not_mic_only"),
        NO_CREDENTIAL("no_credential"),
        UNTRUSTED_REQUEST_ORIGIN("untrusted_request_origin"),
        UNTRUSTED_MAIN_DOCUMENT("untrusted_main_document"),
        NOT_FOREGROUND("not_foreground"),
        CALL_BUSY("call_busy"),
    }

    data class VoiceInputs(
        val micOnly: Boolean,
        val originTrusted: Boolean,
        val mainDocumentTrusted: Boolean,
        val foreground: Boolean,
        val callBusy: Boolean,
        val credentialBound: Boolean,
    )

    /** The first failing condition, or null when the chat voice message may use the microphone. */
    fun voiceMessageDeny(i: VoiceInputs): VoiceDeny? = when {
        !i.micOnly -> VoiceDeny.NOT_MIC_ONLY
        !i.credentialBound -> VoiceDeny.NO_CREDENTIAL
        !i.originTrusted -> VoiceDeny.UNTRUSTED_REQUEST_ORIGIN
        !i.mainDocumentTrusted -> VoiceDeny.UNTRUSTED_MAIN_DOCUMENT
        !i.foreground -> VoiceDeny.NOT_FOREGROUND
        i.callBusy -> VoiceDeny.CALL_BUSY
        else -> null
    }
}
