package com.beamio.app.nativekey

import org.json.JSONObject

/**
 * Shell bridge entries outside the SDK that are refused while the device has no native key (spec 25.26.4b, T-161;
 * rule 2026-11-12). The check runs before the entry reads its argument. The only exception is the refusal reply itself:
 * for postPgpCiphertext it parses the payload for one field, `requestId`, and reads nothing else. A payload that
 * does not parse adds no requestId and never throws, so the refusal still goes out.
 *
 * - G0 (no native record): `no_key`.
 * - G1 (a record, this session not initialised) answers `not_ready`.
 * - Ready session (G2): passes whatever the vault holds; see [answer].
 * - Unknown (chat SDK without native key support): pass through, the behaviour before this change.
 *
 * `saveRecoveryQrToPhotos` and `registerPushDeviceHttp` from the iOS list have no Android entry; `scanRecoveryQr` was
 * removed from the Android shell .
 */
object ShellNoKeyGate {
    const val NO_KEY = "no_key"
    const val NOT_READY = "not_ready"

    val GATED: Set<String> = setOf(
        // calls
        "prepareSystemCall", "cancelPreparedSystemCall", "startSystemCall", "reportIncomingSystemCall", "endSystemCall",
        "voiceV4AcceptReceived", "voiceV4ResumeAnswer", "voiceV4Hangup", "voiceV4CreateOffer", "voiceV4DecryptInner",
        // chat notifications
        "clearOfflineChatAlerts", "notifyBackgroundChat",
        // PGP material
        "postPgpCiphertext", // setNativeChatPgpSecrets removed
        // node configuration: setNativeVoiceRelayNodes and setNativeSiNodeRoster moved out of the gate by vc202 B (approved 2026-12-18)
        // signing reply, push binding
        "chatModuleSignResponse", "bindPushIdentity",
        // scanRecoveryQr removed from the shell
        // (2026-11-14, spec r3cy §25.26.4b additions): call-related entries refused like the calls above
        "notifyVoiceMicReady", "queryIncomingCallOutcome", "startNativeVoiceMic", "cacheCallerAvatars",
    )

    /**
     * The refusal reply for a gated [entry]. [payload] is the page's request JSON; its `requestId` is echoed only when present
     * and non-blank. `action`, `ok` and `error` are unchanged.
     */
    fun refusalReply(entry: String, code: String, payload: String): JSONObject {
        val reply = JSONObject().put("action", entry).put("ok", false).put("error", code)
        val requestId = runCatching { JSONObject(payload.ifBlank { "{}" }).optString("requestId", "") }.getOrDefault("")
        if (requestId.isNotEmpty()) reply.put("requestId", requestId)
        return reply
    }

    /**
     * The refusal code for [entry], or `null` to let it run.
     *
     * A ready SDK session passes at once and the vault is not read: the page's own sync of the unlocked wallet makes the
     * session ready, while the native vault is written only by a native import or an older migration and may be empty.
     * Otherwise the G0 / G1 rules apply (spec §25.26.4c).
     */
    fun answer(entry: String, backend: NativeKeyBackend = NativeKeyBackends.current): String? {
        if (entry !in GATED) return null
        if (backend.sessionReady() == true) return null
        return when {
            // VC202 plan A: a shell signal (accepted mnemonic or legal stored eoa) is a key for the gate; no key means onboarding.
            backend.hasKey() == false -> if (NativeMnemonicAcceptance.hasKeySignal()) NOT_READY else NO_KEY
            backend.hasKey() == true && backend.sessionReady() == false -> NOT_READY
            else -> null
        }
    }
}
