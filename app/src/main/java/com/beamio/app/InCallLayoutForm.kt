package com.beamio.app

import android.content.res.Configuration

/**
 * Which in-call form is shown. Landscape always shows the expanded two-column
 * form (the end key stays visible and nothing collapses). Portrait is unchanged:
 * peer video with tools collapsed shows the bottom strip, and a tap on the open
 * panel collapses it.
 */
object InCallLayoutForm {
    fun isLandscape(orientation: Int): Boolean = orientation == Configuration.ORIENTATION_LANDSCAPE

    fun showsCollapsedStrip(landscape: Boolean, peerVideoActive: Boolean, toolsExpanded: Boolean): Boolean =
        !landscape && peerVideoActive && !toolsExpanded

    fun showsGrabber(landscape: Boolean, peerVideoActive: Boolean, toolsExpanded: Boolean): Boolean =
        !landscape && peerVideoActive && toolsExpanded

    /** The dark rounded backdrop behind the expanded tools: only while the peer's video is showing. */
    fun showsToolsBackground(landscape: Boolean, peerVideoActive: Boolean, toolsExpanded: Boolean): Boolean =
        peerVideoActive && !showsCollapsedStrip(landscape, peerVideoActive, toolsExpanded)

    fun panelTapCollapses(landscape: Boolean, peerVideoActive: Boolean, toolsExpanded: Boolean): Boolean =
        !landscape && InCallToolsPanelTap.collapses(peerVideoActive, toolsExpanded)
}
