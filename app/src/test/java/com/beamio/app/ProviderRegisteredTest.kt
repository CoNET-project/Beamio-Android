package com.beamio.app

import com.beamio.app.BeamioNativeBusy.Occupant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * G1 (contract): the shell registers its busy provider with the SDK at cold start. The provider answers with the shared busy
 * function, from the SDK's thread, without waiting for the main thread.
 */
class ProviderRegisteredTest {
    private class FakeSink : BeamioBusyProviderSink {
        var provider: ((String, String) -> Boolean)? = null
        var calls = 0

        override fun setNativeBusyProvider(provider: (excludingCallId: String, excludingSessionId: String) -> Boolean) {
            this.provider = provider
            calls++
        }
    }

    @After
    fun restore() {
        BeamioNativeBusy.occupantSource = { emptyList() }
    }

    /** G1: the registered provider gives the same answer as the shared busy function. */
    @Test
    fun providerUsesSameBusyFunction() {
        BeamioNativeBusy.occupantSource = { listOf(Occupant("c1", "s1", counts = true)) }
        val sink = FakeSink()
        BeamioBusyProviderBinding.install(sink)
        assertEquals(1, sink.calls)
        assertNotNull(sink.provider)
        val provider = sink.provider!!
        assertTrue(provider("c2", "s2"))
        assertFalse(provider("c1", "s1"))
        assertEquals(BeamioNativeBusy.isBusy(), provider("", ""))
    }

    /** G1 negative control: with no counted call the provider reports not busy. */
    @Test
    fun noCountedCallMeansNotBusy() {
        BeamioNativeBusy.occupantSource = { listOf(Occupant("orphan", "", counts = false)) }
        val sink = FakeSink()
        BeamioBusyProviderBinding.install(sink)
        assertFalse(sink.provider!!("", ""))
    }

    /** G1: the provider answers from a background thread within the timeout; it never waits for the main thread. */
    @Test
    fun providerNotBlockingMain() {
        BeamioNativeBusy.occupantSource = { listOf(Occupant("c1", "s1", counts = true)) }
        val sink = FakeSink()
        BeamioBusyProviderBinding.install(sink)
        val provider = sink.provider!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            assertTrue(pool.submit<Boolean> { provider("c2", "s2") }.get(2, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    /** G1: nothing on the provider path reaches the main looper or waits on the UI thread. */
    @Test
    fun providerPathHasNoMainThreadWait() {
        val src = File("src/main/java/com/beamio/app/BeamioNativeBusy.kt").readText()
        for (word in listOf("Looper", "runOnUiThread", "Handler(", "runBlocking", ".join()", "Dispatchers.Main")) {
            assertFalse(word, src.contains(word))
        }
    }

    /** G1: the registration runs with the SDK wiring at cold start. */
    @Test
    fun providerIsInstalledWithTheSdkHooks() {
        val hooks = File("src/main/java/com/beamio/app/BeamioNativeChatHooks.kt").readText()
        assertTrue(hooks.contains("BeamioBusyProviderBinding.install()"))
    }
}
