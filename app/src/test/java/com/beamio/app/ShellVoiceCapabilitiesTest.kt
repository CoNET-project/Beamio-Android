package com.beamio.app

import com.beamio.app.nativekey.NativeAccountCreateBackend
import com.beamio.app.nativekey.ShellAccountCreateAction
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** C7 `voice.dial-reserve.v1` (contract): declared by the shell's `shellCapabilities` answer; `pwa.embedded-ota.v1` never is. */
class ShellVoiceCapabilitiesTest {
    private val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()

    private fun declared(): List<String> {
        val answer = ShellVoiceCapabilities.withVoiceTokens(
            ShellAccountCreateAction.capabilities(NativeAccountCreateBackend.Unavailable),
        )
        val list = answer.getJSONArray("capabilities")
        return (0 until list.length()).map { list.getString(it) }
    }

    private fun shellCapabilitiesLine(): String =
        main.lineSequence().first { it.contains("\"shellCapabilities\" ->") }

    @Test
    fun shellCapabilitiesContainsDialReserve() {
        assertTrue(declared().contains("voice.dial-reserve.v1"))
        assertTrue(shellCapabilitiesLine().contains("ShellVoiceCapabilities.withVoiceTokens("))
    }

    @Test
    fun shellCapabilitiesNoEmbeddedOta() {
        assertFalse(declared().contains("pwa.embedded-ota.v1"))
        assertFalse(shellCapabilitiesLine().contains("embedded-ota"))
    }
}
