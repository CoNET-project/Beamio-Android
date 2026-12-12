package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Dialer replies to `prepareSystemCall` (contract C1/C2): `callDialerStarted` and `callDialerFailed` carry the
 * page's `prepareId`, and the page sends the offer only after the matching reply. Source-level checks, as the other shell
 * entry tests do.
 */
class BeamioPrepareReplyTest {
    private val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()

    private fun body(signature: String): String =
        main.substringAfter(signature).substringBefore("\n        }\n")

    /** C2: the dispatch takes an optional prepareId and puts it in the event only when given. */
    @Test
    fun dispatchCarriesPrepareIdOnlyWhenGiven() {
        val dispatch = body("fun dispatchSystemCallAction(")
        assertTrue(dispatch.contains("prepareId: String? = null"))
        assertTrue(dispatch.contains(".apply { if (prepareId != null) put(\"prepareId\", prepareId) }"))
    }

    /** C2: the accept reply to a prepareId is `callDialerStarted` with that prepareId. */
    @Test
    fun acceptRepliesCallDialerStartedWithPrepareId() {
        val prepare = body("open fun prepareSystemCall(json: String) {")
        assertTrue(prepare.contains("MainActivity.dispatchSystemCallAction(\"callDialerStarted\", \"\", \"\", prepareId = prepareId)"))
        assertTrue(prepare.contains("if (prepareId.isNotEmpty())"))
    }

    /** C2 negative control: startSystemCall sends no late callDialerStarted (Android never did; the page keeps its legacy path). */
    @Test
    fun startSystemCallSendsNoLateDialerReply() {
        assertFalse(body("open fun startSystemCall(json: String) {").contains("callDialerStarted"))
    }

    /** C1: a busy dial gets callDialerFailed with its prepareId, and the screen is not presented (no beginPrepared before the reject). */
    @Test
    fun preparedBusyReplyFailedWithPrepareId() {
        val prepare = body("open fun prepareSystemCall(json: String) {")
        val busy = prepare.indexOf("if (BeamioNativeBusy.isBusy())")
        assertTrue(busy >= 0)
        assertTrue(prepare.indexOf("MainActivity.dispatchSystemCallAction(\"callDialerFailed\", \"\", \"\", prepareId = prepareId)", busy) > busy)
        assertTrue(prepare.indexOf("InCallScreenModel.beginPrepared(") > prepare.indexOf("return@runOnUiThread", busy))
    }

    /** C1: a refused dial with a prepareId is answered by callDialerFailed, not the generic ack; the gate still runs first. */
    @Test
    fun preparedNoKeyReplyFailed() {
        val refused = body("private fun preparedDialRefused(json: String): Boolean {")
        assertTrue(refused.contains("ShellNoKeyGate.answer(\"prepareSystemCall\") ?: return false"))
        assertTrue(refused.contains("MainActivity.dispatchSystemCallAction(\"callDialerFailed\", \"\", \"\", prepareId = prepareId)"))
    }

    /** C1 negative control: a prepareId-less dial keeps the legacy no-key ack, without adding a reason or error field to the dialer reply. */
    @Test
    fun noPrepareIdKeepsLegacyAckAndNoReasonField() {
        val refused = body("private fun preparedDialRefused(json: String): Boolean {")
        assertTrue(refused.contains("if (prepareId.isEmpty()) return shellNoKey(\"prepareSystemCall\")"))
        assertFalse(refused.contains("\"reason\""))
        assertFalse(body("open fun prepareSystemCall(json: String) {").contains("\"reason\""))
    }

    /** C1: the busy check is the shared busy function, the same one the live event and the SDK provider read. */
    @Test
    fun dialRejectUsesTheSharedBusyFunction() {
        val prepare = body("open fun prepareSystemCall(json: String) {")
        assertTrue(prepare.contains("BeamioNativeBusy.isBusy()"))
        assertFalse(prepare.contains("InCallScreenModel.isLive() && !InCallScreenModel.isPrepared()"))
    }
}
