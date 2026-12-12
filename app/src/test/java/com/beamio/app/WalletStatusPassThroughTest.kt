package com.beamio.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Spec §25.52Y.39 items 9-10: walletStatus answers carry `notReadyReason` (g1_uninitialized | unreadable).
 * The shell must pass SDK module events to the page unchanged: no field allowlist, no result rewriting.
 */
class WalletStatusPassThroughTest {
    private val main = File("src/main/java/com/beamio/app/MainActivity.kt").readText()
    private val handler = main.substringAfter("private fun handleChatCommand(json: String, channel: WalletCredentialGate.Channel, deliver: (JSONObject) -> Unit) {")
        .substringBefore("\n    /** Origin of the embedded WebView's top-level page")
        // handlePageSyncCommand (placed between handleChatCommand and sdkDeliver) is the page-sync request path: it strips
        // the request's trustedOrigin and hands a bare pwaWalletSync ack to ChatStartTrigger (the retired passcodeUnlock ack starts nothing). It is
        // checked on its own in pageSyncPathDoesNotRewriteTheReply; the chat reply path below is scanned without it.
        .let { h -> h.substringBefore("\n    private fun handlePageSyncCommand(") + "\n" + pageSyncBlockEnd(h) }

    private fun pageSyncBlock(h: String): String =
        h.substringAfter("\n    private fun handlePageSyncCommand(", "").substringBefore("\n    }\n")

    private fun pageSyncBlockEnd(h: String): String {
        val tail = h.substringAfter("\n    private fun handlePageSyncCommand(", "")
        return if (tail.isEmpty()) "" else tail.substringAfter("\n    }\n")
    }

    @Test
    fun moduleEventsReachThePageUnchanged() {
        // The SDK callback goes through sdkDeliver: SdkPayloadFilter (walletCredential shape, W-N2 key names), then
        // deliver(payload); the activity reads no `result` field.
        assertTrue(handler.contains("BeamioConetChatModule.handleCommand(applicationContext, body, sdkDeliver(deliver))"))
        assertTrue(handler.contains("BeamioChatSendHold.onModuleEvent(payload)\n            deliver(payload)"))
        // r3np: a walletStatus answer with notReadyReason passes the filter as the very same object, unchanged.
        val payload = org.json.JSONObject().put("action", "chatModuleEvent").put("event", org.json.JSONObject().put("type", "ack").put("reqId", 3).put("ok", true)
            .put("result", org.json.JSONObject().put("status", "not_ready").put("notReadyReason", "g1_uninitialized")))
        val before = payload.toString()
        val r = com.beamio.app.credential.SdkPayloadFilter { 0L }.filter(payload)
        assertTrue(r.payload === payload); assertEquals(before, r.payload.toString()); assertFalse(r.credentialReply)
        for (rewrite in listOf(".remove(", "result\", JSONObject()", "put(\"result\"", "notReadyReason\")")) {
            assertFalse("no result rewriting: $rewrite", handler.contains(rewrite))
        }
        assertEquals("the chat path reads no result field", 0, Regex("""optJSONObject\("result"\)""").findAll(handler).count())
    }

    /** The page-sync path never rewrites the SDK's reply: it may read an unlock ack, but builds no new result. */
    @Test
    fun pageSyncPathDoesNotRewriteTheReply() {
        val full = main.substringAfter("private fun handleChatCommand(json: String, channel: WalletCredentialGate.Channel, deliver: (JSONObject) -> Unit) {")
            .substringBefore("\n    /** Origin of the embedded WebView's top-level page")
        val page = pageSyncBlock(full)
        assertTrue(page.contains("body.remove(\"trustedOrigin\")"))
        for (rewrite in listOf("result\", JSONObject()", "put(\"result\"", "notReadyReason\")")) assertFalse("page-sync rewrites: $rewrite", page.contains(rewrite))
    }
}
