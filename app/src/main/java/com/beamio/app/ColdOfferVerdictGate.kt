package com.beamio.app

/**
 * Non-pass key verdicts for incoming calls, by callId|sessionId, held in memory. A non-pass verdict blocks the ring of
 * that call whether it arrives before or after the offer is held. A later pass verdict removes the block. Any verdict
 * that is not `pass_*` counts as non-pass (fail closed). Entries expire after [ttlMs]; at most [maxEntries] are kept.
 * Pure: no Android types, and the caller passes the clock in.
 */
internal class ColdOfferVerdictGate(
    private val ttlMs: Long = TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    companion object {
        const val TTL_MS = 20 * 60_000L
        const val MAX_ENTRIES = 64
        fun isPass(verdict: String): Boolean = verdict.startsWith("pass_")
        private fun key(callId: String, sessionId: String): String = "$callId|$sessionId"
    }

    /** key → expiresAt, in insertion order. */
    private val nonPass = LinkedHashMap<String, Long>()

    /** Records a verdict. Returns true when it is non-pass, so the caller may clear a held slot. A pass removes any block. */
    @Synchronized fun record(callId: String, sessionId: String, verdict: String, now: Long): Boolean {
        val k = key(callId, sessionId)
        if (isPass(verdict)) {
            nonPass.remove(k)
            return false
        }
        nonPass.entries.removeAll { now >= it.value }
        nonPass.remove(k)
        nonPass[k] = now + ttlMs
        while (nonPass.size > maxEntries) nonPass.remove(nonPass.keys.first())
        return true
    }

    /** True while a non-pass verdict is on record for this call and has not expired. */
    @Synchronized fun blocks(callId: String, sessionId: String, now: Long): Boolean {
        val k = key(callId, sessionId)
        val expiresAt = nonPass[k] ?: return false
        if (now >= expiresAt) {
            nonPass.remove(k)
            return false
        }
        return true
    }
}
