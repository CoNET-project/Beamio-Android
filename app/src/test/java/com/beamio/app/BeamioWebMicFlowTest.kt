package com.beamio.app

import android.view.KeyEvent
import android.view.MotionEvent
import android.webkit.PermissionRequest
import com.beamio.app.BeamioWebMicGate.CallSignals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BeamioWebMicFlowTest {
    private val mic = PermissionRequest.RESOURCE_AUDIO_CAPTURE
    private val cam = PermissionRequest.RESOURCE_VIDEO_CAPTURE
    private val micOnly = arrayOf(mic)
    private val slop = 8f

    /** A synthetic WebView permission request: trusted or not. */
    private class FakeRequest(val trusted: Boolean = true) {
        var grants = 0
        var denies = 0
        var granted: List<String> = emptyList()
    }

    private class FakeEnv : BeamioWebMicFlow.Env<FakeRequest> {
        var mainTrusted = true
        var fg = true
        var signals = CallSignals()
        var pwaLive = false
        var osMissing = mutableSetOf<String>()
        val dialogs = mutableListOf<List<String>>()
        val logs = mutableListOf<String>()

        override fun originTrusted(request: FakeRequest) = request.trusted
        override fun mainDocumentTrusted() = mainTrusted
        override fun foreground() = fg
        override fun callSignals() = signals
        override fun pwaCallLive() = pwaLive
        override fun osGranted(resource: String) = resource !in osMissing
        override fun launchOsDialog(resources: Array<String>) {
            dialogs += resources.toList()
        }
        override fun grant(request: FakeRequest, resources: Array<String>) {
            request.grants += 1
            request.granted = resources.toList()
        }
        override fun deny(request: FakeRequest) {
            request.denies += 1
        }
        override fun log(line: String) {
            logs += line
        }
    }

    private val env = FakeEnv()
    private val flow = BeamioWebMicFlow(env, slop)

    /** A completed single-finger tap inside the chat WebView: DOWN then UP at the same spot. */
    private fun tap(f: BeamioWebMicFlow<FakeRequest> = flow, x: Float = 100f, y: Float = 100f, inWeb: Boolean = true) {
        f.onTouch(MotionEvent.ACTION_DOWN, 1, x, y, inWeb)
        f.onTouch(MotionEvent.ACTION_UP, 1, x, y, inWeb)
    }

    private fun assertDenied(r: FakeRequest) {
        assertEquals(0, r.grants)
        assertEquals(1, r.denies)
    }

    private fun assertGrantedOnce(r: FakeRequest) {
        assertEquals(1, r.grants)
        assertEquals(0, r.denies)
    }

    // --- Positive path -------------------------------------------------------

    @Test
    fun tappedMicOnlyRequestIsGrantedWhenIdleForegroundAndTrusted() {
        tap()
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertGrantedOnce(r)
        assertEquals(listOf(mic), r.granted)
    }

    @Test
    fun micOnlyRequestWithoutATapIsDenied() {
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun aTapIsSpentByOneGrantAndTheSecondRequestNeedsAnotherTap() {
        tap()
        val first = FakeRequest()
        flow.onRequest(first, micOnly)
        assertGrantedOnce(first)
        val second = FakeRequest()
        flow.onRequest(second, micOnly)
        assertDenied(second)
    }

    @Test
    fun aTapWithJitterWithinTheSlopStillCounts() {
        flow.onTouch(MotionEvent.ACTION_DOWN, 1, 100f, 100f, true)
        flow.onTouch(MotionEvent.ACTION_MOVE, 1, 104f, 103f, true)
        flow.onTouch(MotionEvent.ACTION_UP, 1, 104f, 103f, true)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertGrantedOnce(r)
    }

    @Test
    fun micPlusCameraKeepsOnlyTheCamera() {
        tap()
        val r = FakeRequest()
        flow.onRequest(r, arrayOf(mic, cam))
        assertEquals(listOf(cam), r.granted)
    }

    @Test
    fun cameraRequestWithoutATapIsUnaffected() {
        val r = FakeRequest()
        flow.onRequest(r, arrayOf(cam))
        assertGrantedOnce(r)
        assertEquals(listOf(cam), r.granted)
    }

    @Test
    fun pwaOwnCallKeepsItsMicrophoneWithoutATap() {
        env.pwaLive = true
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertEquals(listOf(mic), r.granted)
    }

    // --- Refusals, one per condition -------------------------------------------

    @Test
    fun eachCallSignalRefusesTheMicrophone() {
        val cases = listOf(
            CallSignals(telecomRinging = true),          // ringing, and an orphan ring without a window
            CallSignals(telecomLive = true),             // dialing, active or holding in Telecom
            CallSignals(nativeBusy = true),              // shared busy function
            CallSignals(inCallLive = true),              // live or prepared in-call screen
            CallSignals(incomingShowing = true),         // incoming call screen on screen
            CallSignals(incomingInFlight = true),        // incoming call screen being presented
            CallSignals(voiceV4Busy = true),             // the single V4 call of the trusted WebView
            CallSignals(pageRinging = true),             // a notification-only ring, the page knows it rings
        )
        for (signals in cases) {
            val fresh = FakeEnv()
            fresh.signals = signals
            val f = BeamioWebMicFlow(fresh, slop)
            tap(f)
            val r = FakeRequest()
            f.onRequest(r, micOnly)
            assertDenied(r)
        }
    }

    @Test
    fun backgroundRefusesAndClearsTheTap() {
        tap()
        flow.onBackground()
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun notForegroundRefuses() {
        tap()
        env.fg = false
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun untrustedRequestOriginRefuses() {
        tap()
        val r = FakeRequest(trusted = false)
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun untrustedMainDocumentRefuses() {
        tap()
        env.mainTrusted = false
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun aPageThatRingsWithoutATapGetsNoMicrophone() {
        env.signals = CallSignals(telecomRinging = true)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    // --- Credential source: a real tap, not scrolling, multi-touch, cancel, back, or another view ----

    @Test
    fun scrollingAfterNoTapIsDenied() {
        flow.onTouch(MotionEvent.ACTION_DOWN, 1, 100f, 100f, true)
        flow.onTouch(MotionEvent.ACTION_MOVE, 1, 100f, 300f, true)
        flow.onTouch(MotionEvent.ACTION_UP, 1, 100f, 300f, true)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun tapThenScrollThenRequestIsDenied() {
        tap()
        flow.onTouch(MotionEvent.ACTION_DOWN, 1, 100f, 100f, true)
        flow.onTouch(MotionEvent.ACTION_MOVE, 1, 100f, 300f, true)
        flow.onTouch(MotionEvent.ACTION_UP, 1, 100f, 300f, true)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun aSecondFingerVoidsTheTap() {
        flow.onTouch(MotionEvent.ACTION_DOWN, 1, 100f, 100f, true)
        flow.onTouch(MotionEvent.ACTION_POINTER_DOWN, 2, 150f, 150f, true)
        flow.onTouch(MotionEvent.ACTION_POINTER_UP, 2, 150f, 150f, true)
        flow.onTouch(MotionEvent.ACTION_UP, 1, 100f, 100f, true)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun cancelledSequenceGivesNoCredential() {
        flow.onTouch(MotionEvent.ACTION_DOWN, 1, 100f, 100f, true)
        flow.onTouch(MotionEvent.ACTION_CANCEL, 1, 100f, 100f, true)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun backKeyAfterATapVoidsIt() {
        tap()
        flow.onBack()
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun aTouchOutsideTheWebViewAfterATapVoidsIt() {
        tap()
        tap(inWeb = false)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun enterOrDpadCentreReleaseCountsAsATap() {
        flow.onKey(KeyEvent.KEYCODE_ENTER, KeyEvent.ACTION_UP)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertGrantedOnce(r)
    }

    @Test
    fun otherKeysGiveNoCredential() {
        flow.onKey(KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP)
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun ringingAfterATapClearsIt() {
        tap()
        flow.onBusy()
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    @Test
    fun aLateRequestAfterHangUpIsDeniedAndTheOldTapIsNotRestored() {
        tap()
        env.signals = CallSignals(telecomRinging = true)
        flow.onBusy()
        env.signals = CallSignals()
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertDenied(r)
    }

    // --- The system permission dialog ------------------------------------------

    @Test
    fun ringingDuringTheDialogRefusesAfterReturn() {
        tap()
        env.osMissing += mic
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        assertEquals(1, env.dialogs.size)
        assertEquals(0, r.grants)

        env.osMissing.clear()
        env.signals = CallSignals(telecomRinging = true)
        flow.onOsResult()
        assertDenied(r)
    }

    @Test
    fun notificationOnlyRingDuringTheDialogRefusesAfterReturn() {
        tap()
        env.osMissing += mic
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        env.osMissing.clear()
        env.signals = CallSignals(pageRinging = true)
        flow.onOsResult()
        assertDenied(r)
    }

    @Test
    fun backgroundDuringTheDialogDeniesOnce() {
        tap()
        env.osMissing += mic
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        flow.onBackground()
        env.osMissing.clear()
        flow.onOsResult()
        assertDenied(r)
    }

    @Test
    fun mainDocumentChangeDuringTheDialogRefusesAfterReturn() {
        tap()
        env.osMissing += mic
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        flow.onMainDocumentChanged()
        env.mainTrusted = false
        env.osMissing.clear()
        flow.onOsResult()
        assertDenied(r)
    }

    @Test
    fun aSecondRequestDeniesTheHeldOneExactlyOnce() {
        tap()
        env.osMissing += mic
        val held = FakeRequest()
        flow.onRequest(held, micOnly)
        tap()
        val newer = FakeRequest()
        flow.onRequest(newer, micOnly)

        assertEquals(1, held.denies)
        assertEquals(0, held.grants)

        env.osMissing.clear()
        flow.onOsResult()
        assertGrantedOnce(newer)
        assertEquals(1, held.denies)
        assertEquals(0, held.grants)
    }

    @Test
    fun aCancelledDialogNeverGrants() {
        tap()
        env.osMissing += mic
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        flow.onCanceled(r)
        env.osMissing.clear()
        flow.onOsResult()
        assertEquals(0, r.grants)
    }

    @Test
    fun aRequestIsGrantedOrDeniedAtMostOnce() {
        tap()
        env.osMissing += mic
        val r = FakeRequest()
        flow.onRequest(r, micOnly)
        env.osMissing.clear()
        flow.onOsResult()
        flow.onOsResult()
        assertGrantedOnce(r)
    }

    @Test
    fun deniedRefusalsAreLoggedWithAFixedTagOnly() {
        env.signals = CallSignals(telecomRinging = true)
        tap()
        flow.onRequest(FakeRequest(), micOnly)
        assertTrue(env.logs.any { it.contains("reason=call_busy") })
        assertTrue(env.logs.none { it.contains("http") || it.contains("0x") })
    }
}
