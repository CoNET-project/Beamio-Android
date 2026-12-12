package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** window.BeamioShell: decisions, and which methods stay on addJavascriptInterface. */
class BeamioShellChannelTest {
    private val trusted = "https://appassets.androidplatform.net"

    private fun answer(d: BeamioShellChannel.Decision) = (d as BeamioShellChannel.Decision.Answer).ack

    @Test
    fun orderOriginJsonReqIdActionArgs() {
        val sub = answer(BeamioShellChannel.decide("{\"action\":\"openURL\",\"reqId\":7,\"args\":{\"url\":\"https://x\"}}", trusted, false))
        assertEquals("origin_refused", sub.getString("error")); assertEquals(7, sub.getInt("reqId")); assertFalse(sub.getBoolean("ok"))
        val other = answer(BeamioShellChannel.decide("{not json", "https://evil.example", true))
        assertEquals("origin_refused", other.getString("error")); assertTrue(other.isNull("reqId"))
        val bad = answer(BeamioShellChannel.decide("{not json", trusted, true))
        assertEquals("bad_request", bad.getString("error")); assertTrue(bad.isNull("reqId"))
        assertEquals("bad_request", answer(BeamioShellChannel.decide(null, trusted, true)).getString("error"))
        val badId = answer(BeamioShellChannel.decide("{\"action\":\"openURL\",\"reqId\":1.0}", trusted, true))
        assertEquals("bad_request", badId.getString("error")); assertTrue(badId.isNull("reqId"))
        val unknown = answer(BeamioShellChannel.decide("{\"action\":\"chatModuleCommand\",\"reqId\":\"r\"}", trusted, true))
        assertEquals("unknown_command", unknown.getString("error")); assertEquals("r", unknown.getString("reqId"))
        val badArgs = answer(BeamioShellChannel.decide("{\"action\":\"saveFile\",\"reqId\":1,\"args\":\"x\"}", trusted, true))
        assertEquals("bad_args", badArgs.getString("error"))
        assertEquals("bad_args", answer(BeamioShellChannel.decide("{\"action\":\"openURL\",\"reqId\":1,\"args\":{}}", trusted, true)).getString("error"))
    }

    @Test
    fun callCarriesTheOldArgument() {
        val open = BeamioShellChannel.decide("{\"action\":\"openURL\",\"reqId\":1,\"args\":{\"url\":\"https://beamio.app/\"}}", "$trusted/", true) as BeamioShellChannel.Decision.Call
        assertEquals("https://beamio.app/", open.arg)
        val scan = BeamioShellChannel.decide("{\"action\":\"scanQr\",\"reqId\":2,\"args\":{\"requestId\":\"q1\"}}", trusted, true) as BeamioShellChannel.Decision.Call
        assertEquals("q1", scan.arg)
        val save = BeamioShellChannel.decide("{\"action\":\"saveFile\",\"reqId\":3,\"args\":{\"name\":\"a\"}}", trusted, true) as BeamioShellChannel.Decision.Call
        assertEquals("{\"name\":\"a\"}", save.arg)
        val mic = BeamioShellChannel.decide("{\"action\":\"startNativeVoiceMic\",\"reqId\":4}", trusted, true) as BeamioShellChannel.Decision.Call
        assertEquals("", mic.arg)
    }

    /** / CV.2: no sensitive method is @JavascriptInterface on the base bridge; the kept ones are exactly these 12 . */
    @Test
    fun oldBridgeKeepsOnlyNonSensitiveMethods() {
        val src = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        val base = src.substring(src.indexOf("    private open inner class CashTreesJsBridge {"), src.length)
            .let { it.substring(0, it.indexOf("\n    }\n") + 6) }
        val annotated = Regex("@JavascriptInterface\\s+(?:open\\s+)?fun\\s+(\\w+)").findAll(base).map { it.groupValues[1] }.toSortedSet()
        val kept = sortedSetOf(
            "applyEmbeddedPwaUpdate", "getNfcStatus", "requestDeliveryHealth", "openDeliverySettings", "dismissDeliveryHealthNotice",
            "getEmbeddedPwaVersion", "getEmbeddedPwaPendingVersion", "publishAppState",
            "clearOfflineChatAlerts", "notifyBackgroundChat", "chatModuleAvailable", "chatModuleIsRunning",
        )
        assertEquals(kept, annotated)
        assertFalse("debugLog must not be on the base bridge", "debugLog" in annotated)
        assertEquals(36, BeamioShellChannel.ACTIONS.size) // Host offer and inner decrypt on trusted BeamioShell; +voiceV4NativeCallLiveQuery (C4); the two recovery bridge actions are absent.
        // +nativeIdentityCheck, +uiLockState (public entries), +incomingCallUnlockShown (A3),
        // +dismissIncomingSystemCall (v46 §52), +shellCapabilities (192, r3sc R4/R5), +accountCreateRegister, +secureScreen (193, r3si item 63)
        for (name in BeamioShellChannel.ACTIONS.keys + listOf("chatModuleCommand", "chatModuleSignResponse")) {
            assertFalse("$name must not be on the base bridge", name in annotated)
        }
        // No code path re-exposes the sensitive methods, and no build flag selects a legacy subclass.
        assertFalse("legacy subclass must be gone", src.contains("CashTreesJsBridgeLegacy"))
        assertFalse("no build flag may re-expose sensitive methods", src.contains("LEGACY_SENSITIVE_BRIDGE"))
        assertTrue(src.contains("val jsBridge: CashTreesJsBridge = CashTreesJsBridge()"))
        assertTrue(src.contains("BeamioShellChannel.attach(this, pageEpoch = { voiceV4PageEpoch }, afterReply ="))
        assertTrue(src.contains("{ call, gate -> handleShellCall(jsBridge, call, gate) }"))
    }

    /** Old update path: answers ok=false with reason ota_disabled and nothing else. Assertion only; the interface is unchanged. */
    @Test
    fun oldPwaUpdatePathAnswersOtaDisabledAndNothingElse() {
        val src = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        val start = src.indexOf("fun applyEmbeddedPwaUpdate(): String {")
        assertTrue("applyEmbeddedPwaUpdate must be declared exactly once", start >= 0 && src.indexOf("fun applyEmbeddedPwaUpdate(", start + 1) < 0)
        val body = src.substring(start, src.indexOf("\n        }\n", start) + 11)
        assertTrue(body.contains(".put(\"action\", \"applyEmbeddedPwaUpdate\").put(\"ok\", false).put(\"reason\", \"ota_disabled\")"))
        assertTrue(body.contains("return result.toString()"))
        for (word in listOf("download", "stage", "unzip", "File(", "http")) {
            assertFalse("the old update path must not reach $word", body.contains(word))
        }
    }

    @Test
    fun dispatcherRefusesBeforeCalling() {
        val src = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        val body = Regex("private fun handleShellCall\\(.*?\\n    \\}\\n", RegexOption.DOT_MATCHES_ALL).find(src)!!.value
        val gate = body.indexOf("gate?.let")  // the gate result is computed off main and passed in (ANR fix 2026-11-17)
        val urlCheck = body.indexOf("UrlSecretCheck.ruleFor(url)")
        val firstCall = body.indexOf("bridge.openURL(")
        assertTrue(gate in 0 until urlCheck); assertTrue(urlCheck < firstCall)
        for (name in BeamioShellChannel.ACTIONS.keys - BeamioShellChannel.OFF_MAIN) assertTrue("dispatch $name", body.contains("\"$name\" ->"))
        // r3sc R4: the off-main actions are answered off the main thread by offMainCall only, never by handleShellCall.
        for (name in BeamioShellChannel.OFF_MAIN) assertFalse("main dispatch $name", body.contains("\"$name\" ->"))
        val offMain = src.substring(src.indexOf("BeamioShellChannel.offMainCall = { call ->")).take(900)
        assertTrue(offMain.contains("ShellAccountCreateAction.REGISTER -> answerAccountRegister(call)"))
        assertTrue(offMain.contains("ShellAccountCreateAction.SECURE_SCREEN -> answerSecureScreen(call)"))
        assertTrue(offMain.contains("else -> BeamioShellChannel.ack(call.action, call.reqId).put(\"ok\", false).put(\"error\", \"unknown_command\")"))
    }
}
