package com.beamio.app

import org.json.JSONObject

/**
 * Shell capability tokens outside the recovery and account-create ones (C7, contract). `voice.dial-reserve.v1` says this shell
 * runs the new dial order: prepare, wait for the dialer reply, then send the offer. A shell without it keeps the old order.
 * `pwa.embedded-ota.v1` is never declared here.
 */
internal object ShellVoiceCapabilities {
    const val DIAL_RESERVE = "voice.dial-reserve.v1"

    /** Appends [DIAL_RESERVE] to the `capabilities` array of [base] (the recovery and account-create answer), then returns it. */
    fun withVoiceTokens(base: JSONObject): JSONObject {
        base.getJSONArray("capabilities").put(DIAL_RESERVE)
        return base
    }
}
