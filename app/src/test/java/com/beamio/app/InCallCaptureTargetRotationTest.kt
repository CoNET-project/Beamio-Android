package com.beamio.app

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Test

/** P2: display rotation → CameraX target rotation (pure). */
class InCallCaptureTargetRotationTest {
    @Test fun surfaceConstantsPassThroughUnchanged() {
        assertEquals(Surface.ROTATION_0, InCallCaptureTargetRotation.forDisplayRotation(Surface.ROTATION_0))
        assertEquals(Surface.ROTATION_90, InCallCaptureTargetRotation.forDisplayRotation(Surface.ROTATION_90))
        assertEquals(Surface.ROTATION_180, InCallCaptureTargetRotation.forDisplayRotation(Surface.ROTATION_180))
        assertEquals(Surface.ROTATION_270, InCallCaptureTargetRotation.forDisplayRotation(Surface.ROTATION_270))
    }

    /** Degree values and out-of-range values are not Surface constants; they fall back to natural portrait. */
    @Test fun invalidValuesFallBackToNaturalPortrait() {
        assertEquals(Surface.ROTATION_0, InCallCaptureTargetRotation.forDisplayRotation(-1))
        assertEquals(Surface.ROTATION_0, InCallCaptureTargetRotation.forDisplayRotation(4))
        assertEquals(Surface.ROTATION_0, InCallCaptureTargetRotation.forDisplayRotation(90))
        assertEquals(Surface.ROTATION_0, InCallCaptureTargetRotation.forDisplayRotation(270))
    }
}
