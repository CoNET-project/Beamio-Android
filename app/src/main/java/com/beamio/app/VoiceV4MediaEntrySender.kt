package com.beamio.app

import network.conet.chat.VoiceEntryNode
import network.conet.chat.VoiceEntryPool

/** One current entry candidate for either V4 or the legacy uplink. */
internal data class ShellEntryNode(val relay: BeamioVoiceV3.Relay) : VoiceEntryNode {
    override fun domain(): String = relay.domain.uppercase()
}

/** Structured response facts; synthetic acknowledgements never enter businessError. */
internal data class VoiceMediaPostResult(
    val reply: VoiceV4RelayReply,
    val elapsedMs: Long,
    val httpStatus: Int?,
    val gotResponse: Boolean,
    val businessError: String?,
) {
    val ok: Boolean get() = reply == VoiceV4RelayReply.Accepted && gotResponse && httpStatus == 200

    companion object {
        fun classify(httpStatus: Int?, gotResponse: Boolean, body: String, elapsedMs: Long): VoiceMediaPostResult {
            val json = if (httpStatus == 200) runCatching { org.json.JSONObject(body) }.getOrNull() else null
            val okTrue = json?.opt("ok") == true
            val businessError = if (httpStatus == 200 && gotResponse && json?.opt("ok") == false) {
                (json.opt("error") as? String)?.trim()?.takeIf(String::isNotEmpty)
            } else null
            val reply = when {
                httpStatus == 200 && okTrue -> VoiceV4RelayReply.Accepted
                httpStatus == 200 -> VoiceV4RelayReply.parse(httpStatus, body)
                else -> VoiceV4RelayReply.Unknown
            }
            return VoiceMediaPostResult(reply, elapsedMs, httpStatus, gotResponse, businessError)
        }
    }
}

/** One media frame's view of the routing material: read once per frame and used by every attempt of that frame. */
internal class MediaFrameSnapshot(
    val excluded: Set<String>,
    val candidates: List<BeamioVoiceV3.Relay>,
    val isUnreachable: (String) -> Boolean = { false },
)

/** Per-call SDK pool and bounded, serial media-frame sender shared by V4 and V3. */
internal class VoiceV4MediaEntrySender(
    private val eligibleEntries: (Set<String>) -> List<BeamioVoiceV3.Relay>,
    private val excludedKeys: () -> Set<String>,
    private val clockMs: () -> Long = System::currentTimeMillis,
    /** V4 frames: one snapshot read per frame. Null keeps the per-attempt reads of the V3 path. */
    val frameSnapshot: (() -> MediaFrameSnapshot)? = null,
) {
    /**
     * The snapshot of the V4 frame this thread is sending. The pool refills synchronously on the calling thread, so a
     * refill inside a V4 frame reads this snapshot and never the stored secrets. Set around one frame only.
     */
    private val frameInScope = ThreadLocal<MediaFrameSnapshot?>()

    private val pool = VoiceEntryPool<ShellEntryNode>({ count, excluded ->
        val frame = frameInScope.get()
        val blocked = excluded + (frame?.excluded ?: excludedKeys())
        val eligible = if (frame != null) {
            frame.candidates.filter {
                it.domain.uppercase() !in blocked && it.ip !in blocked && !frame.isUnreachable(it.ip)
            }
        } else {
            eligibleEntries(blocked)
        }
        eligible.asSequence()
            .distinctBy { it.domain.uppercase() }
            .shuffled()
            .take(count)
            .map(::ShellEntryNode)
            .toList()
    })

    data class FrameResult(val ok: Boolean, val terminal: Boolean, val attempts: Int, val reply: VoiceV4RelayReply)

    /** Preserve the legacy V3 media path and its existing six-second transport timeouts. */
    fun sendFrame(post: (BeamioVoiceV3.Relay) -> VoiceMediaPostResult): FrameResult =
        sendFrameInternal({ relay, _, _ -> post(relay) }, useFrameBudget = false)

    /** V4 media path: no concurrent fan-out and no wait between at most three budgeted POSTs. */
    fun sendFrame(post: (BeamioVoiceV3.Relay, Int, Int) -> VoiceMediaPostResult): FrameResult =
        sendFrame(post, prepare = {})

    /** Prepare media armor before computing the POST budget, so encryption time is included. */
    fun sendFrame(
        post: (BeamioVoiceV3.Relay, Int, Int) -> VoiceMediaPostResult,
        prepare: (BeamioVoiceV3.Relay) -> Unit,
    ): FrameResult = sendFrameInternal(post, useFrameBudget = true, prepare = prepare)

    private fun sendFrameInternal(
        post: (BeamioVoiceV3.Relay, Int, Int) -> VoiceMediaPostResult,
        useFrameBudget: Boolean,
        prepare: (BeamioVoiceV3.Relay) -> Unit = {},
    ): FrameResult {
        val frameStartedAt = if (useFrameBudget) clockMs() else 0L
        // A V4 frame reads its routing material once, here, and every attempt and refill of the frame uses that snapshot.
        val frame: MediaFrameSnapshot? = if (useFrameBudget) frameSnapshot?.invoke() else null
        val previousFrame = frameInScope.get()
        frameInScope.set(frame)
        val tried = linkedSetOf<String>()
        val pendingTransportFailures = ArrayList<Pair<String, VoiceMediaPostResult>>(3)
        var posts = 0
        var invalidSkips = 0
        var succeeded = false
        var terminal = false
        var finalReply: VoiceV4RelayReply = VoiceV4RelayReply.Unknown
        try {
            while (posts < MAX_MEDIA_ATTEMPTS_PER_FRAME && invalidSkips < MAX_INELIGIBLE_SKIPS_PER_FRAME) {
                val now = clockMs()
                val node = pool.next((frame?.excluded ?: excludedKeys()) + tried, now) ?: break
                val domain = node.domain()
                tried += domain
                val current = if (frame != null) {
                    frame.candidates.firstOrNull {
                        it.domain.equals(node.relay.domain, ignoreCase = true) && it.ip == node.relay.ip
                    }?.takeUnless { frame.isUnreachable(it.ip) }
                } else {
                    eligibleEntries(excludedKeys()).firstOrNull {
                        it.domain.equals(node.relay.domain, ignoreCase = true) && it.ip == node.relay.ip
                    }
                }
                if (current == null || isExcluded(current, frame?.excluded ?: excludedKeys())) {
                    pool.disqualify(domain)
                    invalidSkips++
                    continue
                }

                if (useFrameBudget) prepare(current)
                val (connectTimeoutMs, readTimeoutMs) = if (useFrameBudget) {
                    val elapsedMs = (clockMs() - frameStartedAt).coerceAtLeast(0L)
                    val remainingMs = (FRAME_BUDGET_MS.toLong() - elapsedMs).coerceAtLeast(0L).toInt()
                    if (remainingMs < MIN_ATTEMPT_BUDGET_MS) break
                    // One attempt is at most min(1.0 s, remaining - 0.5 s) in total. Connect and read both get that
                    // attempt total; the media POST cuts the connection at the same total (VoiceV4AttemptGuard).
                    val attemptMs = minOf(ATTEMPT_CAP_MS, remainingMs - ATTEMPT_RESERVE_MS)
                    attemptMs to attemptMs
                } else {
                    LEGACY_CONNECT_TIMEOUT_MS to LEGACY_READ_TIMEOUT_MS
                }

                posts++
                val result = post(current, connectTimeoutMs, readTimeoutMs)
                finalReply = result.reply
                val recordMs = if (result.ok) result.elapsedMs.toDouble() else 0.0
                val businessError = result.businessError
                if (result.ok) {
                    succeeded = true
                    pool.record(domain, recordMs, true, 200, true, null, false, clockMs())
                    break
                }
                if (result.gotResponse && result.httpStatus == 200 && !businessError.isNullOrBlank()) {
                    pool.record(domain, 0.0, false, 200, true, businessError, false, clockMs())
                    when (businessError) {
                        "target_voice_session_not_found", "voice_temp_reused" -> {
                            terminal = businessError == "voice_temp_reused"
                            break
                        }
                        "target_voice_session_closed", "session_conflict", "pool_full", "no_route", "unavailable" -> continue
                        else -> break
                    }
                } else {
                    pendingTransportFailures += domain to result
                }
            }
            pendingTransportFailures.forEach { (domain, result) ->
                pool.record(
                    domain = domain,
                    ms = 0.0,
                    ok = false,
                    httpStatus = result.httpStatus,
                    gotResponse = result.gotResponse,
                    businessError = null,
                    frameHadOtherSuccess = succeeded,
                    nowMs = clockMs(),
                )
            }
        } finally {
            if (previousFrame == null) frameInScope.remove() else frameInScope.set(previousFrame)
        }

        return FrameResult(succeeded, terminal, posts, finalReply)
    }

    private fun isExcluded(relay: BeamioVoiceV3.Relay, excluded: Set<String>): Boolean =
        relay.domain.uppercase() in excluded || relay.ip in excluded

    companion object {
        const val MAX_MEDIA_ATTEMPTS_PER_FRAME = 3
        const val MAX_INELIGIBLE_SKIPS_PER_FRAME = 6
        /** A5: one attempt is capped at this total (connect plus read)... */
        const val ATTEMPT_CAP_MS = 1_000
        /** ...and at the remaining frame time less this reserve. */
        const val ATTEMPT_RESERVE_MS = 500
        const val FRAME_BUDGET_MS = 2_000
        const val MIN_ATTEMPT_BUDGET_MS = 600
        private const val LEGACY_CONNECT_TIMEOUT_MS = 6_000
        private const val LEGACY_READ_TIMEOUT_MS = 6_000
    }
}
