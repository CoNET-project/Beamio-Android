package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure decision: not_approved ends explicitly; any other reason keeps the page fallback. NOT RUN under Gradle. */
class NativeAnswerFailureTest {
    /** answer_not_approved_ends_explicitly: the not-approved category ends the call explicitly, not by page fallback. */
    @Test fun answer_not_approved_ends_explicitly() {
        assertTrue(NativeAnswerFailure.endsExplicitly("CREATE_NOT_APPROVED"))
    }

    /** Every other build reason, and a missing one, keeps the page fallback. */
    @Test fun otherReasonsKeepPageFallback() {
        assertFalse(NativeAnswerFailure.endsExplicitly("CREATE_RELAY_KEY_CHECK_FAILED"))
        assertFalse(NativeAnswerFailure.endsExplicitly("CREATE_RELAY"))
        assertFalse(NativeAnswerFailure.endsExplicitly("SAVED_INVALID"))
        assertFalse(NativeAnswerFailure.endsExplicitly(null))
    }
}
