package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Release build shape (spec r3cx §25.52AZ.4, r3de §25.52BF.2, r3dg §25.52BI.1). Runs only in
 * `testReleaseUnitTest`, against the release variant's classes before R8.
 */
class ReleaseBuildShapeTest {
    private fun absent(name: String) {
        try {
            Class.forName(name)
            fail("$name must not be in the release build")
        } catch (_: ClassNotFoundException) {
        }
    }

    @Test
    fun planNChannelIsOnAndThisIsARelease() {
        assertFalse(BuildConfig.DEBUG)
        assertTrue("window.BeamioShellRecord is injected in release (PLAN_N)", BuildConfig.PLAN_N)
        assertEquals(
            "release BuildConfig fields are exactly the approved set",
            sortedSetOf(
                "APPLICATION_ID", "BUILD_TYPE", "DEBUG", "PLAN_N", "PWA_CAPABILITIES", "PWA_CAPABILITIES_ZIP_SHA256",
                "PWA_CONTENT_SHA256", "PWA_ZIP_SHA256", "PWA_ZIP_VER", "VERSION_CODE", "VERSION_NAME",
            ),
            BuildConfig::class.java.fields.map { it.name }.toSortedSet(),
        )
    }

    /** (d), spec §25.52DR.3: release and store build without the legacy sensitive bridge by default. */
    @Test
    fun legacySensitiveBridgeIsOffAndTheBaseBridgeHasOnly13Methods() {
        assertTrue("release/store carry no LEGACY_SENSITIVE_BRIDGE field", BuildConfig::class.java.fields.none { it.name == "LEGACY_SENSITIVE_BRIDGE" })
        // The remote PWA update path is not in main: BuildConfig carries no REMOTE_PWA_UPDATE field in any build type.
        assertTrue("release BuildConfig has no REMOTE_PWA_UPDATE field", BuildConfig::class.java.fields.none { it.name == "REMOTE_PWA_UPDATE" })
        val base = Class.forName("com.beamio.app.MainActivity\$CashTreesJsBridge")
        val exposed = base.methods.filter { it.isAnnotationPresent(android.webkit.JavascriptInterface::class.java) }.map { it.name }.toSortedSet()
        assertEquals(
            sortedSetOf(
                "applyEmbeddedPwaUpdate", "getNfcStatus", "requestDeliveryHealth", "openDeliverySettings", "dismissDeliveryHealthNotice",
                "getEmbeddedPwaVersion", "getEmbeddedPwaPendingVersion", "publishAppState", "clearOfflineChatAlerts",
                "notifyBackgroundChat", "chatModuleAvailable", "chatModuleIsRunning",
            ),
            exposed,
        )
        assertFalse("debugLog JS bridge must be gone (J228 §5 / D87)", "debugLog" in exposed)
    }

    /**: the bundle-store test hook is not in the release classes (it lives in the test source set). */
    @Test
    fun bundleStoreHasNoTestHook() {
        val c = com.beamio.app.embedded.EmbeddedPwaBundleStore::class.java
        val names = c.declaredMethods.map { it.name } + c.declaredFields.map { it.name }
        assertFalse(names.toString(), names.any { it.contains("afterStoreReplaceForTest") })
    }

    /** The test-only write guard (and its no-op stub) is not compiled into the release build at all. */
    @Test
    fun testOnlyWriteGuardIsNotCompiledIn() {
        absent("com.beamio.app.qa.QaWriteGuard")
        absent("com.beamio.app.qa.QaBootstrapFaults")
    }

    @Test
    fun referenceAndTestOnlyClassesAreNotCompiledIn() {
        absent("com.beamio.app.legacy.ShellRecordBridge")
        absent("com.beamio.app.legacy.ShellRecordStore")
        absent("com.beamio.app.legacy.ShellRecordRules")
        absent("com.beamio.app.legacy.RecordCipher")
        absent("com.beamio.app.qa.hooks.QaNativeEvidenceActivity")
        absent("com.beamio.app.qa.QaWriteGuard\$JsIface")
    }

    @Test
    fun planNClassesThatReleaseNeedsArePresent() {
        Class.forName("com.beamio.app.legacy.ShellRecordChannel")
        Class.forName("com.beamio.app.legacy.ShellRecordInit")
        Class.forName("com.beamio.app.legacy.ShellRecordState")
        Class.forName("com.beamio.app.legacy.LegacyPwaStore")
    }

    @Test
    fun removedBridgeEntriesAreGone() {
        val methods = MainActivity::class.java.declaredClasses.flatMap { c -> c.declaredMethods.map { it.name } }.toSet()
        for (n in listOf("setNativeChatPgpSecrets", "requestPendingSystemCallAction", "debugLog")) assertFalse(n, n in methods)
    }

    @Test
    fun webConsoleJsBridgeIsNotRegistered() {
        val src = java.io.File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        assertFalse("CashTreesWebConsole bridge name must be absent", src.contains("CashTreesWebConsole"))
        assertFalse("JsRelay must be absent", src.contains("JsRelay"))
        assertFalse("debugLog JavascriptInterface must be absent", src.contains("fun debugLog("))
        assertFalse(
            "WebConsole addJavascriptInterface must be absent",
            Regex("""addJavascriptInterface\([^)]*WebConsole""").containsMatchIn(src),
        )
        // App log helper exists for local logcat only.
        Class.forName("com.beamio.app.CashTreesAppLog")
        assertFalse(
            "CashTreesWebConsoleRelay class must be gone",
            runCatching { Class.forName("com.beamio.app.CashTreesWebConsoleRelay") }.isSuccess,
        )
        val appLog = java.io.File("src/main/java/com/beamio/app/CashTreesAppLog.kt").readText()
        assertFalse("App log must not inject debugLog", appLog.contains("debugLog"))
        assertFalse("App log must not add JavascriptInterface", appLog.contains("JavascriptInterface"))
    }
}
