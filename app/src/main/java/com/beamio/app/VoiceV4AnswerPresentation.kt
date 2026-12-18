package com.beamio.app

/**
 * Host-only answer presentation for the incoming V4 call (no protocol, bridge or PWA change).
 * Decides when the incoming full screen may close after a system Answer, and names the explicit
 * failure classes. Values carry no identity, body or call number, and no product code logs them.
 */
internal enum class AnswerFailure(val cause: String) {
    /** The answer could not be registered with the host session (bind, offer or intent refused). */
    ANSWER_EMPTY("connection_lost"),

    /** The held offer was refused by the host (busy, or a stale call pair). */
    INCOMING_REJECTED("connection_lost"),

    /** The held offer ran out of its window before the page took it. */
    WAIT_EXPIRED("connection_lost"),
}

internal object VoiceV4AnswerPresentation {
    /** Result of registering the answer. PENDING means the page is not ready; the held intent stays. */
    enum class Registration { REGISTERED, PENDING, FAILED }

    /** What the incoming screen does next. */
    enum class Step { CLOSE_AND_FOREGROUND, KEEP_WAIT, END_EXPLICIT }

    /**
     * REGISTERED with NEEDS_UNLOCK: the page must come forward, so the screen closes and the app is raised (b).
     * REGISTERED with ALLOW: the screen stays until the call is active (a) or ends (c).
     * PENDING: nothing is decided yet; the held intent is kept and the screen stays.
     * FAILED, DENY or an unknown verdict: an explicit end, never a silent exit.
     */
    fun afterRegistration(registration: Registration, verdict: AnswerAuthorization.Verdict?): Step =
        when (registration) {
            Registration.PENDING -> Step.KEEP_WAIT
            Registration.FAILED -> Step.END_EXPLICIT
            Registration.REGISTERED -> when (verdict) {
                AnswerAuthorization.Verdict.NEEDS_UNLOCK -> Step.CLOSE_AND_FOREGROUND
                AnswerAuthorization.Verdict.ALLOW -> Step.KEEP_WAIT
                AnswerAuthorization.Verdict.DENY, null -> Step.END_EXPLICIT
            }
        }

    /**
     * The page reported its unlock entry as interactive, and the host accepted it for this call (first time only).
     * The entry must be visible, so the incoming screen closes and the app is raised. Otherwise nothing changes.
     */
    fun afterUnlockShown(accepted: Boolean): Step =
        if (accepted) Step.CLOSE_AND_FOREGROUND else Step.KEEP_WAIT
}
