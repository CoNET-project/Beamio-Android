package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Formal build shape: the shipped build types are release and store only; the application id is never overridden per variant. */
class BuildTypeShapeTest {
    private val g = File("build.gradle.kts").readText()

    /** Only release and store are declared; no further build type or signing config exists. */
    @Test
    fun onlyReleaseAndStoreAreDeclaredBuildTypes() {
        val declared = Regex("create\\(\"(\\w+)\"\\)").findAll(g).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("release", "store"), declared)
    }

    /** The formal id comes from defaultConfig alone; no variant rewrites it. */
    @Test
    fun applicationIdIsFormalAndNeverOverriddenPerVariant() {
        assertTrue(g.contains("applicationId = \"com.beamio.app\""))
        assertFalse(g.contains("applicationId.set("))
    }

    /** Release signing uses only the upload key: the release build type never refers to the debug signing config. */
    @Test
    fun releaseSigningUsesOnlyTheUploadKey() {
        val release = g.substringAfter("\n        release {").substringBefore("\n        }")
        assertTrue(release.contains("signingConfig = signingConfigs.getByName(\"release\")"))
        assertFalse(release.contains("signingConfigs.getByName(\"debug\")"))
    }

    /** The legacy sensitive bridge is no longer a build switch: no Gradle property and no BuildConfig field in any build type. */
    @Test
    fun legacySensitiveBridgeIsNoLongerABuildSwitch() {
        assertFalse(g.contains("legacySensitiveBridgeProp"))
        assertFalse(g.contains("LEGACY_SENSITIVE_BRIDGE"))
        assertTrue(com.beamio.app.BuildConfig::class.java.fields.none { it.name == "LEGACY_SENSITIVE_BRIDGE" })
    }

    /** HD.3 item 1: no capability is declared by the shell (no shell constant, no test switch). */
    @Test
    fun shellNeverDeclaresNativeKeys() {
        // Source sets that ship in an APK (tests such as androidTest only read hello and are excluded).
        val shipped = File("src").listFiles()!!.filter { it.isDirectory && !it.name.startsWith("test") && it.name != "androidTest" }
        val main = shipped.asSequence().flatMap { it.walkTopDown() }.filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
        assertFalse(main.any { it.readText().contains("identity.native-keys.v1") })
        assertFalse(g.contains("identity.native-keys.v1"))
    }
}
