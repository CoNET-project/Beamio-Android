package com.beamio.app

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R1: every combination of call live x local video x peer video. */
class InCallOrientationPolicyTest {
    private fun want(callLive: Boolean, localVideoOn: Boolean, peerVideoShowing: Boolean): Int =
        InCallOrientationPolicy.requestedOrientation(callLive, localVideoOn, peerVideoShowing)

    @Test fun liveNoVideoStaysPortrait() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, want(callLive = true, localVideoOn = false, peerVideoShowing = false))
    }

    @Test fun liveLocalVideoOnlyFollowsUser() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, want(callLive = true, localVideoOn = true, peerVideoShowing = false))
    }

    @Test fun livePeerVideoOnlyFollowsUser() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, want(callLive = true, localVideoOn = false, peerVideoShowing = true))
    }

    @Test fun liveBothVideoFollowsUser() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, want(callLive = true, localVideoOn = true, peerVideoShowing = true))
    }

    @Test fun notLiveNoVideoStaysPortrait() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, want(callLive = false, localVideoOn = false, peerVideoShowing = false))
    }

    @Test fun notLiveLocalVideoStillPortrait() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, want(callLive = false, localVideoOn = true, peerVideoShowing = false))
    }

    @Test fun notLivePeerVideoStillPortrait() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, want(callLive = false, localVideoOn = false, peerVideoShowing = true))
    }

    @Test fun notLiveBothVideoStillPortrait() {
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, want(callLive = false, localVideoOn = true, peerVideoShowing = true))
    }

    /** Only portrait or the user's preference is ever returned, never a sensor or forced landscape value. */
    @Test fun onlyPortraitOrUserEverReturned() {
        val allowed = setOf(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, ActivityInfo.SCREEN_ORIENTATION_USER)
        for (live in listOf(true, false)) for (local in listOf(true, false)) for (peer in listOf(true, false)) {
            assertTrue("live=$live local=$local peer=$peer", want(live, local, peer) in allowed)
        }
    }
}
