package com.beamio.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// vc203 root fix: own route is read by account group (publicRouteForCallee), plus fixed enumeration logs.
// R-T1..R-T4 are source checks: forCaller, fetchVia, offer identity and the avoid lists need an Android Context
// (BeamioChatPgpStore.load / publicRouteForCallee), which plain JVM unit tests do not have.
class VC203ConnRouteTest {
    private val base = "src/main/java/com/beamio/app/"

    private fun src(rel: String): String = File(base + rel).readText()

    private fun section(text: String, start: String, end: String): String {
        val s = text.indexOf(start)
        if (s < 0) return ""
        val e = text.indexOf(end, s + start.length)
        return if (e < 0) "" else text.substring(s, e)
    }

    private fun mainSources(): List<File> =
        File(base).listFiles()!!.filter { it.isFile && it.name.endsWith(".kt") }

    // R-T1: forCaller reads the own route from the account group of the normalized caller, not from the top-level record.
    @Test fun r_t1_forCallerUsesAccountGroupOwnRoute() {
        val f = section(src("VoiceV4CalleeRelays.kt"), "fun forCaller(", "internal fun selectFor(")
        assertTrue("forCaller body missing", f.isNotEmpty())
        assertTrue(f.contains("BeamioChatPgpStore.publicRouteForCallee(app, callerEoa.trim().lowercase())"))
        assertTrue(f.contains("selectFor(BeamioVoiceV3.RelayNodes.all(), ownRoute, calleeRoute"))
        assertFalse(f.contains("hasRoutePublic"))
        assertFalse(f.contains("secrets.routePublicKeyArmor"))
    }

    // R-T2: the mailbox offer fetch no longer gives up because the top-level route is empty.
    @Test fun r_t2_offerFetchUsesAccountGroupRoute() {
        val f = section(src("VoiceV4OfferFetch.kt"), "private fun fetchVia(", "BeamioVoiceV3.RelayNodes.attach(app)")
        assertTrue("fetchVia body missing", f.isNotEmpty())
        assertTrue(f.contains("BeamioChatPgpStore.publicRouteForCallee(app, eoa) ?: return null"))
        assertFalse(f.contains("hasRoutePublic"))
        assertFalse(f.contains("secrets.routePublicKeyArmor"))
    }

    // R-T3: offer identity resolve is not skipped because the top-level route is empty; its skip log text is unchanged.
    @Test fun r_t3_offerIdentityUsesAccountGroupRoute() {
        val text = src("BeamioVoiceOfferIdentity.kt")
        assertTrue(text.contains("val ownRoute = BeamioChatPgpStore.publicRouteForCallee(app, secrets.eoa.trim().lowercase())"))
        assertTrue(text.contains("no mailbox route public; skip resolve"))
        assertFalse(text.contains("secrets.hasRoutePublic"))
        assertFalse(text.contains("secrets.routePublicKeyArmor"))
    }

    // R-T4: the three relay avoid lists carry the own group route, so the own mailbox is excluded.
    @Test fun r_t4_avoidListsCarryOwnGroupRoute() {
        val signaling = src("BeamioNativeVoiceSignaling.kt")
        val channel = src("BeamioNativeVoiceChannel.kt")
        val own = "BeamioChatPgpStore.publicRouteForCallee(app, secrets.eoa.trim().lowercase()).orEmpty()"
        assertTrue(signaling.contains("val avoid = listOf($own, calleeRoute)"))
        assertTrue(signaling.contains("val avoid = listOf($own, offer.callerRouteArmored)"))
        assertTrue(channel.contains("val avoid = listOf($own, live.offer.callerRouteArmored)"))
        assertFalse(signaling.contains("secrets.routePublicKeyArmor"))
        assertFalse(channel.contains("secrets.routePublicKeyArmor"))
    }

    // R-T5: every fixed enumeration log is a literal "voiceV4 enum <key> <key>=<value>" message from the closed set.
    @Test fun r_t5_enumerationLogsAreLiteralClosedSetOnly() {
        val expected = mapOf(
            "MainActivity.kt" to listOf(
                "bridgeReady trigger=hello_ack", "bridgeReady trigger=init_ack",
                "bridgeReady result=skip_epoch", "bridgeReady result=skip_not_initialised",
                "bridgeReady result=skip_untrusted", "bridgeReady result=skip_no_account",
                "bridgeReady result=ready",
            ),
            "VoiceV4HostSession.kt" to listOf(
                "runtime state=ready_set", "runtime state=cleared_by_invalidate",
                "runtime state=cleared_by_account_change", "runtime state=skip_no_account",
                "createOffer stage=entry", "createOffer result=ok",
                "createOffer result=runtime_unavailable", "createOffer result=bad_request",
                "createOffer result=offer_unavailable", "createOffer result=stale_generation",
                "createOffer result=duplicate_request", "createOffer result=other",
            ),
            "VoiceV4CallerOffer.kt" to listOf("offerSub cause=sign_failed"),
            "VoiceV4CalleeRelays.kt" to listOf(
                "offerSub cause=route_own_missing", "offerSub cause=callee_route_missing",
                "offerSub cause=selection_missing",
            ),
        )
        for ((file, messages) in expected) {
            val text = src(file)
            for (m in messages) {
                assertTrue("$file missing literal enumeration message: $m", text.contains("\"voiceV4 enum $m\""))
            }
        }
        val msg = Regex("\"voiceV4 enum ([^\"]*)\"")
        val shape = Regex("^[a-zA-Z]+ [a-zA-Z]+=[a-zA-Z_]+$")
        val forbidden = listOf("eoa", "callId", "sessionId", "route", "armor", "ip", "callee", "caller", "address", "phone", "device", "to", "from")
        var found = 0
        for (f in mainSources()) {
            for (line in f.readLines().filter { it.contains("voiceV4 enum ") }) {
                found++
                assertTrue("${f.name}: not Log.i/Log.w: $line", line.contains("Log.i(") || line.contains("Log.w("))
                val m = msg.find(line)
                assertTrue("${f.name}: no literal message: $line", m != null)
                val body = m!!.groupValues[1]
                assertFalse("${f.name}: template in message: $line", body.contains("\$"))
                assertTrue("${f.name}: message shape: $line", shape.matches(body))
                for (word in forbidden) {
                    assertFalse("${f.name}: forbidden word $word in: $line", body.split(" ", "=").contains(word))
                }
            }
        }
        assertTrue("enumeration line count $found", found >= expected.values.sumOf { it.size })
    }

    // R-T6: the single bridge-ready call site passes only the two trigger values, and the function takes the trigger.
    @Test fun r_t6_bridgeReadyTriggerIsClosedSet() {
        val text = src("MainActivity.kt")
        assertTrue(text.contains("private fun voiceV4BridgeReady(epoch: Long, trigger: String)"))
        assertTrue(text.contains("voiceV4BridgeReady(epoch, if (command == \"hello\") \"hello_ack\" else \"init_ack\")"))
    }

    // R-T7: the three files without a log tag get the voice-call tag, and android.util.Log is imported there.
    @Test fun r_t7_logTagAndImportInFilesWithoutTag() {
        for (file in listOf("VoiceV4CalleeRelays.kt", "VoiceV4CallerOffer.kt", "VoiceV4HostSession.kt")) {
            val text = src(file)
            assertTrue("$file missing tag", text.contains("private const val TAG = \"BeamioVoiceCall\""))
            assertTrue("$file missing Log import", text.contains("import android.util.Log"))
        }
    }

    // N1: forCaller keeps failing closed: a missing group route returns null, with no fallback to the top-level record.
    @Test fun n1_forCallerStillFailsClosedWithoutGroupRoute() {
        val f = section(src("VoiceV4CalleeRelays.kt"), "fun forCaller(", "internal fun selectFor(")
        assertTrue(f.contains("publicRouteForCallee(app, callerEoa.trim().lowercase())\n        ?: run {"))
        assertTrue(f.contains("route_own_missing\"); return null }"))
        assertFalse(f.contains("secrets.routePublicKeyArmor"))
    }

    // N2: the callee-side fetch still gives up (returns null) when the group route is missing.
    @Test fun n2_offerFetchStillGivesUpWithoutGroupRoute() {
        val f = section(src("VoiceV4OfferFetch.kt"), "private fun fetchVia(", "BeamioVoiceV3.RelayNodes.attach(app)")
        assertTrue(f.contains("?: return null"))
        assertTrue(f.contains("if (eoa != wake.calleeEoa"))
    }
}
