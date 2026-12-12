package com.beamio.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The settings-script gate refuses a chat SDK lock below its floor. The gate runs before the project loads, so the floor
 * is checked by its text: a changed floor or a removed comparison fails here.
 */
class ChatSdkGateFloorTest {
    private val settings = File("../settings.gradle.kts").readText()

    @Test fun settingsFloorIsChatSdkZeroTwoForty() {
        assertTrue("settings gate floor must be 0.2.42", settings.contains("val minimum = \"0.2.42\""))
    }

    @Test fun settingsGateComparesEachVersionPartAndRefusesBelowFloor() {
        assertTrue(settings.contains("lockedParts.zip(minimumParts)"))
        assertTrue(settings.contains("the shell needs \$minimum or later"))
    }
}
