package com.beamio.app.credential

import com.beamio.app.BridgeReqId
import org.json.JSONObject

/**
 * Routing and the pre-SDK refusals of `pwaWalletSync` and `nativeMnemonicPreread` (contract v3.3 §十一, §59(1)(c)(d);
 * errata E1: trustedOrigin is judged first, then the credential fields).
 *
 * - [normalize] finds the command in a flat body (`{type, ...}`) or a nested one (`{command: {type, ...}}`). Both shapes go through
 *   the trust gate; any other body returns null and keeps its existing path.
 * - [refusalBeforeSdk] decides, from the shell's own trust verdict, whether the request is refused before the SDK sees it. A null
 *   result means the request may be forwarded. The SDK owns the format, stale_seq and overwrite rules.
 * - Nothing here reads or returns a phrase; the refusal carries only `reqId` and the error code.
 */
object PageSyncRoute {
    const val PWA_SYNC = "pwaWalletSync"
    const val PREREAD = "nativeMnemonicPreread"
    /** PWA empty signal (spec r2.5.2 53): it changes native state (the narrow discard), so it is trust-gated like the other two. */
    const val PWA_EMPTY_SIGNAL = "pwaEmptySignal"
    const val UNTRUSTED_SOURCE = "untrusted_source"

    /** Passcode protocol v1 (frozen, §一第 6 条): the six commands the page sends; the shell only forwards them. */
    const val PASSCODE_PROVISION = "passcodeProvision"
    const val PASSCODE_UNLOCK = "passcodeUnlock"
    const val PASSCODE_CHANGE = "passcodeChange"
    const val PASSCODE_DISABLE = "passcodeDisable"
    const val NATIVE_REPAIR_PROVIDE = "nativeRepairProvide"
    const val PASSCODE_STATUS = "passcodeStatus"

    /**
     * Per-command allowed fields of the passcode commands, besides `type` and `reqId` (frozen protocol v1 §一第 6 条). A field
     * outside this list makes the request `bad_request` before the SDK sees it.
     */
    val PASSCODE_ALLOWED: Map<String, Set<String>> = mapOf(
        PASSCODE_PROVISION to setOf("eoa", "phrase", "passcode"),
        PASSCODE_UNLOCK to setOf("eoa", "passcode", "callId"), // callId optional: incoming-call unlock (chat interface spec 10/11)
        PASSCODE_CHANGE to setOf("eoa", "oldPasscode", "newPasscode"),
        PASSCODE_DISABLE to setOf("eoa", "passcode"),
        NATIVE_REPAIR_PROVIDE to setOf("eoa", "phrase", "passcode", "requestReqId"),
        PASSCODE_STATUS to setOf("eoa"),
    )

    /** Credential fields each passcode command may carry (lower case); the rest of [CREDENTIAL_FIELDS] is refused for it. */
    private val PASSCODE_CREDENTIAL: Map<String, Set<String>> = mapOf(
        PASSCODE_PROVISION to setOf("phrase", "passcode"),
        PASSCODE_UNLOCK to setOf("passcode"),
        PASSCODE_CHANGE to setOf("oldpasscode", "newpasscode"),
        PASSCODE_DISABLE to setOf("passcode"),
        NATIVE_REPAIR_PROVIDE to setOf("phrase", "passcode"),
        PASSCODE_STATUS to emptySet(),
    )

    val COMMANDS: Set<String> = setOf(PWA_SYNC, PREREAD, PWA_EMPTY_SIGNAL) + PASSCODE_ALLOWED.keys

    /**
     * Lower-case credential field names. Decision 9 (2026-12-01): pwaWalletSync refuses none of them (see [forbiddenFieldsFor]);
     * the other commands keep their refusals (`phrase` is not theirs, §59(1)(c)); the passcode fields are per command.
     */
    private val CREDENTIAL_FIELDS: Set<String> = setOf(
        "phrase", "mnemonic", "eoaprivatekey", "privatekeyhex", "recoverycode", "pin", "password",
        "passcode", "oldpasscode", "newpasscode",
    )

    /**
     * Credential fields refused for [command]. Decision 9 (2026-12-01, "除来源外都取消"): pwaWalletSync refuses none; the shell
     * checks the source only, and a key-like field or a phrase next to a cipher is forwarded. For a passcode command everything
     * except the fields that command carries; everything (phrase included) for the other two, which carry no phrase.
     */
    fun forbiddenFieldsFor(command: String): Set<String> = when {
        command == PWA_SYNC -> emptySet()
        command in PASSCODE_ALLOWED -> CREDENTIAL_FIELDS - (PASSCODE_CREDENTIAL[command] ?: emptySet())
        else -> CREDENTIAL_FIELDS
    }

    /** The fields a passcode command may carry, including `type` and `reqId`; null for every other command (no change to them). */
    fun allowedFieldsFor(command: String): Set<String>? = PASSCODE_ALLOWED[command]?.plus(setOf("type", "reqId"))

    /**
     * The flat form of a page-sync request, or null when [json] is not one. A nested `command` object is used only when its own
     * `type` is a page-sync command, so no other request changes shape.
     */
    fun normalize(json: String): JSONObject? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (root.optString("type") in COMMANDS) return root
        val nested = root.optJSONObject("command") ?: return null
        return if (nested.optString("type") in COMMANDS) nested else null
    }

    /**
     * Defence in depth (2026-11-22): a page never supplies `trustedOrigin`. Every page body that goes to the SDK
     * is stripped first; only a page-sync command that passed [ShellCredentialTrust] gets the shell's own marker set again
     * (see [channelAnswer] and handlePageSyncCommand). Covers the top level and a nested `command` object.
     */
    fun stripPageTrustedOrigin(body: JSONObject): JSONObject {
        body.remove("trustedOrigin")
        body.optJSONObject("command")?.remove("trustedOrigin")
        return body
    }

    /** Text form for raw messages (shellRecord). Returns [json] unchanged when no `trustedOrigin` is present or it is not JSON. */
    fun stripPageTrustedOriginText(json: String): String {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return json
        val nested = o.optJSONObject("command")
        if (!o.has("trustedOrigin") && (nested == null || !nested.has("trustedOrigin"))) return json
        stripPageTrustedOrigin(o)
        return o.toString()
    }

    /**
     * JavascriptInterface channel (CashTreesAndroid.chatModuleCommand, every frame can call it, no frame or origin check):
     * page-sync and passcode commands are refused here, before the SDK. The PWA sends them on window.BeamioShellRecord
     * (Android has no chat-module path for them), which carries the origin and main-frame checks. Other commands: null.
     */
    fun refusalOnJsInterface(json: String): JSONObject? {
        val body = normalize(json) ?: return null
        return WalletCredentialGate.refusal(BridgeReqId.valid(body.opt("reqId")), UNTRUSTED_SOURCE)
    }

    /**
     * The refusal to answer before anything reaches the SDK, or null when the request may be forwarded.
     * [trusted] is the shell's own verdict (the page's `trustedOrigin` is never read here).
     */
    fun refusalBeforeSdk(body: JSONObject, trusted: Boolean): JSONObject? {
        val rid = BridgeReqId.valid(body.opt("reqId"))
        if (!trusted) return WalletCredentialGate.refusal(rid, UNTRUSTED_SOURCE)
        val command = body.optString("type")
        if (WalletCredentialGate.keyFieldNames(body, forbiddenFieldsFor(command)).isNotEmpty()) {
            return WalletCredentialGate.refusal(rid, WalletCredentialGate.KEY_OVER_BRIDGE_REFUSED)
        }
        // Passcode commands: any field outside the command's own list is a shape error (frozen protocol v1 §一第 6 条).
        allowedFieldsFor(command)?.let { allowed ->
            if (body.keys().asSequence().any { it !in allowed }) return WalletCredentialGate.refusal(rid, WalletCredentialGate.BAD_REQUEST)
        }
        // Cold-start single variable (Beamio cold-start protocol, rule 3): a cipher
        // (JSON null is no cipher) is a valid hand-over only together with its passcode as a string. Otherwise bad_request, before
        // the SDK sees it, and nothing is stored. Mirrors the iOS gate (PwaWalletSyncBridge.swift:177–191 @ iOS fad38a3).
        if (command == PWA_SYNC && body.has("cipher") && !body.isNull("cipher") && body.opt("passcode") !is String) {
            return WalletCredentialGate.refusal(rid, WalletCredentialGate.BAD_REQUEST)
        }
        return null
    }

    /**
     * Decision 13 (2026-12-01, 第十一批): a trusted pwaWalletSync that carries a plaintext `phrase` next to a cipher forwards only
     * the cipher. The phrase is removed (top level, any letter case); nothing else changes. Other commands are returned unchanged.
     */
    fun dropPlaintextBesideCipher(body: JSONObject): JSONObject {
        if (body.optString("type") != PWA_SYNC) return body
        // A cipher is present when the key holds a value; a JSON null is no cipher, and then the phrase is the only copy and stays.
        if (!body.has("cipher") || body.isNull("cipher")) return body
        body.keys().asSequence().filter { it.lowercase() == "phrase" }.toList().forEach { body.remove(it) }
        return body
    }

    /**
     * The shell's log line for a page-sync request (NE-07, E6): the command, the trust outcome, the reqId and the error code only.
     * It never takes the reply, so a phrase or an address from the SDK cannot reach the log through this line.
     */
    fun logLine(command: String, trusted: Boolean, reqId: Any?, error: String?): String =
        "$command gate trusted=$trusted reqId=${reqId ?: "null"} error=${error ?: "none"}"

    /**
     * The answer on a trusted WebMessage channel (ShellRecordChannel). [trusted] is the shell's verdict from the channel's own
     * sourceOrigin and isMainFrame. A refusal is returned and [sdk] is not called. Otherwise the page's own `trustedOrigin` is
     * dropped, the shell's marker is set, and the SDK's bare ack is returned unchanged. A null answer means the SDK gave none
     * (the page's own timeout decides; no answer code is invented here).
     */
    fun channelAnswer(body: JSONObject, trusted: Boolean, sdk: (JSONObject) -> JSONObject?): JSONObject? {
        body.remove("trustedOrigin")
        refusalBeforeSdk(body, trusted)?.let { return it }
        dropPlaintextBesideCipher(body) // decision 13: only the cipher goes on when both are present
        body.put("trustedOrigin", true)
        return sdk(body)
    }
}
