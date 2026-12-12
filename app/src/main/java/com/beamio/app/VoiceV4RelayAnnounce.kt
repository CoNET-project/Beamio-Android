package com.beamio.app

/**
 * Relay announce pure rules (protocol §1, §2, §3, §6, §14). Pure: no Context, no network, no clock.
 * The runtime uses these rules; they hold the node identifier format, the ready canonical text,
 * the consecutive-miss counter and the table that decides which announced relay pair is adopted.
 */
internal object VoiceV4RelayAnnounce {
    private val idRegex = Regex("^[A-Z0-9](?:[A-Z0-9-]{0,61}[A-Z0-9])?$")

    /** Node identifier (§1): node-table domain as one upper-case host label. No IP, no key. */
    fun idOk(id: String?): Boolean = id != null && idRegex.matches(id)

    /**
     * Ready canonical (§2): the same seven lines as the end frame, then voiceRelay and videoRelay after seq.
     * Byte for byte: "CoNET voice_frame_v2\ntype:..\ncallId:..\nsessionId:..\nfrom:..\nat:..\nseq:..\nvoiceRelay:..\nvideoRelay:..".
     */
    fun readyCanonical(type: String, callId: String, sessionId: String, from: String, atMs: Long, seq: Long,
                       voiceRelay: String, videoRelay: String): String = listOf(
        "CoNET voice_frame_v2", "type:$type", "callId:$callId", "sessionId:$sessionId", "from:$from",
        "at:$atMs", "seq:$seq", "voiceRelay:$voiceRelay", "videoRelay:$videoRelay",
    ).joinToString("\n")

    /**
     * Relay announce §14.7: counts consecutive listen attempts on one relay that ended without voice_ready. Reaching the
     * limit reports once and resets. A ready attempt clears the count.
     */
    class EntryFailures(private val limit: Int = LIMIT) {
        private var misses = 0

        /** Returns true when the relay has missed [limit] attempts in a row now. */
        @Synchronized fun attempt(gotReady: Boolean): Boolean {
            if (gotReady) { misses = 0; return false }
            misses += 1
            if (misses < limit) return false
            misses = 0
            return true
        }

        companion object { const val LIMIT = 3 }
    }

    /**
     * Relay table for one peer (§5, §6). Seeded from the accept when the accept carries relays (caller side).
     * Adoption needs a strictly higher seq (§6). While seq is 0 and a seeded value exists, the first ready must
     * equal the accept (§5.4: the callee's two values match the accept).
     */
    class Table private constructor(private val seedVoice: String?, private val seedVideo: String?) {
        enum class Verdict { ADOPT, STALE, INVALID }

        private var seq = 0L
        var voice: String? = seedVoice
            private set
        var video: String? = seedVideo
            private set

        /** Verdict for one verified announcement (§3, §6): invalid identifiers or a mismatch with the accept seed are INVALID. */
        @Synchronized fun verdict(announceSeq: Long, voiceRelay: String, videoRelay: String): Verdict = when {
            !idOk(voiceRelay) || !idOk(videoRelay) -> Verdict.INVALID
            announceSeq <= seq -> Verdict.STALE
            seq == 0L && seedVoice != null && seedVideo != null &&
                (voiceRelay != seedVoice || videoRelay != seedVideo) -> Verdict.INVALID
            else -> Verdict.ADOPT
        }

        /** Returns true only when the announcement is adopted. Invalid identifiers never adopt. */
        @Synchronized fun adopt(announceSeq: Long, voiceRelay: String, videoRelay: String): Boolean {
            if (verdict(announceSeq, voiceRelay, videoRelay) != Verdict.ADOPT) return false
            seq = announceSeq
            voice = voiceRelay
            video = videoRelay
            return true
        }

        companion object {
            /** Seeds may be null (callee side has nothing until the caller's first ready). */
            fun of(seedVoice: String?, seedVideo: String?): Table = Table(
                seedVoice.takeIf { idOk(it) }, seedVideo.takeIf { idOk(it) })
        }
    }
}
