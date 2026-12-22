package com.beamio.app

/**
 * Incoming-call title rule (v116 §135, transitional, three ends alike).
 * Title: the verified @tag, else the verified `from` short address. Secondary text: the claimed tag, labelled as unverified
 * (localized string resource), never a title and never used for a name lookup.
 */
object IncomingCallTitle {
    /** Title from the verified address; blank when there is none (the caller then uses its default). */
    fun title(verifiedAddress: String): String =
        if (verifiedAddress.isBlank()) "" else BeamioVoiceOfferIdentity.shortAddress(verifiedAddress.trim())

    /**
     * Title for a call (blank when unknown; the caller then uses its default). The verified exact-address BeamioTag
     * wins once adopted (vc202 F); before that, the verified address short form.
     */
    fun forCall(callId: String, sessionId: String): String =
        VerifiedCallerRegistry.tagFor(callId, sessionId).ifBlank {
            title(VerifiedCallerRegistry.addressFor(callId, sessionId))
        }

    /**
     * vc202 F: the exact-address BeamioTag becomes the title only while the call still rings. The claimed tag from a
     * push payload never comes through here; it stays the labelled secondary line. Returns true when adopted.
     */
    fun adoptVerifiedTag(callId: String, sessionId: String, tag: String, stillRinging: Boolean): Boolean {
        val t = tag.trim()
        if (!stillRinging || t.isEmpty() || (callId.isBlank() && sessionId.isBlank())) return false
        VerifiedCallerRegistry.putTag(callId, sessionId, t)
        return true
    }

    /**
     * H43 B1: a tag looked up by address. Only the exact verified address of this call adopts it, so a lookup that lands
     * before the verified-tag refresh titles the call instead of showing up as an unverified claim.
     */
    fun adoptLookedUp(callId: String, sessionId: String, address: String, tag: String, stillRinging: Boolean): Boolean {
        val verified = VerifiedCallerRegistry.addressFor(callId, sessionId)
        if (verified.isBlank() || !verified.equals(address.trim(), ignoreCase = true)) return false
        return adoptVerifiedTag(callId, sessionId, tag, stillRinging)
    }

    /** Main title of a ringing call: [forCall], else the reported peer address short form, else [generic]. */
    fun mainTitle(callId: String, sessionId: String, peerAddress: String, generic: String): String =
        forCall(callId, sessionId).ifBlank { title(peerAddress) }.ifBlank { generic }

    /**
     * Secondary line for a claimed tag that is still unverified: [label] adds the localized wording. Null when there
     * is no claim, or when the claim is the [verifiedTag] of this call (that one is the title, never labelled).
     */
    fun secondary(claimedTag: String, verifiedTag: String, label: (String) -> String): String? {
        val claimed = claimedTag.trim()
        if (claimed.isEmpty()) return null
        val verified = verifiedTag.trim().removePrefix("@")
        if (verified.isNotEmpty() && claimed.removePrefix("@").equals(verified, ignoreCase = true)) return null
        return label(claimed)
    }
}

/**
 * The verified `from` of each incoming call, keyed by callId and sessionId. Written only from the
 * shell-verified offer path (never from a PWA-reported display), removed at the terminal cleanup.
 * Every incoming title, Person name, avatar key and Telecom display name reads this one source.
 */
object VerifiedCallerRegistry {
    private val byKey = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** The verified exact-address BeamioTag per call (vc202 F); never a push-payload claimed tag. */
    private val tagByKey = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val ADDRESS = Regex("^0x[0-9a-f]{40}$")

    fun put(callId: String, sessionId: String, from: String) {
        val addr = from.trim().lowercase()
        if (!ADDRESS.matches(addr)) return
        if (callId.isNotBlank()) byKey[callId] = addr
        if (sessionId.isNotBlank()) byKey[sessionId] = addr
    }

    /** The verified address for the call, or "" when none is known. */
    fun addressFor(callId: String, sessionId: String): String =
        byKey[callId] ?: byKey[sessionId] ?: ""

    /** Records the verified exact-address tag for the call (vc202 F). */
    fun putTag(callId: String, sessionId: String, tag: String) {
        val t = tag.trim()
        if (t.isEmpty()) return
        if (callId.isNotBlank()) tagByKey[callId] = t
        if (sessionId.isNotBlank()) tagByKey[sessionId] = t
    }

    /** The verified tag for the call, or "" when none has been adopted. */
    fun tagFor(callId: String, sessionId: String): String =
        tagByKey[callId] ?: tagByKey[sessionId] ?: ""

    fun remove(callId: String, sessionId: String) {
        if (callId.isNotBlank()) byKey.remove(callId)
        if (sessionId.isNotBlank()) byKey.remove(sessionId)
        if (callId.isNotBlank()) tagByKey.remove(callId)
        if (sessionId.isNotBlank()) tagByKey.remove(sessionId)
    }
}
