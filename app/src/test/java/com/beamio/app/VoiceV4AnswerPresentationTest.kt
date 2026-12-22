package com.beamio.app

import com.beamio.app.VoiceV4AnswerPresentation.Registration
import com.beamio.app.VoiceV4AnswerPresentation.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the incoming screen may close after a system Answer, and the explicit failure classes. */
class VoiceV4AnswerPresentationTest {

    // Positive control (b): the SDK says unlock is needed, so the screen closes and the app is raised.
    @Test fun registeredWithUnlockNeededClosesAndRaises() {
        assertEquals(Step.CLOSE_AND_FOREGROUND,
            VoiceV4AnswerPresentation.afterRegistration(Registration.REGISTERED, AnswerAuthorization.Verdict.NEEDS_UNLOCK))
    }

    // Negative control for the click: an allowed answer keeps the screen until the call is active or ends.
    @Test fun registeredAllowedAnswerKeepsScreenUntilActive() {
        assertEquals(Step.KEEP_WAIT,
            VoiceV4AnswerPresentation.afterRegistration(Registration.REGISTERED, AnswerAuthorization.Verdict.ALLOW))
    }

    // Nothing closes before the answer is registered, even when unlock is the expected verdict.
    @Test fun pendingRegistrationKeepsHeldIntentAndScreen() {
        assertEquals(Step.KEEP_WAIT,
            VoiceV4AnswerPresentation.afterRegistration(Registration.PENDING, null))
        assertEquals(Step.KEEP_WAIT,
            VoiceV4AnswerPresentation.afterRegistration(Registration.PENDING, AnswerAuthorization.Verdict.NEEDS_UNLOCK))
    }

    // Negative control for the silent exit: a failed registration ends explicitly, whatever the verdict says.
    @Test fun failedRegistrationEndsExplicitly() {
        assertEquals(Step.END_EXPLICIT,
            VoiceV4AnswerPresentation.afterRegistration(Registration.FAILED, AnswerAuthorization.Verdict.ALLOW))
        assertEquals(Step.END_EXPLICIT,
            VoiceV4AnswerPresentation.afterRegistration(Registration.FAILED, AnswerAuthorization.Verdict.NEEDS_UNLOCK))
    }

    @Test fun deniedOrUnknownVerdictEndsExplicitly() {
        assertEquals(Step.END_EXPLICIT,
            VoiceV4AnswerPresentation.afterRegistration(Registration.REGISTERED, AnswerAuthorization.Verdict.DENY))
        assertEquals(Step.END_EXPLICIT,
            VoiceV4AnswerPresentation.afterRegistration(Registration.REGISTERED, null))
    }

    // The explicit failure classes reuse the existing terminal cause; no new cause value is introduced.
    @Test fun everyFailureClassUsesTheExistingConnectionLostCause() {
        for (failure in AnswerFailure.values()) {
            assertEquals("connection_lost", failure.cause)
        }
    }

    // The claimed tag is never a title: only a verified address is stored, and the tag only feeds the labelled secondary line.
    @Test fun claimedTagIsNeverStoredAsVerifiedCaller() {
        VoiceV4AnswerPresentationTestIds.registerClaimedTag()
        assertEquals("", VerifiedCallerRegistry.addressFor(VoiceV4AnswerPresentationTestIds.CALL, VoiceV4AnswerPresentationTestIds.SESSION))
        assertEquals("", IncomingCallTitle.title(""))
        assertEquals("@alice (Unverified)", IncomingCallTitle.secondary("@alice", "") { "$it (Unverified)" })
    }

    // Positive control: the page shows its unlock entry and the host accepts it, so the screen closes and the app is raised.
    @Test fun acceptedUnlockShownClosesAndRaises() {
        assertEquals(Step.CLOSE_AND_FOREGROUND, VoiceV4AnswerPresentation.afterUnlockShown(true))
    }

    // Not accepted (repeat or stale): nothing changes.
    @Test fun notAcceptedUnlockShownKeepsScreen() {
        assertEquals(Step.KEEP_WAIT, VoiceV4AnswerPresentation.afterUnlockShown(false))
    }
}

/** Ids for the registry test: unique per test so the process-wide registry stays independent. */
internal object VoiceV4AnswerPresentationTestIds {
    const val CALL = "call-l523-presentation"
    const val SESSION = "sess-l523-presentation"

    fun registerClaimedTag() {
        VerifiedCallerRegistry.put(CALL, SESSION, "@alice")
    }
}
