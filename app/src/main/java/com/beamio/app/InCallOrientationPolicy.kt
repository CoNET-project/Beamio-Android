package com.beamio.app

import android.content.pm.ActivityInfo

/**
 * Orientation the in-call page asks for. While a call is live and video is on
 * either side, the page follows the system rotation setting; audio-only calls
 * and every other state stay portrait. Only the two results below are possible.
 */
object InCallOrientationPolicy {
    fun requestedOrientation(callLive: Boolean, localVideoOn: Boolean, peerVideoShowing: Boolean): Int =
        if (callLive && (localVideoOn || peerVideoShowing)) {
            ActivityInfo.SCREEN_ORIENTATION_USER
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
}
