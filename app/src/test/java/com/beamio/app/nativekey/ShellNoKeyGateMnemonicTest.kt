package com.beamio.app.nativekey

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** VC202 nokey root: shell signals (accepted mnemonic, legal stored eoa) act as a key for the gate (plan A); rosters are not gated (plan B). */
class ShellNoKeyGateMnemonicTest {
    private class Backend(private val key: Boolean?, private val ready: Boolean?) : NativeKeyBackend {
        override fun hasKey(): Boolean? = key
        override fun sessionReady(): Boolean? = ready
        override fun importPrivateKey(raw: String) = ImportCode.NOT_SUPPORTED
        override fun importMnemonic(raw: String) = ImportCode.NOT_SUPPORTED
    }

    @After fun resetSignals() {
        NativeMnemonicAcceptance.accepted = false
        NativeMnemonicAcceptance.storedEoaLegal = false
    }

    /** R-T2: an accepted qualified mnemonic and a session not yet ready answers not_ready, never no_key. */
    @Test fun acceptedMnemonicWithoutSessionAnswersNotReady() {
        NativeMnemonicAcceptance.accepted = true
        assertEquals("not_ready", ShellNoKeyGate.answer("startSystemCall", Backend(key = false, ready = false)))
    }

    /** R-T2b: a legal stored eoa at the cold start, session not yet ready, answers not_ready, never no_key. */
    @Test fun legalStoredEoaWithoutSessionAnswersNotReady() {
        NativeMnemonicAcceptance.storedEoaLegal = true
        assertEquals("not_ready", ShellNoKeyGate.answer("startSystemCall", Backend(key = false, ready = false)))
    }

    /** N1 (negative control): neither shell signal and no vault key (onboarding) still answers no_key. */
    @Test fun withoutAnyShellSignalStillAnswersNoKey() {
        assertEquals("no_key", ShellNoKeyGate.answer("startSystemCall", Backend(key = false, ready = false)))
    }

    /** R-T4 (plan B): the public node rosters pass the gate before the session is ready, so they are saved then. */
    @Test fun nodeRostersPassBeforeSession() {
        assertNull(ShellNoKeyGate.answer("setNativeVoiceRelayNodes", Backend(key = false, ready = false)))
        assertNull(ShellNoKeyGate.answer("setNativeSiNodeRoster", Backend(key = false, ready = false)))
    }
}
