package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A non-pass caller key verdict closes only the matching incoming window; a pass never closes it. */
class CallKeyVerdictCloseTest {

    /** Stands in for the shell's local dismiss: one open window per (callId, sessionId) pair; a dismiss removes it. */
    private class FakeWindows(vararg open: Pair<String, String>) {
        private val windows = open.toMutableSet()
        val calls = ArrayList<Pair<String, String>>()

        fun dismiss(callId: String, sessionId: String): Boolean {
            calls.add(callId to sessionId)
            return windows.remove(callId to sessionId)
        }

        fun isOpen(callId: String, sessionId: String): Boolean = windows.contains(callId to sessionId)
    }

    @Test
    fun denyMismatchClosesTheMatchingWindow() {
        val windows = FakeWindows("call-a" to "sess-a")
        val closed = BeamioNativeChatHooks.closeIncomingOnKeyVerdict("call-a", "sess-a", "deny_mismatch", windows::dismiss)
        assertTrue(closed)
        assertEquals(listOf("call-a" to "sess-a"), windows.calls)
        assertFalse(windows.isOpen("call-a", "sess-a"))
    }

    @Test
    fun unconfirmedClosesTheMatchingWindow() {
        val windows = FakeWindows("call-a" to "sess-a")
        val closed = BeamioNativeChatHooks.closeIncomingOnKeyVerdict("call-a", "sess-a", "unconfirmed", windows::dismiss)
        assertTrue(closed)
        assertFalse(windows.isOpen("call-a", "sess-a"))
    }

    @Test
    fun everyPassVerdictLeavesTheWindowOpen() {
        for (verdict in listOf("pass_same", "pass_first_contact", "pass_changed")) {
            val windows = FakeWindows("call-a" to "sess-a")
            val closed = BeamioNativeChatHooks.closeIncomingOnKeyVerdict("call-a", "sess-a", verdict, windows::dismiss)
            assertFalse(verdict, closed)
            assertTrue(verdict, windows.calls.isEmpty())
            assertTrue(verdict, windows.isOpen("call-a", "sess-a"))
        }
    }

    @Test
    fun aVerdictForAnotherCallDoesNotCloseThisWindow() {
        val windows = FakeWindows("call-a" to "sess-a")
        val closed = BeamioNativeChatHooks.closeIncomingOnKeyVerdict("call-b", "sess-b", "deny_mismatch", windows::dismiss)
        assertFalse(closed)
        assertEquals(listOf("call-b" to "sess-b"), windows.calls)
        assertTrue(windows.isOpen("call-a", "sess-a"))
    }

    @Test
    fun aRepeatedVerdictForTheSameCallClosesOnlyOnce() {
        val windows = FakeWindows("call-a" to "sess-a")
        val first = BeamioNativeChatHooks.closeIncomingOnKeyVerdict("call-a", "sess-a", "deny_mismatch", windows::dismiss)
        val second = BeamioNativeChatHooks.closeIncomingOnKeyVerdict("call-a", "sess-a", "deny_mismatch", windows::dismiss)
        assertTrue(first)
        assertFalse(second)
        assertFalse(windows.isOpen("call-a", "sess-a"))
    }
}
