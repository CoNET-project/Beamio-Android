package com.beamio.app

import android.view.Surface

/**
 * Display rotation → CameraX target rotation for the in-call capture. CameraX takes
 * the Surface.ROTATION_* constants (0, 1, 2, 3), not degrees. Any other value falls
 * back to natural portrait.
 */
object InCallCaptureTargetRotation {
    fun forDisplayRotation(displayRotation: Int): Int =
        if (displayRotation in Surface.ROTATION_0..Surface.ROTATION_270) displayRotation else Surface.ROTATION_0
}
