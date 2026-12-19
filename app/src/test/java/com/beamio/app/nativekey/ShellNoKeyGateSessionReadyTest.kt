package com.beamio.app.nativekey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gate order (ACC-VC201-IMPL I1): a ready session passes without reading the vault; otherwise the old G0/G1 rules apply. */
class ShellNoKeyGateSessionReadyTest {
    private class FakeBackend(private val key: Boolean?, private val ready: Boolean?) : NativeKeyBackend {
        var hasKeyCalls = 0
        override fun hasKey(): Boolean? {
            hasKeyCalls++
            return key
        }
        override fun sessionReady(): Boolean? = ready
        override fun importPrivateKey(raw: String) = ImportCode.NOT_SUPPORTED
        override fun importMnemonic(raw: String) = ImportCode.NOT_SUPPORTED
    }

    private val entry = "startSystemCall"

    @Test fun sessionReadyPassesWhenVaultIsEmpty() {
        assertNull(ShellNoKeyGate.answer(entry, FakeBackend(key = false, ready = true)))
    }

    @Test fun noRecordAndNoSessionAnswersNoKey() {
        assertEquals("no_key", ShellNoKeyGate.answer(entry, FakeBackend(key = false, ready = false)))
    }

    @Test fun recordWithoutSessionAnswersNotReady() {
        assertEquals("not_ready", ShellNoKeyGate.answer(entry, FakeBackend(key = true, ready = false)))
    }

    @Test fun recordAndSessionReadyPasses() {
        assertNull(ShellNoKeyGate.answer(entry, FakeBackend(key = true, ready = true)))
    }

    @Test fun unknownKeyAndUnknownSessionPasses() {
        assertNull(ShellNoKeyGate.answer(entry, FakeBackend(key = null, ready = null)))
    }

    @Test fun entriesOutsideTheListStayUngatedWhateverTheBackend() {
        assertNull(ShellNoKeyGate.answer("openURL", FakeBackend(key = false, ready = false)))
    }

    @Test fun readySessionNeverReadsTheVault() {
        val backend = FakeBackend(key = false, ready = true)
        assertNull(ShellNoKeyGate.answer(entry, backend))
        assertEquals(0, backend.hasKeyCalls)
        assertTrue(ShellNoKeyGate.GATED.contains(entry))
    }
}
