package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**: the shell uses beamio.ca, exact host names only, strict TLS, no fallback. */
class BeamioWebHostsTest {
    @Test
    fun onlyTheExactNewHostsAreWebHosts() {
        for (h in listOf("beamio.ca", "www.beamio.ca", "BEAMIO.CA")) assertTrue(h, BeamioWebHosts.isWebHost(h))
        for (h in listOf(null, "", "pos.beamio.ca", "api.beamio.ca", "beamio.ca.evil.com", "evilbeamio.ca", "cashtrees.beamio.app")) {
            assertFalse("$h", BeamioWebHosts.isWebHost(h))
        }
        assertEquals("https://beamio.ca", BeamioWebHosts.CANONICAL_ORIGIN)
    }

    private fun mainCode(): List<String> =
        File("src/main/java/com/beamio/app").walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "BeamioWebHosts.kt" && it.name != "BeamioNfcSunBlock.kt" &&
            it.name != "LegacyBeamioHostGuard.kt" /* the one place that recognises the legacy host (2026-11-17) */ }
            .flatMap { f -> f.readLines().mapIndexed { i, l -> "${f.name}:${i + 1}: $l" } }
            .filterNot { it.substringAfter(": ").trimStart().let { s -> s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") } }
            .toList()

    /** Source guard: no shell network URL on beamio.app, host checks go through BeamioWebHosts, no wildcard match. */
    @Test
    fun shellNetworkUrlsAreOnBeamioCaOnly() {
        val badUrl = mainCode().filter { it.contains("https://beamio.app/") || it.contains("https://www.beamio.app/") }
        assertTrue("shell URLs on the old domain: $badUrl", badUrl.isEmpty())
        val badCheck = mainCode().filter { Regex("""== "(www\.)?beamio\.(app|ca)"|!= "(www\.)?beamio\.(app|ca)"|endsWith\("\.beamio""").containsMatchIn(it) }
        assertTrue("host checks outside BeamioWebHosts or wildcard: $badCheck", badCheck.isEmpty())
        for (f in listOf("BeamioTelecomService.kt", "BeamioVoiceOfferIdentity.kt")) {
            val s = File("src/main/java/com/beamio/app/$f").readText()
            assertTrue("$f search-users through SearchUsersLookup (beamio.ca only)", s.contains("SearchUsersLookup.fetchBody("))
        }
        assertTrue(File("src/main/java/com/beamio/app/embedded/EmbeddedPwaConstants.kt").readText().contains("REMOTE_FALLBACK_URL = \"https://beamio.ca/app/\""))
        // The OTA update URL is not in the shell (remote PWA update removed from main); the gradle file must not name the old domain.
        assertFalse("build.gradle.kts has no beamio.app OTA URL", File("build.gradle.kts").readText().contains("https://beamio.app/app/update.json"))
        assertTrue(File("src/main/res/values/strings.xml").readText().contains("https://beamio.ca&#34;"))
    }

    /** Local data does not depend on the website domain: the page origin stays the asset loader. */
    @Test
    fun pageOriginIsUnchanged() {
        assertEquals("https://appassets.androidplatform.net", com.beamio.app.embedded.EmbeddedPwaConstants.ASSET_LOADER_ORIGIN)
    }

    /**: the store gate looks for the live update URL (beamio.ca), not only the old domain's. */
    @Test
    fun storeGateCoversTheLiveUpdateUrl() {
        val gate = File("../scripts/verify-android-store-no-ota.sh").readText()
        val strings = gate.substringAfter("STRINGS=(").substringBefore(")")
        assertTrue(strings.contains("\"beamio.ca/app/update.json\""))
        assertTrue(strings.contains("\"beamio.app/app/update.json\""))
    }

    /**: no README or main-code link points at the old site as the live app address. */
    @Test
    fun readmeNamesTheLiveDomain() {
        val readme = File("../README.md").readText()
        assertFalse(readme.contains("https://beamio.app/app"))
        assertTrue(readme.contains("https://beamio.ca/app"))
    }

    /**: the SDK's old-domain default apiBaseUrl is never used: the shell fills or moves it in a page init. */
    @Test
    fun chatApiBaseNeverFallsBackToTheOldDomain() {
        assertEquals("https://beamio.ca/api", BeamioWebHosts.chatApiBaseFor(null))
        assertEquals("https://beamio.ca/api", BeamioWebHosts.chatApiBaseFor(""))
        assertEquals("https://beamio.ca/api", BeamioWebHosts.chatApiBaseFor("  "))
        assertEquals("https://beamio.ca/api", BeamioWebHosts.chatApiBaseFor("https://beamio.app/api"))
        assertEquals("https://www.beamio.ca/api/v2", BeamioWebHosts.chatApiBaseFor("https://WWW.beamio.app/api/v2"))
        assertEquals("https://beamio.ca/api", BeamioWebHosts.chatApiBaseFor("http://beamio.app"))
        // the live value and anything else stay as given
        for (keep in listOf("https://beamio.ca/api", "https://www.beamio.ca/api", "https://pos.beamio.app/api", "https://api.example.test/x")) {
            assertEquals(keep, null, BeamioWebHosts.chatApiBaseFor(keep))
        }
        val main = mainCode().joinToString("\n")
        assertTrue(main.contains("BeamioWebHosts.chatApiBaseFor(if (body.has(\"apiBaseUrl\")) body.optString(\"apiBaseUrl\") else null)"))
        val h = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        assertTrue(h.indexOf("chatApiBaseFor(") < h.indexOf("BeamioConetChatModule.handleCommand(applicationContext, body, sdkDeliver(deliver))"))
    }

    /** The JS-facing chatModuleSignResponse is not a JavascriptInterface entry, so a page cannot inject a signing reply. */
    @Test
    fun signResponseIsNotAJavascriptEntry() {
        val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
        val decl = main.indexOf("open fun chatModuleSignResponse(json: String) {")
        assertTrue("base chatModuleSignResponse exists", decl > 0)
        val above = main.substring(0, decl).trimEnd().lines().takeLast(4)
        assertFalse("no JavascriptInterface on chatModuleSignResponse", above.any { it.contains("@JavascriptInterface") })
        // BeamioChat still delivers signing replies (main frame + appassets, decided in BeamioChatChannel)
        assertTrue(main.contains("onSignResponse = { json -> deliverChatSignResponse(json) }"))
        assertFalse(main.contains("onSignResponse = { json -> jsBridge.chatModuleSignResponse(json) }"))
        // README declares the formal public chat SDK pin; the lock file itself is checked by ChatSdkLockTest.
        assertTrue(File("../README.md").readText().contains("pins the formal public chat SDK `network.conet:chat:0.2.54`"))
    }
}
