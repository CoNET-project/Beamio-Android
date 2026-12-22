package com.beamio.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** H44: the expanded call tools over the peer's video, and the four keys. */
class InCallToolsVideoLayoutTest {
    private val ns = "http://schemas.android.com/apk/res/android"

    private fun doc(path: String) = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(File("src/main/res/$path"))

    private fun elements(path: String): List<Element> {
        val all = doc(path).getElementsByTagName("*")
        return (0 until all.length).map { all.item(it) as Element }
    }

    private val screen = elements("layout/activity_in_call.xml")
    private val key = elements("layout/include_in_call_control.xml")

    private fun byId(list: List<Element>, id: String) = list.single { it.attr("id") == "@+id/$id" }

    private fun Element.attr(name: String): String = getAttributeNS(ns, name)

    private fun dp(value: String) = value.removeSuffix("dp").toInt()

    private val activity = File("src/main/java/com/beamio/app/InCallActivity.kt").readText()

    @Test fun noBackdropWithoutPeerVideo() {
        for (landscape in listOf(false, true)) for (expanded in listOf(false, true)) {
            assertFalse(InCallLayoutForm.showsToolsBackground(landscape, peerVideoActive = false, toolsExpanded = expanded))
        }
    }

    @Test fun backdropWithPeerVideoOnlyWhileTheToolsAreOpen() {
        assertTrue(InCallLayoutForm.showsToolsBackground(false, peerVideoActive = true, toolsExpanded = true))
        assertFalse(InCallLayoutForm.showsToolsBackground(false, peerVideoActive = true, toolsExpanded = false))
        // Landscape never collapses the tools.
        assertTrue(InCallLayoutForm.showsToolsBackground(true, peerVideoActive = true, toolsExpanded = false))
    }

    @Test fun backdropShapeMatchesIos() {
        val shape = elements("drawable/bg_in_call_tools_video.xml")
        assertEquals("28dp", shape.single { it.tagName == "corners" }.attr("radius"))
        assertEquals("#7A000000", shape.single { it.tagName == "solid" }.attr("color"))
        val stroke = shape.single { it.tagName == "stroke" }
        assertEquals("1dp", stroke.attr("width"))
        assertEquals("#1FFFFFFF", stroke.attr("color"))
        assertFalse(shape.any { it.tagName == "padding" })
        // The layout itself has none: the screen adds it only with peer video.
        assertEquals("", byId(screen, "in_call_tools_expanded").attr("background"))
        val apply = activity.substringAfter("private fun applyToolsCollapsedState() {").substringBefore("\n    }\n")
        assertTrue(apply.contains("InCallLayoutForm.showsToolsBackground(landscape, peerVideoActive, toolsExpanded)"))
        assertTrue(apply.contains("setBackgroundResource(if (backdrop) R.drawable.bg_in_call_tools_video else 0)"))
    }

    @Test fun fourKeysShareOneSizeAndAFixedGap() {
        assertEquals("", byId(screen, "in_call_controls_row").attr("weightSum"))
        val disc = byId(key, "in_call_control_disc")
        val end = byId(screen, "in_call_end")
        assertEquals("78dp", disc.attr("layout_width"))
        assertEquals("78dp", disc.attr("layout_height"))
        assertEquals("78dp", end.attr("layout_width"))
        assertEquals("78dp", end.attr("layout_height"))
        for (id in listOf("in_call_mute", "in_call_video", "in_call_speaker")) {
            assertEquals("78dp", byId(screen, id).attr("layout_width"))
            assertEquals("", byId(screen, id).attr("layout_weight"))
        }
        assertEquals("", byId(screen, "in_call_mute").attr("layout_marginStart"))
        assertEquals("26dp", byId(screen, "in_call_video").attr("layout_marginStart"))
        assertEquals("26dp", byId(screen, "in_call_speaker").attr("layout_marginStart"))
    }

    /** 320dp is the narrowest supported width: three keys and two gaps fit inside the tools. */
    @Test fun threeKeysFitAThreeHundredTwentyDpScreen() {
        val column = byId(screen, "in_call_content")
        val inner = 320 - dp(column.attr("paddingStart")) - dp(column.attr("paddingEnd"))
        val row = 3 * dp(byId(screen, "in_call_mute").attr("layout_width")) +
            2 * dp(byId(screen, "in_call_video").attr("layout_marginStart"))
        assertTrue("$row > $inner", row <= inner)
    }

    @Test fun keyColorsLabelsAndTimer() {
        assertEquals("#2EFFFFFF", elements("drawable/bg_in_call_control_disc.xml")
            .single { it.tagName == "solid" }.attr("color"))
        assertEquals("#FFFFFFFF", elements("drawable/bg_in_call_control_disc_active.xml")
            .single { it.tagName == "solid" }.attr("color"))
        assertEquals(3, activity.split("0xFF161E2A.toInt()").size - 1)
        val label = byId(key, "in_call_control_label")
        val endLabel = screen.single { it.attr("text") == "@string/in_call_end_short" }
        for (text in listOf(label, endLabel)) {
            assertEquals("14sp", text.attr("textSize"))
            assertEquals("#FFFFFFFF", text.attr("textColor"))
        }
        val timer = byId(screen, "in_call_timer")
        assertEquals("monospace", timer.attr("fontFamily"))
        assertEquals("18sp", timer.attr("textSize"))
        assertEquals("#B3FFFFFF", timer.attr("textColor"))
    }

    /** Landscape shrinks End to 64dp; the other three keys follow it. */
    @Test fun landscapeKeysFollowTheEndKeySize() {
        val form = activity.substringAfter("private fun applyLandscapeForm() {").substringBefore("\n    }\n")
        assertTrue(form.contains("intArrayOf(R.id.in_call_mute, R.id.in_call_video, R.id.in_call_speaker)"))
        assertTrue(form.contains("key.editLinear { width = endPx }"))
        assertTrue(form.contains("R.id.in_call_control_disc"))
    }
}
