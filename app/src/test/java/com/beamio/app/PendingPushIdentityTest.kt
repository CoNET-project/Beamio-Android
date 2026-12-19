package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** VC202 nokey root, plan A replay: the pending bindPushIdentity holds the last refused payload until it is cleared. */
class PendingPushIdentityTest {
    @Test fun lastSavedPayloadIsKeptUntilCleared() {
        PendingPushIdentity.clear()
        PendingPushIdentity.save("{\"eoa\":\"first\"}")
        PendingPushIdentity.save("{\"eoa\":\"second\"}")
        assertEquals("{\"eoa\":\"second\"}", PendingPushIdentity.peek())
        PendingPushIdentity.clear()
        assertNull(PendingPushIdentity.peek())
    }
}
