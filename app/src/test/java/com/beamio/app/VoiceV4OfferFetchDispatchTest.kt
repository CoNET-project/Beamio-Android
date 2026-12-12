package com.beamio.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.SocketTimeoutException

/**
 * The legacy ring never waits for the V4 mailbox fetch. [VoiceV4OfferFetch.dispatch] is the seam
 * behind onPush; the executor is manual, so a test decides when a queued fetch runs. Each case uses its own call id
 * because the pending-fetch set is process-wide.
 */
class VoiceV4OfferFetchDispatchTest {
    private val now = 1796256002000L
    private val callee = "0x1563915e194d8cfba1943570603f7606a3115508"

    private fun hex(n: Int) = "%032x".format(n)
    private fun wake(n: Int, expiresAt: Long = now + 60_000L) =
        VoiceV4OfferFetch.Wake(hex(n), hex(n + 1000), expiresAt, callee)

    private class Harness {
        val queued = ArrayList<Runnable>()
        var legacyCalls = 0
        var legacyThread: Thread? = null
        fun legacy(): () -> Unit = {
            legacyCalls++
            legacyThread = Thread.currentThread()
        }
        fun runQueued() {
            val tasks = ArrayList(queued)
            queued.clear()
            tasks.forEach { it.run() }
        }
    }

    private fun Harness.dispatch(w: VoiceV4OfferFetch.Wake?, fetch: (VoiceV4OfferFetch.Wake) -> Boolean,
                                 owns: (String, String) -> Boolean = { _, _ -> false }) =
        VoiceV4OfferFetch.dispatch(w, legacy(), fetch, { queued.add(it) }, owns, { now })

    private val wire by lazy {
        val bytes = checkNotNull(javaClass.classLoader?.getResourceAsStream("voice-v4/vectors/wire/offer-accept.json"))
        JSONObject(bytes.bufferedReader().readText())
    }

    @Test fun legacyRingsOnTheCallingThreadBeforeTheFetchStarts() {
        val h = Harness()
        var fetched = 0
        h.dispatch(wake(11), fetch = { fetched++; true })
        assertEquals(1, h.legacyCalls)
        assertEquals(Thread.currentThread(), h.legacyThread)
        assertEquals("legacy must not wait for the fetch", 0, fetched)
        assertEquals(1, h.queued.size)
    }

    @Test fun fetchTimeoutNeverDelaysOrRepeatsTheLegacyRing() {
        val h = Harness()
        h.dispatch(wake(21), fetch = { throw SocketTimeoutException("read timed out") })
        h.runQueued()
        assertEquals(1, h.legacyCalls)
        // The pending key is released after the timed-out fetch, so the next push for the same call is fetched again,
        // and each push still rings legacy once (0.53.79 behaviour).
        h.dispatch(wake(21), fetch = { true })
        assertEquals(2, h.legacyCalls)
        assertEquals(1, h.queued.size)
    }

    @Test fun fetchFailureOrRefusalAddsNoSecondLegacyRing() {
        val h = Harness()
        h.dispatch(wake(31), fetch = { false })
        h.dispatch(wake(32), fetch = { error("refused") })
        h.runQueued()
        assertEquals("one legacy ring per push, none added by the fetch result", 2, h.legacyCalls)
    }

    @Test fun successfulV4FetchRingsLegacyOnlyOnce() {
        val h = Harness()
        var fetched = 0
        h.dispatch(wake(51), fetch = { fetched++; true })
        h.runQueued()
        assertEquals(1, fetched)
        assertEquals(1, h.legacyCalls)
    }

    @Test fun sameCallDuplicatePushesFetchOnceWhileInFlight() {
        val h = Harness()
        var fetched = 0
        h.dispatch(wake(61), fetch = { fetched++; true })
        h.dispatch(wake(61), fetch = { fetched++; true })
        assertEquals(2, h.legacyCalls)
        assertEquals("the pending guard drops the second fetch", 1, h.queued.size)
        h.runQueued()
        h.dispatch(wake(61), fetch = { fetched++; true })
        assertEquals(1, h.queued.size)
        h.runQueued()
        assertEquals(2, fetched)
    }

    @Test fun wakeWithoutHandlesOnlyRingsLegacy() {
        val h = Harness()
        var fetched = 0
        h.dispatch(null, fetch = { fetched++; true })
        assertEquals(1, h.legacyCalls)
        assertEquals(0, h.queued.size)
        assertEquals(0, fetched)
    }

    @Test fun expiredEndedOrOwnedCallRingsLegacyButNeverFetches() {
        val h = Harness()
        var fetched = 0
        h.dispatch(wake(71, expiresAt = now - 1), fetch = { fetched++; true })
        h.dispatch(wake(81), fetch = { fetched++; true }, owns = { _, _ -> true })
        BeamioIncomingPushGate.noteEndPush(hex(91), hex(1091), now)
        h.dispatch(VoiceV4OfferFetch.Wake(hex(91), hex(1091), now + 60_000L, callee), fetch = { fetched++; true })
        assertEquals(3, h.legacyCalls)
        h.runQueued()
        assertEquals("the guards run before the fetch", 0, fetched)
    }

    @Test fun v4OfferIsNotAcceptedByTheLegacyVerifier() {
        // Legacy verification needs callerSignature from the v3 envelope; the canonical V4 offer has none.
        val v4Offer = wire.getJSONObject("offer")
        assertNull(VoiceOfferWire.verifiedFields(JSONObject(v4Offer.toString())))
    }

    @Test fun v3OfferShapeIsRefusedByTheV4Verifier() {
        val v3Shaped = JSONObject(wire.getJSONObject("offer").toString())
            .put("proto", 3)
            .put("callerSignature", "0x" + "00".repeat(65))
            .put("callerPgp", "x")
            .put("callerRoute", "x")
        assertNotNull(VoiceV4RelayTestFixtures.admission("proto").offerError(v3Shaped, callee, now))
    }
}
