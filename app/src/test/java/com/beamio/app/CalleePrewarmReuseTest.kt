package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The pre-selected callee relays are reused only under the reuse rules; any failed rule drops them. */
class CalleePrewarmReuseTest {
    private val account = "0x" + "ab".repeat(20)
    private val mailbox = "203.0.113.7"
    private val pair = "ARMOR-A" to "ARMOR-B"
    private val t0 = 1_765_000_000_000L

    private fun offer(callId: String) = JSONObject().put("callId", callId).put("to", account)

    private fun selected() = VoiceV4CalleeRelays.Selected(pair, setOf("198.51.100.1"), mailbox, account)

    private fun storeAt(callId: String, at: Long) = VoiceV4CalleeRelays.CalleePrewarm.store(offer(callId), selected(), at)

    private fun take(callId: String, now: Long, eoa: String? = account, box: String? = mailbox,
                     listed: Set<String> = setOf("ARMOR-A", "ARMOR-B")): Pair<String, String>? =
        VoiceV4CalleeRelays.CalleePrewarm.takeWith(offer(callId), now,
            { eoa?.let { it to box } }, { listed })

    @Test fun unchangedAccountMailboxAndListedNodesReuseTheSelection() {
        storeAt("c-fresh", t0)
        assertEquals(pair, take("c-fresh", t0 + 5_000L))
    }

    @Test fun reuseWindowIsNinetySecondsInclusive() {
        storeAt("c-edge", t0)
        assertEquals(pair, take("c-edge", t0 + 90_000L))
        storeAt("c-late", t0)
        assertNull(take("c-late", t0 + 90_001L))
    }

    @Test fun changedAccountDropsTheSelection() {
        storeAt("c-acct", t0)
        assertNull(take("c-acct", t0 + 1L, eoa = "0x" + "cd".repeat(20)))
    }

    @Test fun changedMailboxDropsTheSelection() {
        storeAt("c-box", t0)
        assertNull(take("c-box", t0 + 1L, box = "203.0.113.99"))
    }

    @Test fun relayNoLongerListedDropsTheSelection() {
        storeAt("c-gone", t0)
        assertNull(take("c-gone", t0 + 1L, listed = setOf("ARMOR-A")))
    }

    @Test fun missingStoreDropsTheSelection() {
        storeAt("c-store", t0)
        assertNull(take("c-store", t0 + 1L, eoa = null))
    }

    @Test fun declineOrCancelClearsTheSelection() {
        storeAt("c-clear", t0)
        VoiceV4CalleeRelays.CalleePrewarm.clear("c-clear")
        assertNull(take("c-clear", t0 + 1L))
    }

    @Test fun nothingStoredMeansNothingReused() {
        assertNull(take("never-stored", t0))
    }
}
