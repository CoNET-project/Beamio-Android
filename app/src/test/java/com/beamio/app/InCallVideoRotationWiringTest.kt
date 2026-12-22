package com.beamio.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R2-R5 source-shape cases for the in-call video rotation (no device run in this seat). */
class InCallVideoRotationWiringTest {
    private val activity = File("src/main/java/com/beamio/app/InCallActivity.kt").readText()
    private val manifest = File("src/main/AndroidManifest.xml").readText()
    private val layout = File("src/main/res/layout/activity_in_call.xml").readText()

    /** Body of the first function whose signature contains [signature], up to its closing brace at 4-space indent. */
    private fun body(signature: String): String {
        val start = activity.indexOf(signature)
        assertTrue("missing: $signature", start >= 0)
        val end = activity.indexOf("\n    }\n", start)
        assertTrue("unclosed: $signature", end > start)
        return activity.substring(start, end + 6)
    }

    private fun inCallDeclaration(): String {
        val start = manifest.indexOf("android:name=\"com.beamio.app.InCallActivity\"")
        assertTrue("InCallActivity not declared", start >= 0)
        return manifest.substring(start, manifest.indexOf("/>", start))
    }

    /** R3: rotation must not recreate the activity, so the manifest declares the handled changes. */
    @Test fun r3_manifest_handles_rotation_without_recreate() {
        val match = Regex("android:configChanges=\"([^\"]*)\"").find(inCallDeclaration())
        assertTrue("InCallActivity has no configChanges", match != null)
        val tokens = match!!.groupValues[1].split("|").toSet()
        assertTrue(tokens.containsAll(setOf("orientation", "screenSize", "screenLayout", "smallestScreenSize")))
    }

    /** R3: the default orientation stays portrait; runtime code only moves it while video is on. */
    @Test fun r3_manifest_default_orientation_stays_portrait() {
        assertTrue(inCallDeclaration().contains("android:screenOrientation=\"portrait\""))
    }

    /** R2: the orientation value comes from the R1 policy, and the setter runs only when the value changes. */
    @Test fun r2_orientation_set_only_through_policy_and_only_on_change() {
        val apply = body("private fun applyVideoOrientation() {")
        assertTrue(apply.contains("InCallOrientationPolicy.requestedOrientation("))
        assertTrue(apply.contains("callLive = InCallScreenModel.isLive()"))
        assertTrue(apply.contains("localVideoOn = localVideoOn"))
        assertTrue(apply.contains("peerVideoShowing = peerVideoActive"))
        assertTrue(apply.contains("if (requestedOrientation != target) requestedOrientation = target"))
    }

    /** R2: the orientation is re-evaluated on resume, on each video or peer-frame change, and on every UI refresh. */
    @Test fun r2_orientation_reevaluated_on_resume_video_and_peer_frame() {
        assertTrue(body("override fun onResume() {").contains("applyVideoOrientation()"))
        assertTrue(body("private fun refreshVideoUi() {").contains("applyVideoOrientation()"))
        assertTrue(body("fun applyPeerVideoFrame(bitmap: android.graphics.Bitmap?) {").contains("applyVideoOrientation()"))
    }

    /** R4: the peer picture keeps centerCrop, which fills the frame edge to edge in both orientations. */
    @Test fun r4_peer_video_keeps_center_crop() {
        val peer = layout.substringAfter("android:id=\"@+id/in_call_peer_video\"").substringBefore("/>")
        assertTrue(peer.contains("android:scaleType=\"centerCrop\""))
    }

    /** R4: landscape reaches the cutout edge through the short-edge cutout mode, set before the layout is inflated. */
    @Test fun r4_window_allows_cutout_on_short_edges() {
        assertTrue(body("override fun onCreate(savedInstanceState: Bundle?) {").contains("allowCutoutOnShortEdges()"))
        assertTrue(body("private fun allowCutoutOnShortEdges() {").contains("LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES"))
    }

    /**
     * R5 (P1 rework): the side insets go on the whole control column (in_call_content), on top of its own side padding.
     * The top row and the expanded tools keep their original left/right padding, so nothing is inset twice.
     */
    @Test fun r5_side_insets_applied_on_control_column() {
        val safe = body("private fun applySafeTopInset() {")
        assertTrue(safe.contains("findViewById<View>(R.id.in_call_content)"))
        assertEquals(1, Regex("WindowInsetsCompat\\.Type\\.displayCutout\\(\\)").findAll(safe).count())
        assertTrue(safe.contains("baseLeft + maxOf(bars.left, cutout.left)"))
        assertTrue(safe.contains("baseRight + maxOf(bars.right, cutout.right)"))
        // Top row keeps its original top padding and its own left/right padding.
        assertTrue(safe.contains("view.setPadding(view.paddingLeft, top + dp(4f), view.paddingRight, view.paddingBottom)"))
        // Expanded tools keep their original bottom inset and their own left/right padding.
        assertTrue(safe.contains("view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, toolsBaseBottomPx + bottom)"))
    }

    /** R5 (P1 rework): the collapsed strip is a descendant of the control column, so it gets the same side insets. */
    @Test fun r5_collapsed_strip_is_inside_control_column() {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/res/layout/activity_in_call.xml"))
        val ns = "http://schemas.android.com/apk/res/android"
        fun byId(id: String): org.w3c.dom.Element {
            val all = doc.getElementsByTagName("*")
            for (i in 0 until all.length) {
                val el = all.item(i) as org.w3c.dom.Element
                if (el.getAttributeNS(ns, "id") == id) return el
            }
            throw AssertionError("no element $id")
        }
        val column = byId("@+id/in_call_content")
        // H44: 8dp here plus 12dp on the top row and the collapsed strip, so those two stay 20dp from the edge.
        assertEquals("8dp", column.getAttributeNS(ns, "paddingStart"))
        assertEquals("8dp", column.getAttributeNS(ns, "paddingEnd"))
        for (id in listOf("@+id/in_call_top_row", "@+id/in_call_tools_collapsed")) {
            assertEquals("12dp", byId(id).getAttributeNS(ns, "layout_marginStart"))
            assertEquals("12dp", byId(id).getAttributeNS(ns, "layout_marginEnd"))
        }
        var node: org.w3c.dom.Node? = byId("@+id/in_call_tools_collapsed").parentNode
        var found = false
        while (node != null) {
            if (node === column) { found = true; break }
            node = node.parentNode
        }
        assertTrue("in_call_tools_collapsed must sit inside in_call_content", found)
    }

    /** P2: the capture updates its target rotation on the bound use cases, never by rebinding. */
    @Test fun p2_capture_updates_target_rotation_without_rebind() {
        val capture = File("src/main/java/com/beamio/app/BeamioInCallVideoCapture.kt").readText()
        val start = capture.indexOf("fun updateTargetRotation(displayRotation: Int) {")
        assertTrue("missing updateTargetRotation", start >= 0)
        val update = capture.substring(start, capture.indexOf("\n    }\n", start) + 6)
        assertTrue(update.contains("InCallCaptureTargetRotation.forDisplayRotation(displayRotation)"))
        assertTrue(update.contains("analysisCase?.setTargetRotation(target)"))
        assertTrue(update.contains("previewCase?.setTargetRotation(target)"))
        assertTrue("updateTargetRotation must not rebind", !update.contains("bindToLifecycle") && !update.contains("unbindAll"))
    }

    /** P2: both use cases are built with the current target rotation, and their references are kept for updates. */
    @Test fun p2_start_builds_use_cases_with_target_rotation() {
        val capture = File("src/main/java/com/beamio/app/BeamioInCallVideoCapture.kt").readText()
        assertTrue(capture.contains("ImageAnalysis.Builder()\n                    .setTargetRotation(rotation)"))
        assertTrue(capture.contains("Preview.Builder().setTargetRotation(rotation).build()"))
        assertTrue(capture.contains("analysisCase = analysis"))
        assertTrue(capture.contains("previewCase = previewUseCase"))
    }

    /** P2: the activity pushes the display rotation on every configuration change and before each capture start. */
    @Test fun p2_activity_pushes_display_rotation_on_config_change_and_start() {
        assertTrue(activity.contains("override fun onConfigurationChanged(newConfig: Configuration) {"))
        assertTrue(body("override fun onConfigurationChanged(newConfig: Configuration) {")
            .contains("BeamioInCallVideoCapture.updateTargetRotation(currentDisplayRotation())"))
        val startVideo = body("private fun startLocalVideo() {")
        val update = startVideo.indexOf("BeamioInCallVideoCapture.updateTargetRotation(currentDisplayRotation())")
        val start = startVideo.indexOf("BeamioInCallVideoCapture.start(")
        assertTrue("update must precede start", update >= 0 && start > update)
    }

    /** H1: landscape arranges the existing views in two columns: identity left, keys right. */
    @Test fun h1_landscape_form_is_two_columns_on_existing_views() {
        val form = body("private fun applyLandscapeForm() {")
        assertTrue(form.contains("tools.orientation = if (l) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL"))
        assertTrue(form.contains("R.id.in_call_identity"))
        assertTrue(form.contains("R.id.in_call_controls"))
        assertTrue(form.contains("R.id.in_call_controls_row"))
        assertTrue(form.contains("R.id.in_call_end_column"))
    }

    /** H2: the landscape form never hides a key and never adds a scroll container; the collapsed strip is off in landscape. */
    @Test fun h2_landscape_hides_no_key_and_never_collapses() {
        val form = body("private fun applyLandscapeForm() {")
        assertFalse("landscape form may only change layout properties", form.contains("GONE"))
        assertTrue(body("private fun applyToolsCollapsedState() {")
            .contains("InCallLayoutForm.showsCollapsedStrip(landscape, peerVideoActive, toolsExpanded)"))
        assertTrue(activity.contains("InCallLayoutForm.panelTapCollapses(landscape, peerVideoActive, toolsExpanded)"))
        val layout = File("src/main/res/layout/activity_in_call.xml").readText()
        assertFalse(layout.contains("ScrollView"))
        for (id in listOf("in_call_mute", "in_call_video", "in_call_speaker", "in_call_end")) {
            assertTrue(layout.contains("@+id/$id\""))
        }
    }

    /** H4: the portrait values come back exactly (avatar 88dp, End 78dp, tools bottom margin 28dp, vertical columns). */
    @Test fun h4_portrait_values_restored_in_form() {
        val form = body("private fun applyLandscapeForm() {")
        assertTrue(form.contains("dp(88f)"))
        assertTrue(form.contains("dp(78f)"))
        assertTrue(form.contains("dp(28f)"))
        assertTrue(form.contains("dp(26f)"))
        assertTrue(form.contains("LinearLayout.VERTICAL"))
    }

    /** H6: a rotation rearranges the same views: no re-inflation and no camera start. */
    @Test fun h6_orientation_change_rearranges_without_rebuild() {
        val config = body("override fun onConfigurationChanged(newConfig: Configuration) {")
        assertTrue(config.contains("applyLandscapeForm()"))
        assertFalse(config.contains("setContentView"))
        assertFalse(config.contains("BeamioInCallVideoCapture.start("))
    }
}
